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

import io.getstream.android.video.generated.models.JoinCallResponse
import io.getstream.android.video.generated.models.OwnCapability
import io.getstream.android.video.generated.models.PlaybackResponse
import io.getstream.android.video.generated.models.RingCallRequest
import io.getstream.log.taggedLogger
import io.getstream.result.Error
import io.getstream.result.Result
import io.getstream.result.Result.Failure
import io.getstream.result.Result.Success
import io.getstream.video.android.core.BackendCause
import io.getstream.video.android.core.CallJoinInterceptor
import io.getstream.video.android.core.CallLeaveReason
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.CreateCallOptions
import io.getstream.video.android.core.MISSING_LOCATION
import io.getstream.video.android.core.RealtimeConnection
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.analytics.call.CallAnalytics
import io.getstream.video.android.core.analytics.call.observer.model.JoinAnalyticsModel
import io.getstream.video.android.core.analytics.call.observer.model.JoinReason
import io.getstream.video.android.core.analytics.reporting.model.AnalyticsCallAbortReason
import io.getstream.video.android.core.call.RtcSession
import io.getstream.video.android.core.call.SfuConnectFailureCause
import io.getstream.video.android.core.call.SfuConnectionResult
import io.getstream.video.android.core.call.hls.HlsPlaybackObserver
import io.getstream.video.android.core.call.hls.HlsPlayer
import io.getstream.video.android.core.call.hls.HlsStatsReporter
import io.getstream.video.android.core.model.PlaybackType
import io.getstream.video.android.core.model.toIceServer
import io.getstream.video.android.core.ringing.RingJoinSource
import io.getstream.video.android.core.utils.StreamRefCountedSingleFlightProcessor
import io.getstream.video.android.core.utils.safeCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import stream.video.sfu.models.PublishOption
import stream.video.sfu.models.WebsocketReconnectStrategy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Drives the join flow for a call: permission checks, the bounded retry loop, the
 * underlying join request to the coordinator, and creation + connection of the [RtcSession].
 */
internal class CallJoinCoordinator(
    private val clientImpl: StreamVideoClient,
    private val state: CallState,
    private val callAnalytics: CallAnalytics,
    private val type: String,
    private val id: String,
    private val scope: CoroutineScope,
    private val sessionManager: CallSessionManager,
    private val sessionFactory: RtcSessionFactory,
    private val media: CallMediaManager,
    private val lifecycle: CallLifecycleManager,
    private val apiClient: CallApiClient,
    private val reconnector: CallReconnector,
    private val sessionMonitor: SessionMonitor,
    private val callRegistry: ClientCallRegistry,
    private val hasRequiredPermissions: () -> Boolean,
    // Builds the EmptyRtcSession returned when the backend serves HLS playback.
    private val createPlaybackSession: () -> RtcSession,
    // Reads and clears the source of a ring-driven join; see Call.consumeJoinSource.
    private val consumeJoinSource: () -> RingJoinSource? = { null },
    // Returns the builder of the call's HLS player from a playlist URL, read at join time. Null
    // when the app registered no HlsPlayerFactory. A join asks for HLS only when the caller
    // passes enableHlsPlayback and this returns a player.
    private val hlsPlayerFactory: () -> ((playlistUrl: String) -> HlsPlayer)? = { null },
    // Builds the reporter of the HLS player's stats, or null when HLS stats are turned off, see
    // HlsStatsConfig.from.
    private val createHlsStatsReporter: (HlsPlayer, JoinCallResponse) -> HlsStatsReporter? =
        { _, _ -> null },
    // Monotonic milliseconds, for the join time budget.
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
    // Camera preference for this join. Empty sends no preferred publish options.
    private val preferredPublishOptions: () -> List<PublishOption> = { emptyList() },
) {
    private companion object {
        const val JOIN_FLIGHT_KEY = "join"
        const val JOIN_AND_RING_FLIGHT_KEY = "joinAndRing"
    }

    private val logger by taggedLogger("Call:JoinCoordinator:$type:$id")

    /** The join that granted HLS playback, kept to start a new stats session after a restart. */
    @Volatile
    private var playbackJoinResponse: JoinCallResponse? = null

    /**
     * Coalesces concurrent [join] calls into one attempt on the call [scope].
     *
     * Without this, overlapping joins each build an [RtcSession] while reusing
     * [CallSessionManager.sessionId], which leaves SFU-evicted zombies that fail every RPC
     * with PARTICIPANT_NOT_FOUND. Checking [CallSessionManager.session] is not enough — it
     * is only set after the coordinator round-trip.
     *
     * Coalescing the whole [join] also keeps once-per-join work once-only:
     * MediaDevicePermission analytics, installing [CallState.callJoinInterceptor], resetting
     * the leave guard, and moving to [RealtimeConnection.InProgress]. Each waiter still
     * reports JoinInitiated (with a fresh attempt id) so every integrator [join] call stays
     * observable.
     *
     * [StreamRefCountedSingleFlightProcessor] keeps the join alive when any waiter (including
     * the last) is cancelled. Only [scope] cancellation — [Call.leave] / call cleanup —
     * aborts the shared job. Each waiter registers its [CallJoinInterceptor] on the flight;
     * the first waiter whose job is not cancelled owns the interceptor (see [Call.join]).
     */
    private val joinFlight = StreamRefCountedSingleFlightProcessor(scope)

    /**
     * Coalesces concurrent [joinAndRing] calls into one attempt on the call [scope].
     *
     * Join already survives waiter cancellation. Ring, outgoing registration, the Telecom
     * wait, and media setup used to run on the caller, so Activity death after [markActive]
     * left a joined call with no ring and no media. The whole join-and-ring sequence now
     * runs here with [cancelIfLastWaiter] false; only [scope] cancellation aborts it.
     */
    private val joinAndRingFlight = StreamRefCountedSingleFlightProcessor(scope)

    /**
     * Set when a join flight succeeded with `initializeMedia = false` (from [joinAndRing]) so
     * either [completeJoinAndRing] initializes media after Telecom registration or a coalesced
     * [join] can recover media setup if the [joinAndRing] caller was cancelled.
     */
    private val pendingDeferredMediaInit = AtomicBoolean(false)

    /** True after a [joinAndRing] flight finished ring, Telecom, and media setup. */
    private val joinAndRingCompleted = AtomicBoolean(false)

    /** True after [completeJoinAndRing] successfully rang the members. */
    private val joinAndRingDidRing = AtomicBoolean(false)

    /**
     * Live [join] / [joinAndRing] waiters, in registration order. Interceptor selection uses
     * the caller jobs here rather than the call-scoped joinAndRing flight job, which Activity
     * death does not cancel.
     */
    private val interceptorWaiters = CopyOnWriteArrayList<InterceptorWaiter>()
    private val completedInterceptorWaiters = CopyOnWriteArrayList<InterceptorWaiter>()
    private val interceptorWaiterSeq = AtomicLong(0)
    private val interceptorLock = Any()

    @Volatile
    private var frozenJoin: FrozenJoinInterceptor? = null

    private data class InterceptorWaiter(
        val seq: Long,
        val job: Job,
        val interceptor: CallJoinInterceptor?,
    )

    private data class FrozenJoinInterceptor(
        val interceptor: CallJoinInterceptor,
        val owner: InterceptorWaiter,
    )

    private fun isVideoEnabled(): Boolean = state.settings.value?.video?.enabled ?: false

    /**
     * Joins the call, coalescing concurrent callers into one in-flight execution (single-flight).
     *
     * The shared work runs on the call [scope]. Cancelling a caller (including the last
     * waiter) does **not** abort the join — only [io.getstream.video.android.core.Call.leave]
     * / call-scope cleanup does. Incoming accept can finish/recreate the Activity after the
     * SFU session is already in; aborting then would leave ringing Idle (Connecting…) forever.
     *
     * Concurrent callers share one attempt. Join flags (`create`, `ring`, `enableHlsPlayback`,
     * …) come from the waiter that created the flight. [CallJoinInterceptor] is
     * first-non-cancelled-wins:
     * the first waiter whose coroutine is still not cancelled supplies it. A coalesced
     * caller's interceptor is used only if every earlier waiter has been cancelled (e.g.
     * Activity recreation). `join(null)` does not erase an earlier interceptor.
     *
     * Analytics for the waiter that owns the join, in order:
     * 1. `JOIN_INITIATED`: [io.getstream.video.android.core.analytics.call.observer.JoinAnalytics.onJoinFunctionStart]
     *    reports that public `Call.join()` was invoked. Every waiter (including coalesced and
     *    already-joined) reports this with a new joinStageAttemptId.
     * 2. `MEDIA_DEVICE_PERMISSION`: [io.getstream.video.android.core.analytics.call.observer.MediaPermissionObserver.mediaPermissionStatus]
     *    reports camera and microphone permission state (leader only).
     * 3. `COORDINATOR_JOIN`: [joinInternal] calls [CallApiClient.joinRequest], which reports the
     *    stage as initiated. A successful response completes it. A permanent error or exhausted
     *    retry budget completes the active stage as failed through
     *    [io.getstream.video.android.core.analytics.call.observer.JoinAnalytics.onJoinRequestPermanentError]
     *    or [io.getstream.video.android.core.analytics.call.observer.JoinAnalytics.onJoinRequestRetryExhausted].
     */
    suspend fun join(
        create: Boolean = false,
        createOptions: CreateCallOptions? = null,
        ring: Boolean = false,
        notify: Boolean = false,
        hintHighScaleLivestreamPublisher: Boolean? = null,
        enableHlsPlayback: Boolean = false,
        callJoinInterceptor: CallJoinInterceptor? = null,
    ): Result<RtcSession> = withInterceptorWaiter(callJoinInterceptor) {
        val result = joinWithFlight(
            create = create,
            createOptions = createOptions,
            ring = ring,
            notify = notify,
            hintHighScaleLivestreamPublisher = hintHighScaleLivestreamPublisher,
            enableHlsPlayback = enableHlsPlayback,
            callJoinInterceptor = callJoinInterceptor,
            initializeMedia = true,
        )
        // If this join coalesced onto a joinAndRing leader whose caller was cancelled before
        // completing ring/media setup, finish media initialization for this live session.
        if (result is Success &&
            !state.isJoinAndRingInProgress.get() &&
            pendingDeferredMediaInit.get()
        ) {
            callRegistry.awaitOutgoingTelecomRegistration()
            if (lifecycle.hasLeaveStarted() || state._playbackType.value is PlaybackType.Hls) {
                pendingDeferredMediaInit.set(false)
            } else if (pendingDeferredMediaInit.compareAndSet(true, false)) {
                initializeMediaFromSettings()
            }
        }
        result
    }

    private suspend fun joinWithFlight(
        create: Boolean = false,
        createOptions: CreateCallOptions? = null,
        ring: Boolean = false,
        notify: Boolean = false,
        hintHighScaleLivestreamPublisher: Boolean? = null,
        enableHlsPlayback: Boolean = false,
        callJoinInterceptor: CallJoinInterceptor? = null,
        initializeMedia: Boolean = true,
    ): Result<RtcSession> {
        callAnalytics.joinAnalytics.onJoinFunctionStart()
        var coalesced = false
        return joinFlight.run(
            JOIN_FLIGHT_KEY,
            attachment = callJoinInterceptor,
            onCoalesced = {
                coalesced = true
                val selected = selectedJoinInterceptor()
                logger.w {
                    "[join] Concurrent join coalesced into in-flight join " +
                        "(interceptorIgnored=${callJoinInterceptor != null &&
                            callJoinInterceptor !== selected})"
                }
                if (callJoinInterceptor != null && callJoinInterceptor !== selected) {
                    logger.w {
                        "[join] Coalesced caller interceptor not selected; " +
                            "first non-cancelled waiter interceptor kept"
                    }
                }
                syncCallJoinInterceptor()
            },
            onLeader = {
                logger.d {
                    "[join] Started in-flight join " +
                        "(interceptor=${callJoinInterceptor != null})"
                }
            },
            cancelIfLastWaiter = false,
        ) {
            try {
                executeJoin(
                    create,
                    createOptions,
                    ring,
                    notify,
                    hintHighScaleLivestreamPublisher,
                    enableHlsPlayback,
                    initializeMedia = initializeMedia,
                )
            } finally {
                // Freeze the live selection onto CallState before the flight is removed.
                syncCallJoinInterceptor()
            }
        }.also {
            if (coalesced) {
                sessionManager.session.value?.sfuTracer?.trace(
                    "join-coalesced",
                    "concurrent join awaited in-flight join",
                )
            }
        }.fold(
            onSuccess = { it },
            onFailure = { error ->
                Failure(
                    Error.ThrowableError(
                        message = error.message ?: "Join single-flight failed",
                        cause = error,
                    ),
                )
            },
        )
    }

    private fun selectedJoinWaiter(): InterceptorWaiter? {
        return interceptorWaiters
            .filter { !it.job.isCancelled && it.interceptor != null }
            .minByOrNull { it.seq }
    }

    private fun selectedJoinInterceptor(): CallJoinInterceptor? = selectedJoinWaiter()?.interceptor

    private fun interceptorWaiterStillActive(waiter: InterceptorWaiter): Boolean {
        return !waiter.job.isCancelled && waiter.interceptor != null
    }

    private fun earliestActiveInterceptorWaiter(afterSeq: Long = Long.MIN_VALUE): InterceptorWaiter? {
        // First-non-cancelled-wins across waiters that are still live and waiters that
        // already completed. A later live waiter must not beat an earlier completed one.
        val live = interceptorWaiters.filter {
            interceptorWaiterStillActive(it) && it.seq > afterSeq
        }
        // Completed waiters from this attempt still compete after the flights end, so a
        // delayed cancel of the frozen owner can transfer to them. A new attempt clears
        // the list before selection, so a previous attempt cannot win.
        val completed = completedInterceptorWaiters.filter {
            interceptorWaiterStillActive(it) && it.seq > afterSeq
        }
        return (live + completed).minByOrNull { it.seq }
    }

    private fun cancelledOwnerSuccessor(): InterceptorWaiter? {
        val frozen = frozenJoin ?: return null
        if (!frozen.owner.job.isCancelled) return null
        return earliestActiveInterceptorWaiter(afterSeq = frozen.owner.seq)
    }

    private fun attemptStillRunning(): Boolean {
        return joinFlight.has(JOIN_FLIGHT_KEY) || joinAndRingFlight.has(JOIN_AND_RING_FLIGHT_KEY)
    }

    private fun pruneCompletedInterceptorWaitersLocked() {
        // Keep completed waiters only while this attempt can still transfer or hold
        // their interceptor. After the attempt ends, Active falls back to the state field.
        if (attemptStillRunning()) return
        // A cancelled waiter can still be in the live list until finally runs. Keep
        // completed successors until that transfer finishes.
        if (interceptorWaiters.isNotEmpty()) return
        completedInterceptorWaiters.clear()
    }

    private fun frozenInterceptorIfHeld(): CallJoinInterceptor? {
        val frozen = frozenJoin ?: return null
        val ownerStillLive = interceptorWaiters.any { it === frozen.owner }
        // A live owner that was cancelled must not keep the interceptor. Active can
        // read the provider before that waiter's finally runs.
        if (ownerStillLive) {
            return if (frozen.owner.job.isCancelled) null else frozen.interceptor
        }
        // A cancelled waiter is removed from the live list in finally. That is not a
        // completed owner: only a waiter that finished without cancellation may keep
        // the interceptor while the attempt is still running.
        if (completedInterceptorWaiters.none { it === frozen.owner }) return null
        if (frozen.owner.job.isCancelled) return null
        // A later re-entry after the attempt finishes may install a new interceptor.
        return if (attemptStillRunning()) frozen.interceptor else null
    }

    private fun resolveCallJoinInterceptor(): CallJoinInterceptor? {
        // Active reads this provider. Prefer the frozen selection so a completed waiter
        // keeps its interceptor after it is removed and a later coalesced waiter is still
        // live. If that owner was cancelled, fall back to the earliest remaining waiter.
        synchronized(interceptorLock) {
            pruneCompletedInterceptorWaitersLocked()
            // The owner Job can be cancelled before finally runs. Drop the matching
            // state field now so Active cannot fall back to that cancelled interceptor.
            clearCancelledOwnerInterceptorLocked()
            val resolved = frozenInterceptorIfHeld()
                ?: earliestActiveInterceptorWaiter()?.interceptor
            // Job cancellation does not take interceptorLock. Re-read the owner after
            // selection so a cancel between the clear and the freeze check cannot leave
            // the cancelled interceptor as the Active fallback.
            val frozen = frozenJoin
            if (resolved == null &&
                frozen != null &&
                frozen.owner.job.isCancelled &&
                state.callJoinInterceptor === frozen.interceptor
            ) {
                state.callJoinInterceptor = null
            }
            return resolved
        }
    }

    private fun clearCancelledOwnerInterceptorLocked() {
        val frozen = frozenJoin ?: return
        if (!frozen.owner.job.isCancelled) return
        // A later waiter may already have completed with an interceptor while this
        // owner was still live. Keep the earliest remaining waiter's value.
        if (cancelledOwnerSuccessor() != null) return
        if (state.callJoinInterceptor === frozen.interceptor) {
            state.callJoinInterceptor = null
        }
    }

    private fun syncCallJoinInterceptor(
        allowClear: Boolean = false,
        clearOnlyIf: CallJoinInterceptor? = null,
    ) {
        synchronized(interceptorLock) {
            pruneCompletedInterceptorWaitersLocked()
            // A completed waiter must keep the interceptor it installed. join(null) and a
            // later live waiter must not erase that value until the owner is cancelled.
            val frozen = frozenInterceptorIfHeld()
            val successor = if (frozen == null) earliestActiveInterceptorWaiter() else null
            when {
                frozen != null -> state.callJoinInterceptor = frozen
                successor != null -> {
                    val interceptor = successor.interceptor
                    if (interceptor != null) {
                        frozenJoin = FrozenJoinInterceptor(interceptor, successor)
                        state.callJoinInterceptor = interceptor
                    }
                }
                else -> {
                    // Drop an expired freeze so a later bare join cannot revive it when
                    // that join installs its own flight.
                    val droppedCancelledInterceptor =
                        frozenJoin?.takeIf { it.owner.job.isCancelled }?.interceptor
                    frozenJoin = null
                    completedInterceptorWaiters.clear()
                    // A concurrent sync can drop a cancelled owner's freeze before that
                    // waiter's finally runs. Clear the matching interceptor here so Active
                    // cannot fall back to the cancelled waiter's value.
                    val shouldClear = when {
                        clearOnlyIf != null -> state.callJoinInterceptor === clearOnlyIf
                        allowClear -> true
                        else ->
                            droppedCancelledInterceptor != null &&
                                state.callJoinInterceptor === droppedCancelledInterceptor
                    }
                    if (shouldClear) {
                        state.callJoinInterceptor = null
                    }
                }
            }
            state.callJoinInterceptorProvider = { resolveCallJoinInterceptor() }
        }
    }

    private suspend fun <T> withInterceptorWaiter(
        interceptor: CallJoinInterceptor?,
        block: suspend () -> T,
    ): T {
        val waiter = InterceptorWaiter(
            seq = interceptorWaiterSeq.incrementAndGet(),
            job = currentCoroutineContext()[Job]!!,
            interceptor = interceptor,
        )
        synchronized(interceptorLock) {
            // A new attempt starts when no flight is running and no non-cancelled waiter
            // remains. A cancelled waiter can stay in the live list until finally runs;
            // that leftover must not keep the previous attempt's completed waiters.
            if (!attemptStillRunning() && interceptorWaiters.none { !it.job.isCancelled }) {
                completedInterceptorWaiters.clear()
            }
            interceptorWaiters.add(waiter)
        }
        syncCallJoinInterceptor()
        return try {
            block()
        } finally {
            synchronized(interceptorLock) {
                interceptorWaiters.remove(waiter)
                if (!waiter.job.isCancelled && waiter.interceptor != null) {
                    completedInterceptorWaiters.add(waiter)
                }
                // Re-sync only when this cancelled waiter still owns the frozen selection.
                // A later waiter can complete while this owner is still live, so cancelling
                // the owner must transfer the freeze instead of wiping a shared instance.
                // A cancelled bare join() must not erase an earlier completed waiter's value.
                // Keep the clear in this lock so a newer waiter cannot install between the
                // ownership check and the write.
                if (waiter.job.isCancelled && frozenJoin?.owner === waiter) {
                    val successor = earliestActiveInterceptorWaiter(afterSeq = waiter.seq)
                    val successorInterceptor = successor?.interceptor
                    if (successor != null && successorInterceptor != null) {
                        frozenJoin = FrozenJoinInterceptor(successorInterceptor, successor)
                        state.callJoinInterceptor = successorInterceptor
                        state.callJoinInterceptorProvider = { resolveCallJoinInterceptor() }
                    } else {
                        syncCallJoinInterceptor(
                            allowClear = true,
                            clearOnlyIf = waiter.interceptor,
                        )
                    }
                }
            }
        }
    }

    private suspend fun executeJoin(
        create: Boolean,
        createOptions: CreateCallOptions?,
        ring: Boolean,
        notify: Boolean,
        hintHighScaleLivestreamPublisher: Boolean?,
        enableHlsPlayback: Boolean,
        initializeMedia: Boolean,
    ): Result<RtcSession> {
        // Subsequent join() calls while a session is live return that session instead of
        // building a second one. [joinInternal] repeats the same check for direct callers.
        joinedSession()?.let { existing ->
            logger.w { "[join] Call already joined — returning existing session" }
            existing.sfuTracer.trace("join-already-joined", "join() while session already live")
            return Success(existing)
        }

        // Before any suspend: a leave that lands while this join waits (guest token, audio
        // factory, coordinator request) must stay visible to the checks below, not be reset.
        lifecycle.resetLeaveGuard()
        pendingDeferredMediaInit.set(false)

        // Live-select before any suspend so coalesced waiters and SFU observers see the
        // first non-cancelled waiter's interceptor, not a stale leader after Activity death.
        syncCallJoinInterceptor()

        callAnalytics.mediaPermissionObserver.mediaPermissionStatus()
        logger.d {
            "[join] #ringing; #track; create: $create, ring: $ring, notify: $notify, createOptions: $createOptions"
        }
        // Check android permissions and log a warning to make sure developers requested adequate permissions prior to using the call.
        if (!hasRequiredPermissions()) {
            logger.w {
                "\n[Call.join()] called without having the required permissions.\n" +
                    "This will work only if you have [runForegroundServiceForCalls = false] in the StreamVideoBuilder.\n" +
                    "The reason is that [Call.join()] will by default start an ongoing call foreground service,\n" +
                    "To start this service and send the appropriate audio/video tracks the permissions are required,\n" +
                    "otherwise the service will fail to start, resulting in a crash.\n" +
                    "You can re-define your permissions and their expected state by overriding the [permissionCheck] in [StreamVideoBuilder]\n"
            }
        }
        // if we are a guest user, make sure we wait for the token before running the join flow
        clientImpl.guestUserJob?.await()

        // Ensure factory is created with the current audioBitrateProfile before joining
        media.ensureFactoryMatchesAudioProfile()

        // Up to JoinRetryPolicy.MAX_ATTEMPTS attempts, inside JoinRetryPolicy.MAX_JOIN_DURATION_MS.
        // A permanent error fails at once. The deadline cancels the attempt in flight, so a slow
        // request uses whatever time is left.
        state._connection.value = RealtimeConnection.InProgress

        // Read once, outside the loop: the source is one-shot, so consuming it per attempt would
        // leave every retry - and therefore the attempt that actually succeeds - unattributed.
        // Retries are the flaky-network case, which is exactly the population this measures.
        val joinSource = consumeJoinSource()
        val budgetMs = JoinRetryPolicy.MAX_JOIN_DURATION_MS
        val joinStartMs = clockMs()
        var attemptsStarted = 0
        var lastFailure: Error? = null

        suspend fun runAttempts(): Result<RtcSession> {
            var result: Result<RtcSession>
            while (attemptsStarted < JoinRetryPolicy.MAX_ATTEMPTS) {
                val attemptIndex = attemptsStarted
                attemptsStarted += 1
                result = joinInternal(
                    create,
                    createOptions,
                    ring,
                    notify,
                    hintHighScaleLivestreamPublisher,
                    enableHlsPlayback,
                    JoinAnalyticsModel(attemptIndex, JoinReason.FirstAttempt, joinSource),
                )
                if (result is Success) {
                    // An HLS viewer publishes nothing, so local capture stays as it is.
                    if (state._playbackType.value is PlaybackType.Hls) {
                        pendingDeferredMediaInit.set(false)
                        return result
                    }
                    if (initializeMedia) {
                        pendingDeferredMediaInit.set(false)
                        callRegistry.awaitOutgoingTelecomRegistration()
                        if (!lifecycle.hasLeaveStarted()) {
                            initializeMediaFromSettings()
                        }
                    } else {
                        pendingDeferredMediaInit.set(true)
                    }
                    return result
                }
                if (result is Failure) {
                    // Leave wins over the join that was in flight. Setting Failed here would
                    // overwrite the Disconnected state leave just published.
                    if (lifecycle.hasLeaveStarted()) {
                        logger.i { "[join] Leave started during join — discarding the result" }
                        return result
                    }
                    // safeSuspendingCallWithResult catches CancellationException (including the
                    // join deadline's TimeoutCancellationException) and returns it as a Failure.
                    // Rethrow here so a cancelled coroutine exits to the outer handler instead of
                    // reporting SERVER_ERROR.
                    currentCoroutineContext().ensureActive()
                    sessionManager.setActiveSession(null)
                    logger.e { "Join failed with error $result" }
                    lastFailure = result.value
                    if (isPermanentError(result.value)) {
                        state._connection.value = RealtimeConnection.Failed(result.value)
                        callAnalytics.joinAnalytics.onJoinRequestPermanentError(
                            attemptIndex,
                            JoinRetryPolicy.failureCode(result.value),
                            result.value.message,
                        )
                        return result
                    }
                    if (attemptsStarted < JoinRetryPolicy.MAX_ATTEMPTS) {
                        val retryDelayMs = JoinRetryPolicy.retryDelayMs(attemptsStarted)
                        val elapsedMs = clockMs() - joinStartMs
                        if (!JoinRetryPolicy.hasTimeForAnotherAttempt(
                                elapsedMs,
                                retryDelayMs,
                                budgetMs,
                            )
                        ) {
                            logger.w { "[join] No time left for another attempt after ${elapsedMs}ms" }
                            break
                        }
                        if (JoinRetryPolicy.isTransportFailure(result.value)) {
                            clientImpl.evictIdleCoordinatorConnections()
                        }
                        delay(retryDelayMs)
                        if (lifecycle.hasLeaveStarted()) {
                            logger.i { "[join] Leave started before the retry — not retrying" }
                            return result
                        }
                        logger.w { "[join] Retrying join (attempt ${attemptsStarted + 1})" }
                    }
                }
            }
            return failJoinAfterAttempts(
                attemptsStarted,
                "Join failed after $attemptsStarted attempts",
                exhaustedFailureCode(lastFailure),
                lastFailure ?: Error.GenericError("Join failed after $attemptsStarted attempts"),
            )
        }

        return try {
            withTimeout(budgetMs) { runAttempts() }
        } catch (e: TimeoutCancellationException) {
            // The deadline cancelled the attempt in flight. joinInternal already discarded a
            // session it had installed; this records the failure. The caller gets a NetworkError
            // for that deadline; the last attempt never produced one of its own.
            logger.w { "[join] Join deadline of ${budgetMs}ms elapsed during attempt $attemptsStarted" }
            val message = "Join timed out after $attemptsStarted attempts"
            failJoinAfterAttempts(
                attemptsStarted,
                message,
                AnalyticsCallAbortReason.REQUEST_TIMEOUT.name,
                Error.NetworkError(
                    message = message,
                    serverErrorCode = -1,
                    statusCode = -1,
                    cause = e,
                ),
            )
        }
    }

    /**
     * The code follows the last failed attempt. A last attempt that timed out is
     * [AnalyticsCallAbortReason.REQUEST_TIMEOUT], including when earlier attempts received a
     * response. A last attempt that was rate-limited (HTTP 429) is reported as `"429"`. Other
     * exhausted responses, such as 503, stay [AnalyticsCallAbortReason.RETRY_EXHAUSTED].
     */
    private fun exhaustedFailureCode(error: Error?): String = when {
        error != null && JoinRetryPolicy.isClientTimeout(error) ->
            AnalyticsCallAbortReason.REQUEST_TIMEOUT.name
        error != null && JoinRetryPolicy.isRateLimited(error) ->
            JoinRetryPolicy.failureCode(error)
        else -> AnalyticsCallAbortReason.RETRY_EXHAUSTED.name
    }

    /**
     * Records a join that used up its attempts or its deadline. A leave that already started
     * keeps the state it published.
     *
     * [error] is what [join] returns. For an exhausted retry that is the last attempt's error, so
     * a 429 or 503 keeps its HTTP status and server code. For the join deadline it is a
     * [Error.NetworkError] describing the timeout. [summary] stays on the analytics event.
     */
    private fun failJoinAfterAttempts(
        attempts: Int,
        summary: String,
        failureCode: String,
        error: Error,
    ): Failure {
        if (lifecycle.hasLeaveStarted()) {
            logger.i { "[join] Leave started before the join failure was recorded" }
            return Failure(Error.GenericError(summary))
        }
        sessionManager.setActiveSession(null)
        state._connection.value = RealtimeConnection.Failed(error)
        callAnalytics.joinAnalytics.onJoinRequestRetryExhausted(
            attempts,
            failureCode,
            summary,
        )
        logger.e { "[join] Giving up after $attempts attempts: $error" }
        return Failure(error)
    }

    private fun initializeMediaFromSettings() {
        // We initialise the camera, mic and speaker according to local + backend settings
        // only when the call is joined to make sure we don't switch and override
        // the settings during a call.
        val settings = state.settings.value
        if (settings != null) {
            media.updateMediaManagerFromSettings(settings)
        } else {
            logger.w {
                "[join] Call settings were null - this should never happen after a call " +
                    "is joined. MediaManager will not be initialised with server settings."
            }
        }
    }

    suspend fun joinAndRing(
        members: List<String>,
        createOptions: CreateCallOptions? = CreateCallOptions(members),
        video: Boolean = isVideoEnabled(),
        callJoinInterceptor: CallJoinInterceptor? = null,
    ): Result<RtcSession> = withInterceptorWaiter(callJoinInterceptor) {
        logger.d { "[joinAndRing] #ringing; #track; members: $members, video: $video" }
        joinAndRingFlight.run(
            JOIN_AND_RING_FLIGHT_KEY,
            attachment = callJoinInterceptor,
            onCoalesced = { syncCallJoinInterceptor() },
            onLeader = { syncCallJoinInterceptor() },
            cancelIfLastWaiter = false,
        ) {
            executeJoinAndRing(members, createOptions)
        }.fold(
            onSuccess = { it },
            onFailure = { error ->
                Failure(
                    Error.ThrowableError(
                        message = error.message ?: "Join-and-ring single-flight failed",
                        cause = error,
                    ),
                )
            },
        )
    }

    private suspend fun executeJoinAndRing(
        members: List<String>,
        createOptions: CreateCallOptions?,
    ): Result<RtcSession> {
        if (joinAndRingCompleted.get()) {
            joinedSession()?.let { existing ->
                logger.d { "[joinAndRing] Already completed — returning existing session" }
                syncCallJoinInterceptor()
                return Success(existing)
            }
        }
        state.toggleJoinAndRingProgress(true)
        var succeeded = false
        return try {
            val joinResult = joinWithFlight(
                create = false,
                createOptions = createOptions,
                ring = false,
                notify = false,
                hintHighScaleLivestreamPublisher = null,
                enableHlsPlayback = false,
                // The call-scoped joinAndRing job is not cancelled with the Activity waiter.
                // Interceptor ownership stays on the live join/joinAndRing caller jobs.
                callJoinInterceptor = null,
                initializeMedia = false,
            )
            val result = when (joinResult) {
                is Success -> completeJoinAndRing(joinResult.value, members)
                is Failure -> joinResult
            }
            succeeded = result is Success
            if (succeeded) {
                joinAndRingCompleted.set(true)
            }
            result
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            if (!succeeded) {
                state.toggleJoinAndRingProgress(false)
            }
        }
    }

    private suspend fun completeJoinAndRing(
        rtcSession: RtcSession,
        members: List<String>,
    ): Result<RtcSession> {
        logger.d { "[joinAndRing] Joined #ringing; #track; ring: $members" }
        if (lifecycle.hasLeaveStarted()) {
            pendingDeferredMediaInit.set(false)
            logger.i { "[joinAndRing] Leave started before ring — skipping ring" }
            return Failure(Error.GenericError("Call left during joinAndRing"))
        }
        if (!joinAndRingDidRing.get()) {
            val ringResult = apiClient.ring(RingCallRequest(isVideoEnabled(), members))
            // Cancellation must propagate. Treating it as ring failure would leave the call.
            currentCoroutineContext().ensureActive()
            if (ringResult !is Success) {
                val error = (ringResult as Failure).value
                logger.e { "[joinAndRing] Ring failed #ringing; #track; error: $error" }
                pendingDeferredMediaInit.set(false)
                state.toggleJoinAndRingProgress(false)
                lifecycle.leave(
                    CallLeaveReason.Backend(
                        BackendCause.RING_FAILED,
                        message = "ring-failed (${error.message})",
                    ),
                )
                return ringResult
            }
            joinAndRingDidRing.set(true)
        }

        if (lifecycle.hasLeaveStarted()) {
            pendingDeferredMediaInit.set(false)
            logger.i { "[joinAndRing] Leave started during ring — skipping outgoing ring setup" }
            return Failure(Error.GenericError("Call left during joinAndRing"))
        }

        logger.d { "[joinAndRing] Ringed #ringing; #track; ring: $members" }
        // registerOutgoingRing registers the ringing call AND starts the outgoing call
        // foreground service (which registers Telecom when available), like the create-with-ring
        // path does. markRinging alone never started the service here, so the caller had no
        // outgoing notification (setActiveCall logs "Outgoing call service should already be
        // running").
        callRegistry.registerOutgoingRing()
        // Wait for Telecom registration to settle before initializing media so MicrophoneManager
        // observes TelecomCall.Registered and skips starting AudioSwitch, letting Telecom own
        // communication audio mode first.
        callRegistry.awaitOutgoingTelecomRegistration()
        if (lifecycle.hasLeaveStarted()) {
            pendingDeferredMediaInit.set(false)
            logger.i { "[joinAndRing] Leave started while awaiting Telecom — skipping media init" }
            return Failure(Error.GenericError("Call left during joinAndRing"))
        }
        // An event that arrived before the ring completed (e.g. call.session_started)
        // computed the ringing state without the ringing call registered. Recompute so
        // the state cannot stay Idle when no further coordinator event arrives.
        state.updateRingingState()
        if (pendingDeferredMediaInit.compareAndSet(true, false) &&
            state._playbackType.value !is PlaybackType.Hls
        ) {
            initializeMediaFromSettings()
        }
        return Success(rtcSession)
    }

    fun isPermanentError(error: Any): Boolean =
        !(error is Error && JoinRetryPolicy.isRetryable(error))

    /**
     * The coordinator picks an SFU without a location hint, so a failed lookup falls back to
     * [MISSING_LOCATION] instead of failing the join. A successful lookup is cached by
     * [StreamVideoClient.getCachedLocation]; after a failed one, the next attempt looks up again.
     */
    private suspend fun resolveLocation(): String =
        when (val result = clientImpl.getCachedLocation()) {
            is Success -> result.value
            is Failure -> {
                logger.w {
                    "[joinInternal] Location lookup failed, joining without a hint: ${result.value.message}"
                }
                MISSING_LOCATION
            }
        }

    /**
     * Performs one join attempt: coordinator round-trip, [RtcSession] creation and SFU connect.
     *
     * Direct callers (tests, retry loop) must not build a second session while one is live.
     * The already-joined check here enforces that; [executeJoin] also gates before setup.
     */
    suspend fun joinInternal(
        create: Boolean = false,
        createOptions: CreateCallOptions? = null,
        ring: Boolean = false,
        notify: Boolean = false,
        hintHighScaleLivestreamPublisher: Boolean? = null,
        enableHlsPlayback: Boolean = false,
        joinAnalyticsModel: JoinAnalyticsModel,
    ): Result<RtcSession> {
        // Gate before any teardown: cancelSfuObservers() would leave the live session without
        // its SFU event subscription, and only monitorSession() (further down, on the new-session
        // path) restores it.
        joinedSession()?.let { existing ->
            logger.i { "[joinInternal] Call already joined — returning existing session" }
            existing.sfuTracer.trace(
                "join-already-joined",
                "joinInternal() while session already live",
            )
            return Success(existing)
        }

        sessionManager.nonFastReconnectAttempts = 0
        sessionManager.rejoinRateLimiter.reset()
        sessionMonitor.cancelSfuObservers()

        logger.d {
            "[joinInternal] #track; create: $create, ring: $ring, notify: $notify, createOptions: $createOptions"
        }

        sessionManager.connectStartTime = System.currentTimeMillis()

        // step 1. call the join endpoint to get a list of SFUs
        val location = resolveLocation()
        sessionManager.location = location

        val options = createOptions
            ?: if (create) {
                CreateCallOptions()
            } else {
                null
            }
        // Declared only on this first join, and only when the caller opted in and a player
        // exists to play the grant. Rejoin and migrate call joinRequest without capabilities,
        // so they keep receiving SFU credentials. A grant without a player cannot fall back.
        val playbackCapabilities = if (enableHlsPlayback) {
            hlsPlayerFactory()?.let { listOf(PlaybackResponse.Type.Hls.value) }
        } else {
            null
        }
        val result =
            apiClient.joinRequest(
                options,
                location,
                ring = ring,
                notify = notify,
                hintHighScaleLivestreamPublisher = hintHighScaleLivestreamPublisher,
                joinAnalyticsModel = joinAnalyticsModel,
                // The coordinator rejects a join whose flag disagrees with the call. This is
                // the first join; rejoin / migrate omit it and CallApiClient reads the manager.
                e2ee = state.e2eeEnabled.value,
                playbackCapabilities = playbackCapabilities,
            )

        if (result !is Success) {
            return result as Failure
        }
        result.value.playback?.let { playback ->
            if (playbackCapabilities == null) {
                logger.e {
                    "[joinInternal] Playback granted for a join that did not opt into HLS " +
                        "(type=${playback.type})"
                }
                return Failure(Error.GenericError("Unsupported playback type: ${playback.type}"))
            }
            return joinPlayback(playback, result.value)
        }
        val sfuToken = result.value.credentials.token
        val sfuUrl = result.value.credentials.server.url
        val sfuWsUrl = result.value.credentials.server.wsEndpoint
        val sfuName = result.value.credentials.server.edgeName
        val iceServers = result.value.credentials.iceServers.map { it.toIceServer() }
        val localSession = sessionFactory.create(
            sessionId = sessionManager.sessionId,
            sessionCounter = 0,
            sfuUrl = sfuUrl,
            sfuWsUrl = sfuWsUrl,
            sfuToken = sfuToken,
            sfuName = sfuName,
            iceServers = iceServers,
        )
        sessionManager.setActiveSession(localSession)

        state._connection.value = RealtimeConnection.Joined(localSession)

        // [scope] cancellation (leave / call cleanup) aborts this call-scoped job. Waiter
        // cancel does not — [join] uses cancelIfLastWaiter = false. If leave hits after the
        // session is installed, clear it — otherwise the idempotent join() path returns
        // Success(zombie) and we keep a half-joined participant (PARTICIPANT_NOT_FOUND).
        try {
            return completeJoinAfterSessionInstall(localSession, result.value)
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                logger.w {
                    "[joinInternal] Join cancelled after session install — discarding session"
                }
                reconnector.cancelActiveReconnect()
                discardFailedSession(localSession)
                if (state._connection.value is RealtimeConnection.Joined ||
                    state._connection.value is RealtimeConnection.Reconnecting
                ) {
                    state._connection.value = RealtimeConnection.Disconnected
                }
            }
            throw ce
        }
    }

    private fun joinedSession(): RtcSession? =
        sessionManager.session.value ?: sessionManager.playbackSession

    /**
     * Completes a join the backend served as HLS playback. No SFU connection is made, so the
     * session monitor (SFU events, network-driven reconnects) and the stats reporter never start.
     * The returned session is held as [CallSessionManager.playbackSession], never as the active
     * session, and the call's [HlsPlayer] as [CallSessionManager.hlsPlayer].
     */
    private fun joinPlayback(
        playback: PlaybackResponse,
        joinResponse: JoinCallResponse,
    ): Result<RtcSession> {
        val playlistUrl = playback.playlistUrl
        // Only an absolute https URL is played; a blank or malformed one fails the join.
        val isHttpsUrl = playlistUrl.toHttpUrlOrNull()?.isHttps == true
        val createPlayer = hlsPlayerFactory()
        if (playback.type != PlaybackResponse.Type.Hls || !isHttpsUrl || createPlayer == null) {
            logger.e {
                "[joinInternal] Unsupported playback (type=${playback.type}, " +
                    "hasHttpsUrl=$isHttpsUrl, hasPlayer=${createPlayer != null})"
            }
            return Failure(Error.GenericError("Unsupported playback type: ${playback.type}"))
        }
        // The grant is installed below without suspending, so a leave that started while
        // joinRequest was in flight cannot cancel it. The lock keeps that leave from landing
        // between the check and the writes.
        return lifecycle.withLeaveLock {
            if (lifecycle.hasLeaveStarted()) {
                logger.w { "[joinPlayback] Leave already started — discarding HLS grant" }
                return@withLeaveLock Failure(
                    Error.GenericError("Call left before HLS playback started"),
                )
            }
            val session = createPlaybackSession()
            val player = try {
                createPlayer(playlistUrl)
            } catch (e: Exception) {
                logger.e(e) { "[joinPlayback] Could not create the HLS player" }
                session.cleanup()
                return@withLeaveLock Failure(
                    Error.ThrowableError("Could not create the HLS player", e),
                )
            }
            logger.i { "[joinInternal] Joined with HLS playback (reason=${playback.reason})" }
            sessionManager.playbackSession = session
            installPlayer(player)
            playbackJoinResponse = joinResponse
            val reporter = startHlsStatsReporter(player, joinResponse)
            sessionManager.hlsStatsReporter = reporter
            observePlayback(player, reporter)
            state._playbackType.value = PlaybackType.Hls(playlistUrl)
            state._connection.value = RealtimeConnection.Joined(session)
            callRegistry.markActive()
            state._connection.value = RealtimeConnection.Connected
            observePlaybackEnded()
            observeLiveEnded()
            Success(session)
        }
    }

    /**
     * Moves HLS playback to [playlistUrl] when the broadcast restarts. A restart writes a new
     * playlist, so the player of the old one would stay ended. Each playlist is its own stats
     * session: the current one sends `ended`, and the new player starts a new one. Ignored when the
     * call is not playing HLS or already plays this playlist.
     */
    fun onHlsBroadcastingStarted(playlistUrl: String) {
        val createPlayer = hlsPlayerFactory() ?: return
        if (playlistUrl.toHttpUrlOrNull()?.isHttps != true) return
        lifecycle.withLeaveLock {
            if (lifecycle.hasLeaveStarted() || sessionManager.playbackSession == null) {
                return@withLeaveLock
            }
            val current = state._playbackType.value as? PlaybackType.Hls ?: return@withLeaveLock
            if (current.playlistUrl == playlistUrl) return@withLeaveLock
            val player = try {
                createPlayer(playlistUrl)
            } catch (e: Exception) {
                logger.e(e) { "[onHlsBroadcastingStarted] Could not create the HLS player" }
                return@withLeaveLock
            }
            logger.i { "[onHlsBroadcastingStarted] Broadcast restarted — switching HLS playlist" }
            // Closed first, so the old player cannot report into the new session.
            sessionManager.hlsPlaybackObserver?.close()
            sessionManager.hlsStatsReporter?.stop()
            val previous = sessionManager.hlsPlayer.value
            previous?.let { safeCall { it.setPlaybackListener(null) } }
            installPlayer(player)
            val reporter = playbackJoinResponse?.let { startHlsStatsReporter(player, it) }
            sessionManager.hlsStatsReporter = reporter
            observePlayback(player, reporter)
            state._playbackType.value = PlaybackType.Hls(playlistUrl)
            previous?.release()
        }
    }

    /**
     * Publishes [player] as the call's player, then applies the call's audio and pause settings
     * to it. Published first: a concurrent `setIncomingAudioEnabled` or `setHlsPlaybackPaused`
     * then either finds this player or has already stored the value read here.
     */
    private fun installPlayer(player: HlsPlayer) {
        sessionManager.hlsPlayer.value = player
        player.setAudioEnabled(sessionManager.hlsAudioEnabled)
        player.setPaused(sessionManager.hlsPaused.value)
    }

    /** Stats reporting is best effort: a reporter that fails to start leaves playback running. */
    private fun startHlsStatsReporter(
        player: HlsPlayer,
        joinResponse: JoinCallResponse,
    ): HlsStatsReporter? = try {
        createHlsStatsReporter(player, joinResponse)
    } catch (e: Exception) {
        logger.e(e) { "[joinPlayback] Could not start HLS stats reporting" }
        null
    }

    /**
     * Listens to [player] for the whole playback, with or without stats: publishes its state and
     * errors to [CallState] and forwards them to [reporter]. A player that rejects the listener
     * still plays; the call then publishes no playback state.
     */
    private fun observePlayback(player: HlsPlayer, reporter: HlsStatsReporter?) {
        val observer = HlsPlaybackObserver(
            playbackState = state._hlsPlaybackState,
            playbackError = state._hlsPlaybackError,
            statsReporter = reporter,
        )
        sessionManager.hlsPlaybackObserver = observer
        try {
            player.setPlaybackListener(observer)
        } catch (e: Exception) {
            logger.e(e) { "[joinPlayback] Could not listen to the HLS player" }
        }
    }

    /**
     * Leaves the call once its session ends while joined over HLS. With no SFU there is no SFU
     * call-ended event, so a missed coordinator `call.ended` event would keep the viewer
     * connected. Reads the session's end time rather than [CallState.endedAt], which is also
     * set when the host goes back to backstage. That return to backstage is handled by
     * [observeLiveEnded]. An end time already set at join does not count. Cancelled when
     * playback is cleared, and leave runs only once, so this never leaves a second time
     * after `call.ended`.
     */
    private fun observePlaybackEnded() {
        val endedAtOnJoin = state.session.value?.endedAt
        sessionManager.playbackEndedJob = scope.launch {
            state.session.map { it?.endedAt }.first { it != null && it != endedAtOnJoin }
            logger.i { "[joinPlayback] Call ended during HLS playback — leaving" }
            lifecycle.leave(
                CallLeaveReason.Backend(
                    cause = BackendCause.CALL_ENDED_EVENT,
                    message = "call-ended-during-hls-playback",
                ),
            )
        }
    }

    /**
     * Leaves an HLS viewer when the livestream stops and the call returns to backstage.
     * WebRTC viewers get that from the SFU `callEnded` event. HLS has no SFU, so this watches
     * [CallState.backstage]. The value already set when playback starts is ignored, so joining
     * a call that is already backstage does not leave. A viewer with
     * [OwnCapability.JoinBackstage] stays. Cancelled when playback is cleared.
     */
    private fun observeLiveEnded() {
        sessionManager.liveEndedJob = scope.launch {
            state.backstage.drop(1).collect { backstage ->
                if (!backstage) return@collect
                if (OwnCapability.JoinBackstage in state.ownCapabilities.value) return@collect
                if (lifecycle.hasLeaveStarted()) return@collect
                logger.i { "[joinPlayback] Live ended during HLS playback — leaving" }
                lifecycle.leave(
                    CallLeaveReason.Backend(
                        cause = BackendCause.CALL_ENDED_EVENT,
                        message = "live-ended-during-hls-playback",
                    ),
                )
            }
        }
    }

    private suspend fun completeJoinAfterSessionInstall(
        localSession: RtcSession,
        joinResponse: JoinCallResponse,
    ): Result<RtcSession> {
        // This is the SFU ws connection.
        val sfuConnectionResult = localSession.connectInternal(
            options = preferredPublishOptions().ifEmpty { null },
        )

        when (sfuConnectionResult) {
            is SfuConnectionResult.Success -> Unit
            is SfuConnectionResult.Failure -> {
                var rejoinJob: Job? = null
                when (sfuConnectionResult.cause) {
                    SfuConnectFailureCause.SocketStateObservationTimeout -> {
                        // REJOIN (not FAST) on purpose: a connect timeout means the initial
                        // join never completed. There is no established SFU session or
                        // negotiated media path to resume, so a FAST resume would likely hit
                        // PARTICIPANT_NOT_FOUND and burn attempts before the loop escalates.
                        // A full REJOIN re-fetches credentials and starts a clean join, which
                        // is the only thing that can actually succeed here.
                        logger.w {
                            "[_join] SFU socket state observation timed out with no recovery started — triggering REJOIN"
                        }
                        rejoinJob = scope.launch {
                            reconnector.reconnect(
                                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
                                "join-recoverable-connect-failure",
                            )
                        }
                    }

                    SfuConnectFailureCause.RecoverableSocketFailure -> {
                        logger.w { "[_join] Recoverable SFU socket failure — awaiting recovery outcome" }
                    }

                    SfuConnectFailureCause.TerminalSocketFailure -> {
                        logger.e {
                            "[_join] Got terminal error while connecting to SFU. Error : $sfuConnectionResult"
                        }
                        sendJoinErrorAnalytics(sfuConnectionResult)
                        discardFailedSession(localSession)
                        return Failure(
                            Error.GenericError(
                                sfuConnectionResult.error.message ?: "RtcSession error occurred.",
                            ),
                        )
                    }
                }

                // A terminal failure already returned above, so only recoverable causes
                // reach this point and the recovery outcome is the only condition left.
                val recovered = try {
                    didReconnectSucceed()
                } catch (ce: CancellationException) {
                    withContext(NonCancellable) {
                        rejoinJob?.cancelAndJoin()
                        reconnector.cancelActiveReconnect()
                    }
                    throw ce
                }
                if (!recovered) {
                    logger.e { "[_join] Could not recover. Error : $sfuConnectionResult" }
                    sendJoinErrorAnalytics(sfuConnectionResult)
                    discardFailedSession(localSession)
                    return Failure(
                        Error.GenericError(
                            sfuConnectionResult.error.message ?: "SFU connection failed",
                        ),
                    )
                }
            }
        }
        val connectedSession = sessionManager.session.value
            ?: return Failure(Error.GenericError("RtcSession was cleared during connection to sfu"))
        callRegistry.markActive()
        // rejoin/migrate recovery swaps in a NEW session and already calls monitorSession()
        // with the recovered join response. fastReconnect recovery — and the normal success
        // path — keep the original session, which is not monitored anywhere else. Only
        // (re)establish monitoring when the session is unchanged, using the response that
        // still matches it, so we neither double-register nor monitor with a stale response.
        if (connectedSession === localSession) {
            sessionMonitor.monitorSession(joinResponse)
        }
        return Success(value = connectedSession)
    }

    /**
     * Tears down every session left after a failed join connect. Clearing the reference
     * alone is not enough: sockets and peer connections stay alive and keep issuing SFU
     * RPCs for a participant that is gone, which the SFU answers with PARTICIPANT_NOT_FOUND.
     *
     * Recoverable failures may already have swapped in a replacement via [CallReconnector]
     * before [didReconnectSucceed] settles as failed. That replacement is not useful once
     * join is returning Failure — tear it down too so nothing live is left behind.
     */
    private fun discardFailedSession(localSession: RtcSession) {
        val active = sessionManager.session.value
        logger.d {
            "[joinInternal] Discarding session(s) after failed join connect " +
                "(activeIsJoinSession=${active === localSession})"
        }
        sessionManager.setActiveSession(null)
        if (active != null && active !== localSession) {
            active.cleanup()
        }
        localSession.cleanup()
    }

    /**
     * Reports the SFU WebSocket join failure to analytics. Only called from the join
     * flow ([joinInternal]) so that reconnect-driven [RtcSession.connectInternal] failures
     * are not counted as join errors. The retry count comes from the session's
     * [RtcSession.sfuWsRetryCount]; the failure reason and abort code come straight from
     * the [SfuConnectionResult.Failure] the connect attempt produced.
     */
    private fun sendJoinErrorAnalytics(failure: SfuConnectionResult.Failure) {
        callAnalytics.sfuAnalytics.onSfuWsCompleted(
            success = false,
            retryCount = sessionManager.session.value?.sfuWsRetryCount?.get() ?: 0,
            failureReason = failure.error.message,
            failureCode = (failure.abortReason ?: AnalyticsCallAbortReason.SFU_ERROR).name,
        )
    }

    /**
     * Suspends until the reconnect loop triggered by a recoverable connection failure
     * reaches a terminal state, returning `true` if the call recovered (became
     * [RealtimeConnection.Connected]) and `false` otherwise
     * ([RealtimeConnection.ReconnectingFailed] / [RealtimeConnection.Disconnected]).
     */
    private suspend fun didReconnectSucceed(): Boolean {
        val terminal = state.connection.first {
            it is RealtimeConnection.Connected ||
                it is RealtimeConnection.ReconnectingFailed ||
                it is RealtimeConnection.Disconnected
        }
        logger.d { "[_join] Reconnect after recoverable connection failure settled on $terminal" }
        return terminal is RealtimeConnection.Connected
    }
}
