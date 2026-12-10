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
import io.getstream.video.android.core.call.EmptyRtcSession
import io.getstream.video.android.core.call.RtcSession
import io.getstream.video.android.core.call.hls.HlsPlaybackObserver
import io.getstream.video.android.core.call.hls.HlsPlayer
import io.getstream.video.android.core.call.hls.HlsStatsReporter
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Owns the live RTC session state for a call and the bookkeeping shared across the
 * join / reconnect flows: the current [session], the participant [sessionId], the cached
 * SFU [location], reconnect attempt counters and connect/reconnect timestamps.
 *
 * Keeping this state in a single component gives the join, reconnect, connectivity and
 * lifecycle collaborators a single source of truth to depend on.
 */
internal class CallSessionManager() {
    private val logger by taggedLogger("Video:CallSessionManager")

    private val _session: MutableStateFlow<RtcSession?> = MutableStateFlow(null)

    /**
     * The live RTC session that handles all real time communication for video and audio.
     * Read-only to collaborators — mutate exclusively through [setActiveSession] so there is a
     * single, unidirectional write path for the session.
     */
    val session: StateFlow<RtcSession?> = _session.asStateFlow()

    /**
     * Sole write path for [session]: swaps in a new RTC session or clears it with `null`.
     *
     * An [EmptyRtcSession] is rejected and the current session is kept: the reconnect, leave and
     * stats paths read the active session as a live SFU connection, which it does not have.
     */
    fun setActiveSession(rtcSession: RtcSession?) {
        if (rtcSession is EmptyRtcSession) {
            logger.e { "[setActiveSession] Rejected: EmptyRtcSession must not be the active session" }
            return
        }
        _session.value = rtcSession
    }

    /**
     * The [EmptyRtcSession] returned by `join()` when the backend served HLS playback. Held
     * apart from [session] so a repeated `join()` returns it instead of joining again.
     */
    @Volatile
    var playbackSession: RtcSession? = null

    /** The call's HLS player. Set and cleared together with [playbackSession]. */
    val hlsPlayer = MutableStateFlow<HlsPlayer?>(null)

    /**
     * Whether [hlsPlayer] plays audio, as last set by `Call.setIncomingAudioEnabled`. Applied to
     * every player the call installs, so a mute also covers a player created later.
     */
    @Volatile
    var hlsAudioEnabled: Boolean = true

    /**
     * Persisted incoming WebRTC audio preference (call-wide default and per-session overrides)
     * as last set by `Call.setIncomingAudioEnabled`. Held here so it applies to newly attached
     * remote audio tracks and survives subscriber recreation on rejoin or SFU migration.
     */
    val incomingAudioPreference: IncomingAudioPreference = IncomingAudioPreference()

    /**
     * Records the incoming audio preference for all participants ([sessionIds] == `null`) or for
     * specific [sessionIds], keeping [hlsAudioEnabled] in sync on call-wide changes.
     */
    fun updateIncomingAudioPreference(enabled: Boolean, sessionIds: List<String>? = null) {
        incomingAudioPreference.update(enabled, sessionIds)
        if (sessionIds == null) {
            hlsAudioEnabled = incomingAudioPreference.isDefaultEnabled()
        }
    }

    /**
     * Whether [hlsPlayer] is paused, as last set by `Call.setHlsPlaybackPaused`. Applied to every
     * player the call installs, and cleared when the call leaves. A pause requested after leave
     * has started is ignored, so it cannot carry into the next join.
     */
    val hlsPaused = MutableStateFlow(false)

    /** Reports [hlsPlayer] playback to `hls_stats`, unless HLS stats are turned off. */
    @Volatile
    var hlsStatsReporter: HlsStatsReporter? = null

    /** The SDK's listener on [hlsPlayer]. Set and cleared together with [playbackSession]. */
    @Volatile
    var hlsPlaybackObserver: HlsPlaybackObserver? = null

    /**
     * Leaves the call when it ends during HLS playback, see [CallJoinCoordinator]. Started and
     * cancelled together with [playbackSession].
     */
    @Volatile
    var playbackEndedJob: Job? = null

    /**
     * Leaves an HLS viewer without `join-backstage` when the livestream returns to backstage.
     * Started and cancelled together with [playbackSession].
     */
    @Volatile
    var liveEndedJob: Job? = null

    var sessionId = UUID.randomUUID().toString()

    val unifiedSessionId = UUID.randomUUID().toString()

    /** Cached SFU location used when (re)joining a call. */
    var location: String? = null

    /** Increment this only for REJOIN and MIGRATION strategies. */
    var nonFastReconnectAttempts = 0

    /** Rolling-window budget for REJOIN and MIGRATE attempts; reset on every fresh join. */
    val rejoinRateLimiter = RejoinRateLimiter()

    var connectStartTime = 0L
    var reconnectStartTime = 0L

    /** Seconds elapsed since [connectStartTime], for the connection-time telemetry. */
    fun connectionTimeSeconds(): Float = (System.currentTimeMillis() - connectStartTime) / 1000f

    /** Seconds elapsed since [reconnectStartTime], for the reconnection-time telemetry. */
    fun reconnectionTimeSeconds(): Float =
        (System.currentTimeMillis() - reconnectStartTime) / 1000f

    /**
     * SFU IDs (edge names) that have already failed for this call, sent as `migrating_from_list`
     * so the coordinator can steer the next join away from them.
     *
     * Written by the reconnect flow and read when building the join request. It lives here rather
     * than in either of those components so neither has to depend on the other.
     */
    private val failedSfuIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Adds the given SFU ID to the failed set. Blank IDs are ignored. */
    fun addFailedSfuId(sfuId: String) {
        if (sfuId.isBlank()) return
        failedSfuIds.add(sfuId)
    }

    /** Returns a snapshot of failed SFU IDs to send as `migrating_from_list`. */
    fun failedSfuIdsSnapshot(): List<String> = failedSfuIds.toList()

    /** Clears the failed SFU list (e.g. after a successful join). */
    fun clearFailedSfuIds() {
        failedSfuIds.clear()
    }

    /**
     * Fast-reconnect deadline (in millis), updated at runtime from the SFU's
     * `fastReconnectDeadlineSeconds`. Written by the session observer and read by the
     * reconnect loop and the connectivity monitor, so it lives with the other shared
     * reconnect bookkeeping.
     */
    var reconnectDeadlineMillis: Int = 10_000
}
