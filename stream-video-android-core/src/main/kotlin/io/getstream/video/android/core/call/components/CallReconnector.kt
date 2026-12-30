/*
 * Copyright (c) 2014-2026 Stream.io Inc. All rights reserved.
 *
 * Licensed under the Stream License;
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    https://github.com/GetStream/stream-video-android/blob/main/LICENSE
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.getstream.video.android.core.call.components

import io.getstream.android.video.api.generated.models.JoinCallResponse
import io.getstream.log.taggedLogger
import io.getstream.result.Result
import io.getstream.result.Result.Success
import io.getstream.video.android.core.BackendCause
import io.getstream.video.android.core.CallLeaveReason
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.RealtimeConnection
import io.getstream.video.android.core.SdkCause
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.analytics.call.CallAnalytics
import io.getstream.video.android.core.analytics.call.observer.model.JoinAnalyticsModel
import io.getstream.video.android.core.analytics.call.observer.model.JoinReason
import io.getstream.video.android.core.analytics.reporting.model.AnalyticsCallAbortReason
import io.getstream.video.android.core.call.FastReconnectResult
import io.getstream.video.android.core.call.SfuConnectionResult
import io.getstream.video.android.core.model.toIceServer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import stream.video.sfu.event.ReconnectDetails
import stream.video.sfu.models.PublishOption
import stream.video.sfu.models.WebsocketReconnectStrategy
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Outcome of a single reconnect attempt. Each reconnect method returns one of
 * these instead of throwing, making the control flow in the reconnect loop
 * explicit and exhaustively checked by the compiler.
 */
private sealed class ReconnectOutcome {
    /** Reconnect succeeded — exit the loop. */
    object Success : ReconnectOutcome()

    /** A required precondition is missing (no session, no location). Terminal — don't retry. */
    data class PreconditionNotMet(val reason: String) : ReconnectOutcome()

    /** Peer connections are stale and can't be reused. Should escalate to REJOIN. */
    object PeerConnectionStale : ReconnectOutcome()

    /** Server-initiated disconnect — leave the call cleanly. */
    object Disconnect : ReconnectOutcome()

    /**
     * A transient failure occurred. The loop should retry with escalation.
     *
     * [reconnectStrategy] is the strategy the SFU asked for, when the failure carried one. A
     * REJOIN means the SFU no longer knows this participant, so another FAST attempt cannot work.
     */
    data class Failed(
        val error: Exception,
        val reconnectStrategy: WebsocketReconnectStrategy? = null,
    ) : ReconnectOutcome()

    /** The coordinator refused the join and marked it unrecoverable. Terminal — don't retry. */
    data class Unrecoverable(val reason: String) : ReconnectOutcome()
}

/**
 * Owns the unified reconnection state machine for a call: the FAST / REJOIN / MIGRATE
 * strategies, escalation logic, the single-flight reconnect mutex and the set of failed
 * SFU edge names used to populate `migrating_from_list`.
 *
 * Several collaborators are constructed after this component in [io.getstream.video.android.core.Call]
 * (the reconnector feeds the event pipeline before [CallState] exists), so those are injected
 * as lazy providers rather than eager values.
 */
internal class CallReconnector(
    private val clientImpl: StreamVideoClient,
    private val sessionManager: CallSessionManager,
    private val sessionFactory: RtcSessionFactory,
    private val lifecycle: CallLifecycleManager,
    private val apiClient: CallApiClient,
    private val state: CallState,
    private val callAnalytics: CallAnalytics,
    // Lazy provider: the session monitor is built from the connectivity monitor, which takes
    // this component, so it can only be resolved after construction.
    private val sessionMonitor: () -> SessionMonitor,
    private val type: String,
    private val id: String,
    private val joinPublishOptions: () -> List<PublishOption> = { emptyList() },
) {
    private val logger by taggedLogger("Call:Reconnector:$type:$id")

    // Read connectivity from the leaf NetworkStateProvider directly rather than routing
    // through CallConnectivityMonitor — that back-reference would form a dependency cycle
    // (ConnectivityMonitor → Reconnector → ConnectivityMonitor).
    private val network get() = clientImpl.coordinatorConnectionModule.networkStateProvider

    private val reconnectMutex = Mutex()

    @Volatile
    private var activeReconnectJob: Job? = null

    /**
     * Cancels any in-flight reconnect loop and waits for it to unwind and release [reconnectMutex].
     * Called when an initial join is cancelled (for example by the join deadline) so a recovery
     * REJOIN launched on the call scope cannot install a session after `join()` has failed.
     */
    internal suspend fun cancelActiveReconnect() {
        val job = activeReconnectJob ?: return
        if (job !== currentCoroutineContext()[Job]) {
            job.cancelAndJoin()
        }
    }

    /**
     * Guards [pendingRejoin] together with [reconnectMutex]: a caller either takes the mutex or
     * records a pending REJOIN, and the loop clears the flag and unlocks in one step, so a request
     * can neither be lost nor leak into the next loop.
     */
    private val pendingUpgradeLock = Any()

    /**
     * Set when a REJOIN is requested while a reconnect loop is already running. The loop applies
     * it on its next iteration. Cleared when the loop exits, whatever the reason.
     */
    private var pendingRejoin = false

    /**
     * SFU IDs (edge names) we failed to connect to (e.g. SFU_FULL). Sent in migrating_from_list
     * when requesting new credentials so the coordinator can exclude them.
     */

    /**
     * Unified reconnection entry point.
     *
     * All callers (stateJob, NetworkStateListener, error handlers) funnel through
     * this method. It acquires [reconnectMutex] so only one flow runs at a time,
     * and implements a retry loop that **escalates** the strategy on failure:
     *
     * - **FAST** → **REJOIN** when any of these holds: the SFU answered a failed attempt with
     *   REJOIN (escalates without the retry delay), a REJOIN was requested while the loop was
     *   running, [MAX_FAST_RECONNECT_ATTEMPTS] FAST/UNSPECIFIED attempts failed, the elapsed
     *   time exceeds the reconnect deadline, or the peer connections are closed.
     *   Only FAST/UNSPECIFIED failures count towards the limit.
     * - **FAST** → **REJOIN** before any FAST attempt while the active session is still waiting
     *   for the SFU to accept its join
     *   ([io.getstream.video.android.core.call.RtcSession.isAwaitingSfuJoin]): there is no SFU
     *   session to resume yet.
     * - **MIGRATE** → **REJOIN** if the migration attempt fails.
     * - **DISCONNECT** → leaves the call (server-initiated).
     * - **UNSPECIFIED** → treated as FAST (HealthMonitor already attempted the WS).
     *
     * The loop exits when the connection state becomes [RealtimeConnection.Connected],
     * [RealtimeConnection.ReconnectingFailed], or [RealtimeConnection.Disconnected].
     *
     * @param strategy the initial reconnection strategy requested by the caller.
     * @param reason a human-readable reason for logging / tracing.
     */
    suspend fun reconnect(
        strategy: WebsocketReconnectStrategy,
        reason: String,
    ) {
        val conn = state.connection.value
        logger.d { "[reconnect] Entry — strategy=$strategy reason=$reason connection=$conn" }

        if (lifecycle.isDestroyed || conn is RealtimeConnection.Disconnected) {
            logger.d {
                "[reconnect] Call already left/destroyed (isDestroyed=${lifecycle.isDestroyed}, conn=$conn) — skipping ($reason)"
            }
            return
        }
        // HLS playback has no SFU connection, so there is nothing to reconnect. The player retries
        // failed playlist and segment loads itself until the network returns.
        if (sessionManager.playbackSession != null) {
            logger.d { "[reconnect] HLS playback has no SFU connection — skipping ($reason)" }
            return
        }

        // Use tryLock so concurrent triggers (stateJob, NetworkStateListener,
        // SfuSocket errors) don't queue up. If a reconnect loop is already
        // running it will handle recovery; redundant callers return immediately.
        // A REJOIN is the exception: the running loop may be retrying FAST against an SFU
        // that no longer knows this participant, so the request is recorded and the loop
        // upgrades to REJOIN on its next iteration. Any other strategy cannot downgrade it.
        val acquired = synchronized(pendingUpgradeLock) {
            val locked = reconnectMutex.tryLock()
            if (!locked &&
                strategy == WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN
            ) {
                pendingRejoin = true
            }
            locked
        }
        if (!acquired) {
            logger.d {
                "[reconnect] Active reconnect loop running — not starting another ($strategy, $reason)"
            }
            return
        }
        var currentStrategy = strategy
        val mutexReleased = AtomicBoolean(false)
        fun releaseMutex() {
            if (!mutexReleased.compareAndSet(false, true)) return
            // Clear the active job and any pending REJOIN before unlocking so a subsequent
            // reconnect() cannot acquire the mutex and inherit this loop's request, and so
            // cancelActiveReconnect()'s cancelAndJoin() returns only after the mutex is free.
            val discardedPendingRejoin: Boolean
            synchronized(pendingUpgradeLock) {
                discardedPendingRejoin = pendingRejoin
                pendingRejoin = false
                activeReconnectJob = null
                reconnectMutex.unlock()
            }
            if (discardedPendingRejoin) {
                logger.i {
                    "[reconnect] Discarding pending REJOIN after loop exited " +
                        "(finalStrategy=$currentStrategy, connection=${state.connection.value})"
                }
            }
            logger.d {
                "[reconnect] Free reconnectMutex, initialStrategy: $strategy, finalStrategy: $currentStrategy"
            }
        }
        try {
            // Run the loop in a dedicated child job so cancelActiveReconnect() cancels only the
            // reconnect work and never cancels the caller's coroutine (e.g. a shared network
            // listener dispatch loop).
            coroutineScope {
                val loopJob = launch(start = CoroutineStart.LAZY) {
                    try {
                        // Re-check after acquiring the lock — bail only if the user left.
                        // We deliberately allow reconnect from Connected (SFU/network may
                        // request it) and from ReconnectingFailed (fresh trigger like
                        // network recovery should be retried).
                        val currentConn = state.connection.value
                        if (currentConn is RealtimeConnection.Disconnected) {
                            logger.d { "[reconnect] State is $currentConn — no reconnect needed ($reason)" }
                            return@launch
                        }

                        val isMigrate = strategy ==
                            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_MIGRATE
                        state._connection.value = if (isMigrate) {
                            RealtimeConnection.Migrating
                        } else {
                            RealtimeConnection.Reconnecting
                        }

                        val loopStartTime = System.currentTimeMillis()
                        // Local iteration counter for this reconnect() invocation only.
                        // Controls MAX_RECONNECT_ATTEMPTS cap and FAST→REJOIN escalation.
                        // Distinct from the class-level reconnectAttempts which is cumulative.
                        var loopIteration = 0
                        // Failed FAST/UNSPECIFIED iterations in this loop. REJOIN and MIGRATE failures do
                        // not count; reaching MAX_FAST_RECONNECT_ATTEMPTS escalates to REJOIN.
                        var fastFailures = 0

                        while (true) {
                            // EARLY EXIT CASE 1 - State based
                            val connectionState = state.connection.value
                            if (connectionState is RealtimeConnection.Connected ||
                                connectionState is RealtimeConnection.ReconnectingFailed ||
                                connectionState is RealtimeConnection.Disconnected
                            ) {
                                logger.i { "[reconnect] Loop finished — state=$connectionState" }
                                break
                            }

                            // EARLY EXIT CASE 2 - count based
                            if (loopIteration >= MAX_RECONNECT_ATTEMPTS) {
                                logger.w { "[reconnect] Max reconnect attempts ($MAX_RECONNECT_ATTEMPTS) reached — giving up" }
                                state._connection.value = RealtimeConnection.ReconnectingFailed
                                break
                            }

                            // EARLY EXIT CASE 3 - time based
                            val elapsedMs = System.currentTimeMillis() - loopStartTime
                            if (clientImpl.leaveAfterDisconnectSeconds > 0 &&
                                elapsedMs / 1000 > clientImpl.leaveAfterDisconnectSeconds
                            ) {
                                logger.w { "[reconnect] Disconnection timeout reached — giving up" }
                                state._connection.value = RealtimeConnection.ReconnectingFailed
                                break
                            }

                            // Wait for network before doing anything else. Polls without
                            // consuming the attempt budget — the elapsed-time guard below
                            // will still fire if we wait too long.
                            if (!network.isConnected()) {
                                logger.d {
                                    "[reconnect] Network unavailable — waiting for connectivity (loopIteration=$loopIteration)"
                                }
                                delay(RECONNECT_DELAY_MS)
                                continue
                            }

                            // Apply a REJOIN requested while this loop was running.
                            val rejoinRequested = synchronized(pendingUpgradeLock) {
                                val requested = pendingRejoin
                                pendingRejoin = false
                                requested
                            }
                            if (rejoinRequested) {
                                when (currentStrategy) {
                                    WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
                                    WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_UNSPECIFIED,
                                    -> {
                                        logger.w {
                                            "[reconnect] REJOIN requested during the loop — upgrading from $currentStrategy"
                                        }
                                        currentStrategy =
                                            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN
                                    }

                                    else -> Unit
                                }
                            }

                            val currentTimeInMillis = System.currentTimeMillis()
                            if (currentTimeInMillis - loopStartTime >= sessionManager.reconnectDeadlineMillis) {
                                currentStrategy = when (currentStrategy) {
                                    WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
                                    WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_UNSPECIFIED,
                                    -> {
                                        WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN
                                    }

                                    else -> currentStrategy
                                }
                            }

                            if (sessionManager.session.value?.isAwaitingSfuJoin == true) {
                                currentStrategy = when (currentStrategy) {
                                    WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
                                    WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_UNSPECIFIED,
                                    -> {
                                        logger.w {
                                            "[reconnect] SFU has not accepted the join yet — using REJOIN instead of $currentStrategy"
                                        }
                                        WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN
                                    }

                                    else -> currentStrategy
                                }
                            }

                            logger.i {
                                "[reconnect] loopIteration=$loopIteration strategy=$currentStrategy reason=$reason"
                            }

                            // REJOIN and MIGRATE each issue a new backend join; FAST does not, so only they
                            // count against the rolling budget.
                            val issuesNewJoin = when (currentStrategy) {
                                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
                                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_MIGRATE,
                                -> true
                                else -> false
                            }
                            if (issuesNewJoin && !sessionManager.rejoinRateLimiter.tryRegister()) {
                                logger.w { "[reconnect] Rejoin attempt limit reached — leaving call ($reason)" }
                                lifecycle.leave(
                                    CallLeaveReason.SdkDriven(
                                        SdkCause.REJOIN_ATTEMPT_LIMIT_EXCEEDED,
                                    ),
                                )
                                break
                            }

                            val outcome = when (currentStrategy) {
                                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
                                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_UNSPECIFIED,
                                -> reconnectFast(reason)

                                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN -> {
                                    sessionManager.nonFastReconnectAttempts++
                                    reconnectRejoin(
                                        reason,
                                        JoinAnalyticsModel(
                                            sessionManager.nonFastReconnectAttempts,
                                            JoinReason.ReJoin,
                                        ),
                                    )
                                }

                                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_MIGRATE -> {
                                    sessionManager.nonFastReconnectAttempts++
                                    reconnectMigrate(
                                        JoinAnalyticsModel(
                                            sessionManager.nonFastReconnectAttempts,
                                            JoinReason.Migrate,
                                        ),
                                    )
                                }

                                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_DISCONNECT ->
                                    ReconnectOutcome.Disconnect
                            }

                            when (outcome) {
                                is ReconnectOutcome.Success -> break

                                is ReconnectOutcome.Disconnect -> {
                                    logger.w { "[reconnect] DISCONNECT requested — leaving call" }
                                    lifecycle.leave(
                                        CallLeaveReason.Backend(BackendCause.SFU_DISCONNECT),
                                    )
                                    break
                                }

                                is ReconnectOutcome.PreconditionNotMet -> {
                                    logger.w { "[reconnect] Precondition not met — giving up: ${outcome.reason}" }
                                    state._connection.value = RealtimeConnection.ReconnectingFailed
                                    break
                                }

                                is ReconnectOutcome.Unrecoverable -> {
                                    val message =
                                        "[reconnect] Join refused as unrecoverable — leaving call (${outcome.reason})"
                                    logger.w { message }
                                    state._connection.value = RealtimeConnection.ReconnectingFailed
                                    callAnalytics.joinAnalytics.onJoinRequestPermanentError(
                                        loopIteration,
                                        AnalyticsCallAbortReason.SERVER_ERROR.name,
                                        message,
                                    )
                                    lifecycle.leave(
                                        CallLeaveReason.Backend(
                                            BackendCause.JOIN_UNRECOVERABLE,
                                            message,
                                        ),
                                    )
                                    return@launch
                                }

                                is ReconnectOutcome.PeerConnectionStale -> {
                                    logger.w { "[reconnect] Peer connections stale — escalating to REJOIN" }
                                    delay(RECONNECT_DELAY_MS)
                                    loopIteration++
                                    currentStrategy = WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN
                                }

                                is ReconnectOutcome.Failed -> {
                                    logger.w {
                                        "[reconnect] $currentStrategy (${sessionManager.nonFastReconnectAttempts}) failed: ${outcome.error.message}"
                                    }

                                    loopIteration++

                                    val wasMigrating = currentStrategy ==
                                        WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_MIGRATE
                                    val wasFast = currentStrategy ==
                                        WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST ||
                                        currentStrategy ==
                                        WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_UNSPECIFIED
                                    if (wasFast) {
                                        fastFailures++
                                    }
                                    // The SFU said a FAST retry cannot work (it no longer knows this
                                    // participant): rejoin on the next iteration without waiting.
                                    val sfuRequestedRejoin = wasFast &&
                                        outcome.reconnectStrategy ==
                                        WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN
                                    val pastFastReconnectDeadline = (System.currentTimeMillis() - loopStartTime) >
                                        sessionManager.reconnectDeadlineMillis
                                    val tooManyFastFailures = wasFast &&
                                        fastFailures >= MAX_FAST_RECONNECT_ATTEMPTS
                                    val shouldEscalateToRejoin = wasMigrating ||
                                        pastFastReconnectDeadline ||
                                        tooManyFastFailures ||
                                        sfuRequestedRejoin

                                    if (!sfuRequestedRejoin) {
                                        delay(RECONNECT_DELAY_MS)
                                    }
                                    if (shouldEscalateToRejoin) {
                                        currentStrategy =
                                            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN
                                    }
                                    logger.i {
                                        "[reconnect] Next strategy: $currentStrategy (loopIteration=$loopIteration)"
                                    }
                                }
                            }
                        }

                        if (state.connection.value is RealtimeConnection.ReconnectingFailed) {
                            val message = "[reconnect] All recovery attempts exhausted — leaving call ($reason)"
                            logger.w { message }
                            callAnalytics.joinAnalytics.onJoinRequestRetryExhausted(
                                loopIteration,
                                AnalyticsCallAbortReason.RETRY_EXHAUSTED.name,
                                message,
                            )
                            lifecycle.leave(
                                CallLeaveReason.RetryExhausted(
                                    loopIteration,
                                    "reconnect-failed",
                                    message,
                                ),
                            )
                        }
                    } finally {
                        // Release before loopJob completes so cancelActiveReconnect()'s
                        // cancelAndJoin() returns only after the mutex is free.
                        releaseMutex()
                    }
                }
                // Covers cancellation before loopJob's body starts (e.g. a race between publishing
                // activeReconnectJob and calling loopJob.start()).
                loopJob.invokeOnCompletion { releaseMutex() }
                activeReconnectJob = loopJob
                loopJob.start()
                loopJob.join()
            }
        } finally {
            // Belt-and-suspenders: if anything fails before loopJob is launched, never leak the
            // mutex. Also clears a pending REJOIN that died with this loop.
            releaseMutex()
        }
    }

    /**
     * Fast reconnect to the same SFU with the same participant session.
     * Reuses the existing session ID — no previous_session_id needed since the
     * SFU already knows this participant.
     */
    private suspend fun reconnectFast(reason: String): ReconnectOutcome {
        logger.d { "[reconnectFast] reconnectAttempts=${sessionManager.nonFastReconnectAttempts}" }
        val currentSession = sessionManager.session.value
            ?: return ReconnectOutcome.PreconditionNotMet("No active session for fast reconnect")

        currentSession.sendCallStats()

        currentSession.prepareReconnect()
        state._connection.value = RealtimeConnection.Reconnecting
        sessionManager.reconnectStartTime = System.currentTimeMillis()

        val (_, subscriptionsInfo, publishingInfo) = currentSession.currentSfuInfo()
        val reconnectDetails = ReconnectDetails(
            previous_session_id = "",
            strategy = WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
            announced_tracks = publishingInfo,
            subscriptions = subscriptionsInfo,
            reconnect_attempt = sessionManager.nonFastReconnectAttempts,
            reason = reason,
        )
        return when (val result = currentSession.fastReconnect(reconnectDetails)) {
            is FastReconnectResult.Connected -> ReconnectOutcome.Success
            is FastReconnectResult.PeerConnectionStale -> ReconnectOutcome.PeerConnectionStale
            is FastReconnectResult.Failed ->
                ReconnectOutcome.Failed(result.error, result.reconnectStrategy)
        }
    }

    /**
     * Rejoin a call. Creates a new session ID and joins as a new participant.
     * previous_session_id is set so the SFU can transfer state (tracks,
     * subscriptions) from the old session to the new one.
     */
    private suspend fun reconnectRejoin(
        reason: String,
        joinAnalyticsModel: JoinAnalyticsModel,
    ): ReconnectOutcome {
        logger.d { "[reconnectRejoin] reconnectAttempts=${sessionManager.nonFastReconnectAttempts}" }
        state._connection.value = RealtimeConnection.Reconnecting
        val loc = sessionManager.location
            ?: return ReconnectOutcome.PreconditionNotMet("No location available for rejoin")
        val oldSession = sessionManager.session.value
            ?: return ReconnectOutcome.PreconditionNotMet("No active session for rejoin")
        sessionManager.reconnectStartTime = System.currentTimeMillis()

        val joinResponse = apiClient.joinRequest(
            location = loc,
            joinAnalyticsModel = joinAnalyticsModel,
        )
        if (joinResponse !is Success) {
            return joinFailureOutcome(joinResponse, "Failed to get join response")
        }

        val cred = joinResponse.value.credentials
        // Resend the options the publisher negotiated, so a rejoin keeps the codec in use.
        val publishOptions =
            publishOptionsForReconnect(oldSession.publisher.value?.currentOptions())
        logger.i { "Rejoin SFU ${oldSession.sfuUrl} to ${cred.server.url}" }

        sessionManager.sessionId = UUID.randomUUID().toString()
        val (prevSessionId, subscriptionsInfo, publishingInfo) = oldSession.currentSfuInfo()
        val reconnectDetails = ReconnectDetails(
            previous_session_id = prevSessionId,
            strategy = WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
            announced_tracks = publishingInfo,
            subscriptions = subscriptionsInfo,
            reconnect_attempt = sessionManager.nonFastReconnectAttempts,
            reason = reason,
        )
        state.removeParticipant(prevSessionId)
        oldSession.prepareRejoin("rejoin")
        val newSession = sessionFactory.create(
            sessionId = sessionManager.sessionId,
            sessionCounter = sessionManager.nonFastReconnectAttempts,
            sfuUrl = cred.server.url,
            sfuWsUrl = cred.server.wsEndpoint,
            sfuToken = cred.token,
            sfuName = cred.server.edgeName,
            iceServers = cred.iceServers.map { ice -> ice.toIceServer() },
        )
        sessionManager.setActiveSession(newSession)

        return when (
            val result = newSession.connectInternal(
                reconnectDetails,
                publishOptions,
            )
        ) {
            is SfuConnectionResult.Success -> {
                newSession.sfuTracer.trace("rejoin", reason)
                sessionMonitor().monitorSession(joinResponse.value)
                ReconnectOutcome.Success
            }
            is SfuConnectionResult.Failure ->
                ReconnectOutcome.Failed(result.error, result.reconnectStrategy)
        }
    }

    /**
     * Migrate to another SFU. Reuses the same session ID — the SFU
     * identifies the participant via from_sfu_id, not previous_session_id.
     */
    private suspend fun reconnectMigrate(joinAnalyticsModel: JoinAnalyticsModel): ReconnectOutcome {
        logger.d { "[reconnectMigrate] Migrating" }
        state._connection.value = RealtimeConnection.Migrating
        val loc = sessionManager.location
            ?: return ReconnectOutcome.PreconditionNotMet("No location available for migrate")
        val oldSession = sessionManager.session.value
            ?: return ReconnectOutcome.PreconditionNotMet("No active session for migrate")
        sessionManager.reconnectStartTime = System.currentTimeMillis()
        sessionManager.addFailedSfuId(oldSession.sfuName)

        val joinResponse =
            apiClient.joinRequest(
                location = loc,
                migratingFrom = oldSession.sfuName,
                joinAnalyticsModel = joinAnalyticsModel,
            )
        if (joinResponse !is Success) {
            return joinFailureOutcome(joinResponse, "Failed to get join response during migration")
        }

        val cred = joinResponse.value.credentials
        // Resend the options the publisher negotiated, so a migrate keeps the codec in use.
        val publishOptions =
            publishOptionsForReconnect(oldSession.publisher.value?.currentOptions())
        val oldSfuName = oldSession.sfuName
        logger.i { "[reconnectMigrate] Migrate SFU $oldSfuName to ${cred.server.edgeName}" }

        val (_, subscriptionsInfo, publishingInfo) = oldSession.currentSfuInfo()
        val reconnectDetails = ReconnectDetails(
            previous_session_id = "",
            strategy = WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_MIGRATE,
            announced_tracks = publishingInfo,
            subscriptions = subscriptionsInfo,
            from_sfu_id = oldSfuName,
            reconnect_attempt = sessionManager.nonFastReconnectAttempts,
        )

        oldSession.sendCallStats()
        oldSession.enterMigration()

        val newSession = sessionFactory.create(
            sessionId = sessionManager.sessionId,
            sessionCounter = sessionManager.nonFastReconnectAttempts,
            sfuUrl = cred.server.url,
            sfuWsUrl = cred.server.wsEndpoint,
            sfuToken = cred.token,
            sfuName = cred.server.edgeName,
            iceServers = cred.iceServers.map { ice -> ice.toIceServer() },
        )
        sessionManager.setActiveSession(newSession)

        return try {
            val result = newSession.connectInternal(
                reconnectDetails,
                publishOptions,
            )
            when (result) {
                is SfuConnectionResult.Success -> {
                    sessionMonitor().monitorSession(joinResponse.value)
                    ReconnectOutcome.Success
                }
                is SfuConnectionResult.Failure ->
                    ReconnectOutcome.Failed(result.error, result.reconnectStrategy)
            }
        } finally {
            oldSession.finalizeMigration()
        }
    }

    /**
     * Options for a rejoin or migrate: the negotiated options, plus the camera option of the last
     * join for any track type the publisher has not published yet. The publisher has nothing to
     * send before the first camera publish, so without this the SFU would fall back to its
     * default codec after a rejoin that happens before the camera is on.
     */
    private fun publishOptionsForReconnect(
        negotiated: List<PublishOption>?,
    ): List<PublishOption>? {
        val negotiatedTypes = negotiated.orEmpty().mapTo(mutableSetOf()) { it.track_type }
        val missing = joinPublishOptions().filterNot { it.track_type in negotiatedTypes }
        if (missing.isEmpty()) return negotiated
        return negotiated.orEmpty() + missing
    }

    /**
     * A failed rejoin or migrate join is retried by the loop, unless the coordinator marked it
     * unrecoverable: a refused join (such as one of an ended single-use call) never succeeds.
     */
    private fun joinFailureOutcome(
        joinResponse: Result<JoinCallResponse>,
        message: String,
    ): ReconnectOutcome {
        val error = joinResponse.errorOrNull()
        val detail = "$message: $error"
        return if (error != null && JoinRetryPolicy.isUnrecoverable(error)) {
            ReconnectOutcome.Unrecoverable(detail)
        } else {
            ReconnectOutcome.Failed(Exception(detail))
        }
    }

    suspend fun fastReconnect(reason: String = "unknown") {
        reconnect(WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST, reason)
    }

    suspend fun rejoin(reason: String = "unknown") {
        reconnect(WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN, reason)
    }

    suspend fun migrate() {
        reconnect(WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_MIGRATE, "migrate")
    }

    companion object {
        /** How many consecutive FAST reconnect failures are allowed before
         *  escalating to a full REJOIN. Kept small because each failed FAST
         *  attempt can cost up to the socket connection deadline before it gives
         *  up: OkHttp's WebSocket-upgrade timeout, followed by the join-response
         *  wait — both driven by StreamConnectionConfig.connectionTimeoutInMs. */
        private const val MAX_FAST_RECONNECT_ATTEMPTS = 3

        /** Absolute upper bound on loop iterations across all strategies
         *  (FAST + REJOIN + MIGRATE combined). Prevents infinite retries
         *  when every strategy keeps failing. */
        private const val MAX_RECONNECT_ATTEMPTS = 10

        /** Delay between consecutive reconnect attempts (both after a
         *  failed attempt and while polling for network availability
         *  during FAST reconnect). Kept short so the SDK reacts quickly
         *  once conditions improve. */
        private const val RECONNECT_DELAY_MS = 500L
    }
}
