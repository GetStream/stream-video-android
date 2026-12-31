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

import io.getstream.log.taggedLogger
import io.getstream.result.Result
import io.getstream.video.android.core.CallLeaveReason
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.RealtimeConnection
import io.getstream.video.android.core.SdkCause
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.analytics.call.CallAnalytics
import io.getstream.video.android.core.call.scope.ScopeProvider
import io.getstream.video.android.core.model.PlaybackType
import io.getstream.video.android.core.socket.common.scope.ClientScope
import io.getstream.video.android.core.socket.common.scope.UserScope
import io.getstream.video.android.core.utils.AtomicUnitCall
import io.getstream.video.android.core.utils.safeCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch

/**
 * Owns the call's lifecycle / teardown: leaving, ending, the single-shot leave guard
 * ([AtomicUnitCall]), the destroyed flag, and the ordered cleanup of state, session,
 * jobs and media.
 *
 * This component is constructed early in [io.getstream.video.android.core.Call] (the reconnect
 * and event pipeline depend on it), so collaborators created later are injected as lazy
 * providers rather than eager values.
 */
internal class CallLifecycleManager(
    private val clientImpl: StreamVideoClient,
    private val sessionManager: CallSessionManager,
    private val scopeProvider: ScopeProvider,
    private val callRegistry: ClientCallRegistry,
    /** Cancels the call's supervisor job and scope once in-flight children complete. */
    private val shutDownJobs: () -> Unit,
    private val state: CallState,
    private val callAnalytics: CallAnalytics,
    private val statsReporter: CallStatsReporter,
    private val media: CallMediaManager,
    private val iceMonitor: CallIceConnectionMonitor,
    // Lazy providers: both sit on a cycle with this component — the connectivity monitor takes the
    // lifecycle manager to leave on timeout, and the session monitor is built from that monitor.
    private val sessionMonitor: () -> SessionMonitor,
    private val connectivityMonitor: () -> CallConnectivityMonitor,
    private val type: String,
    private val id: String,
    private val onLeaveStarted: () -> Unit = {},
    private val onCleanup: () -> Unit = {},
    /** Scope that outlives [StreamVideoClient.cleanup] cancelling the client scope. */
    private val teardownScope: CoroutineScope = UserScope(ClientScope()),
) {
    private val logger by taggedLogger("Call:LifecycleManager:$type:$id")

    private val cid = "$type:$id"

    // Atomic controls. Replaced by [resetLeaveGuard], read from the join path.
    @Volatile
    private var atomicLeave = AtomicUnitCall()

    /**
     * Orders a leave against an HLS grant being installed. [AtomicUnitCall] flips its flag before
     * the leave body runs, so the body takes this lock first: it then either waits for an install
     * already in progress and cleans it up, or runs before the install, which then sees the leave.
     */
    private val leaveLock = Any()

    /** Call has been left and the object is cleaned up and destroyed. */
    var isDestroyed = false

    /**
     * Time (in millis) when the full reconnection flow started. Will be null again once
     * the reconnection flow ends (success or failure)
     */
    private var sfuSocketReconnectionTime: Long? = null

    /** Resets the leave guard so a fresh join can run after a previous leave. */
    fun resetLeaveGuard() {
        synchronized(leaveLock) {
            atomicLeave = AtomicUnitCall()
            isDestroyed = false
        }
    }

    /**
     * True from the start of [leave] until the next [resetLeaveGuard]. [isDestroyed] cannot
     * stand in for it: join resets that flag, and leave still has to stay visible while a
     * concurrent join is waiting.
     */
    fun hasLeaveStarted(): Boolean = atomicLeave.hasBeenCalled

    /** Result of the in-flight or completed [end] request, or null if it never returned. */
    @Volatile
    private var completedEndCall: Result<Unit>? = null

    fun endCallResult(): Result<Unit>? = completedEndCall

    fun recordEndCallResult(result: Result<Unit>) {
        completedEndCall = result
    }

    /**
     * Runs [block] without interleaving it with [leave]. Playback install uses this: it does not
     * suspend, so cancelling the call scope cannot stop it from running after leave has started.
     */
    fun <T> withLeaveLock(block: () -> T): T = synchronized(leaveLock, block)

    fun leave(reason: CallLeaveReason) {
        logger.d { "[leave] #ringing; call_cid:$cid" }
        internalLeave(reason)
    }

    fun leave(reason: String = "user") {
        logger.d { "[leave] #ringing; no args, call_cid:$cid" }
        internalLeave(CallLeaveReason.Custom(reason))
    }

    private fun internalLeave(reason: CallLeaveReason) = atomicLeave {
        // Clear accept caches under the same lock as the post-accept cache writes, so a
        // finishing accept cannot repopulate them after leave has started.
        synchronized(leaveLock) {
            onLeaveStarted()
        }
        // Barrier only, see [leaveLock]: waits out a grant that is mid-install.
        synchronized(leaveLock) { }
        stopConnectionMonitors()
        callAnalytics.stopObservers()
        sessionMonitor().cancelSfuObservers()
        state._connection.value = RealtimeConnection.Disconnected
        clearPlayback()
        // The ring this call answered is over once the call is left; a later ring brings its own id.
        state.clearRingId()
        logger.v { "[leave] #ringing; call_id = $id" }
        if (isDestroyed) {
            logger.w { "[leave] #ringing; Call already destroyed, ignoring" }
            return@atomicLeave
        }
        isDestroyed = true

        sfuSocketReconnectionTime = null

        // Check audio ownership before detaching from the client registry so we can release
        // process-wide audio routing immediately without waiting for sendCallStats/sendLeaveEvent
        // and without disturbing a newer active call.
        val shouldReleaseAudioRouting = ownsAudioRouting()

        media.disableLocalCapture()

        if (shouldReleaseAudioRouting) {
            media.releaseAudioRouting()
        }

        callRegistry.detach()

        // Client cleanup cancels [clientImpl.scope] around leave. Run teardown on a scope
        // that survives that cancel so session, factory, and EGL release still happen.
        teardownScope.launch {
            val leaveReason = "[reason=${reason::class.simpleName}, message=${reason.message}]"
            callAnalytics.onCallLeave(sessionManager.session, reason)
            safeCall {
                sessionManager.session.value?.sfuTracer?.trace("leave-call", leaveReason)
                sessionManager.session.value?.sendCallStats()
            }
            // Must complete before cleanup() cancels the session's supervisor job.
            safeCall { sessionManager.session.value?.sendLeaveEvent(leaveReason) }
            cleanup()
        }
    }

    /** ends the call for yourself as well as other users */
    suspend fun end(): Result<Unit> {
        // Local leave must still run if the end request is cancelled. apiCall rethrows
        // CancellationException, and skipping leave would keep capture and audio routing up.
        try {
            completedEndCall = null
            val result = clientImpl.endCall(type, id)
            // apiCall can turn cancellation into Result.Failure. Do not record that as a
            // completed end request, or the client-side retry will skip the second endCall.
            currentCoroutineContext().ensureActive()
            completedEndCall = result
            return result
        } finally {
            leave(
                CallLeaveReason.SdkDriven(
                    cause = SdkCause.END_CALL,
                    message = "CALL_ENDED", // Call ended by local user
                ),
            )
        }
    }

    fun cleanup() {
        // monitor.stop()
        state.cleanup()
        onCleanup()
        sessionManager.session.value?.cleanup()
        shutDownJobs()
        statsReporter.stop()
        media.cleanup(releaseAudioRouting = ownsAudioRouting())
        sessionManager.setActiveSession(null)
        clearPlayback()
        // Cleanup the call's scope provider
        scopeProvider.cleanup()
    }

    /**
     * Returns true when this call owns (or may own) process-wide audio routing: either it is the
     * client's active call, or no call is active (e.g. pre-join preview or failed join). When a
     * different call is currently active, that call owns [android.media.AudioManager] mode and
     * audio focus, so this call must not release audio routing on its behalf.
     */
    private fun ownsAudioRouting(): Boolean {
        val activeCall = clientImpl.state.activeCall.value
        return activeCall == null || activeCall.cid == cid
    }

    private fun clearPlayback() {
        // Closed first: a player callback still in flight cannot publish state or reach the
        // reporter once this returns.
        sessionManager.hlsPlaybackObserver?.close()
        sessionManager.hlsPlaybackObserver = null
        sessionManager.hlsStatsReporter?.stop()
        sessionManager.hlsStatsReporter = null
        sessionManager.playbackEndedJob?.cancel()
        sessionManager.playbackEndedJob = null
        sessionManager.liveEndedJob?.cancel()
        sessionManager.liveEndedJob = null
        // Taken atomically: leave and cleanup() both clear playback and may run concurrently, and
        // only the one that takes the player releases it.
        val player = sessionManager.hlsPlayer.getAndUpdate { null }
        // Same lock as setHlsPlaybackPaused, so a pause that passed its check cannot write after this.
        withLeaveLock { sessionManager.hlsPaused.value = false }
        state._playbackType.value = PlaybackType.WebRtc
        state._hlsPlaybackState.value = null
        state._hlsPlaybackError.value = null
        sessionManager.playbackSession?.cleanup()
        sessionManager.playbackSession = null
        if (player != null) {
            safeCall { player.setPlaybackListener(null) }
            player.release()
        }
    }

    /** Stops the ICE and connectivity monitors. */
    private fun stopConnectionMonitors() {
        iceMonitor.stop()
        connectivityMonitor().cancelLeaveTimeout()
        connectivityMonitor().unsubscribe()
    }
}
