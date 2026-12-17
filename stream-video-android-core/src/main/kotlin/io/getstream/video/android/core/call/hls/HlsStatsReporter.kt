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

package io.getstream.video.android.core.call.hls

import android.os.Build
import io.getstream.android.video.api.generated.models.HLSPlaybackStats
import io.getstream.android.video.api.generated.models.HLSPlayerEvent
import io.getstream.android.video.api.generated.models.JoinCallResponse
import io.getstream.android.video.api.generated.models.ReportHLSStatsRequest
import io.getstream.log.taggedLogger
import io.getstream.video.android.core.BuildConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.math.min

/** What the reporter needs from the `join_call` response that sent the viewer to HLS. */
internal class HlsStatsConfig(
    val callSessionId: String,
    val statsToken: String,
    val unifiedSessionId: String,
    val intervalMs: Long,
) {
    companion object {
        const val DEFAULT_INTERVAL_MS = 10_000L

        /**
         * Returns null, so no reports are sent, when the app turned stats reporting off, the
         * backend sent `enable_hls_stats: false`, or the response has no stats token or call
         * session. A missing `enable_hls_stats` does not stop reporting.
         */
        fun from(
            response: JoinCallResponse,
            unifiedSessionId: String,
            statsReportingEnabled: Boolean = true,
        ): HlsStatsConfig? {
            if (!statsReportingEnabled) return null
            val options = response.statsOptions
            if (options.enableHlsStats == false) return null
            val statsToken = response.playback?.statsToken?.takeIf { it.isNotBlank() } ?: return null
            val callSessionId = response.call.currentSessionId.takeIf { it.isNotBlank() } ?: return null
            val intervalMs = options.reportingHlsIntervalMs?.takeIf { it > 0 }
                ?: options.reportingIntervalMs.takeIf { it > 0 }
            return HlsStatsConfig(
                callSessionId = callSessionId,
                statsToken = statsToken,
                unifiedSessionId = unifiedSessionId,
                intervalMs = intervalMs?.toLong() ?: DEFAULT_INTERVAL_MS,
            )
        }
    }
}

/** SDK and OS sent on every report. */
internal class HlsStatsClientInfo(
    val sdk: String,
    val sdkVersion: String,
    val os: String,
    val osVersion: String,
) {
    companion object {
        fun current(): HlsStatsClientInfo = HlsStatsClientInfo(
            sdk = "stream-android",
            sdkVersion = BuildConfig.STREAM_VIDEO_VERSION,
            os = "Android",
            osVersion = Build.VERSION.RELEASE.orEmpty(),
        )
    }
}

/**
 * Reports one HLS playback session of a call to `hls_stats`: `started` when the player starts
 * loading, `stats` every [HlsStatsConfig.intervalMs] once playback first plays, and `ended` from
 * [stop] or when the stream ends. Every session that started loading sends both `started` and
 * `ended`, so the session shows on the call timeline even if it never played: a session that
 * fails before its first frame cannot recover, so it ends there with the error. Every report
 * carries the same `user_session_id`.
 *
 * Reports are sent one at a time. Player events ride on the next report and are dropped only
 * once it is handled: a failed `stats` report keeps them for the next interval, and `started` and
 * `ended` are retried with backoff. A 403 means the stats token is no longer valid, so the
 * session stops reporting.
 */
internal class HlsStatsReporter(
    private val config: HlsStatsConfig,
    private val player: HlsPlayer,
    private val delivery: HlsStatsDelivery,
    private val scope: CoroutineScope,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val clock: HlsStatsClock = HlsStatsClock.System,
    private val clientInfo: HlsStatsClientInfo = HlsStatsClientInfo.current(),
    private val retryDelaysMs: List<Long> = DEFAULT_RETRY_DELAYS_MS,
) {
    companion object {
        const val TYPE_STARTED = "started"
        const val TYPE_STATS = "stats"
        const val TYPE_ENDED = "ended"
        const val END_REASON_LEFT = "left"
        const val END_REASON_ERROR = "error"
        const val MAX_EVENTS_PER_REPORT = 100
        val DEFAULT_RETRY_DELAYS_MS = listOf(1_000L, 2_000L, 4_000L)

        private const val MAX_SDK_LENGTH = 50
        private const val MAX_CLIENT_FIELD_LENGTH = 64
        private const val MAX_ERROR_CODE_LENGTH = 128
    }

    private val logger by taggedLogger("Video:HlsStatsReporter")
    private val userSessionId = UUID.randomUUID().toString()
    private val collector = HlsStatsCollector(clock)
    private val sendMutex = Mutex()
    private val lock = Any()

    // Guarded by [lock]. [startedJob] is set once the player starts loading, [statsJob] once
    // playback first plays.
    private var stopped = false
    private var startedJob: Job? = null
    private var statsJob: Job? = null

    /** Wall time of `started`, taken when loading begins. Retries reuse it. Guarded by [lock]. */
    private var startedAtMs: Long? = null

    /** Wall time of `ended`, taken in [stop]. A later stats report must not pass it. */
    @Volatile
    private var endedAtMs: Long? = null

    @Volatile
    private var tokenRejected = false

    /** True once the backend has handled `started`, so `ended` never arrives on its own. */
    @Volatile
    private var startedSent = false

    /**
     * The player moved to [state], forwarded by [HlsPlaybackObserver]. The first state, usually
     * [HlsPlaybackState.Loading], begins the session; periodic stats begin when playback first
     * plays. [HlsPlaybackState.Ended] means the broadcast stopped and the viewer has watched all
     * of it, so the session ends there; a restart starts a new one.
     */
    fun onPlaybackStateChanged(state: HlsPlaybackState) {
        begin()
        if (collector.onState(state)) startStats()
        if (state == HlsPlaybackState.Ended) stop()
    }

    /**
     * Playback failed with [code], forwarded by [HlsPlaybackObserver]. Before the first frame the
     * session cannot recover, so it ends here with the error.
     */
    fun onPlaybackError(code: String) {
        collector.onError(code.take(MAX_ERROR_CODE_LENGTH))
        begin()
        val played = synchronized(lock) { statsJob != null }
        if (!played) stop()
    }

    /** A load failed and the player retries it, forwarded by [HlsPlaybackObserver]. */
    fun onLoadError(code: String) {
        collector.onLoadError(code.take(MAX_ERROR_CODE_LENGTH))
        begin()
    }

    /** The player rendered a first frame to a surface, forwarded by [HlsPlaybackObserver]. */
    fun onFirstFrameRendered() {
        collector.onFirstFrame()
        begin()
    }

    /**
     * Ends the session: stops periodic reports and ignores later player events, then sends
     * `ended`, with stats if playback played. Sends nothing if the player never started loading.
     * `ended` is stamped here, not when the request is delivered: an offline `started` can still
     * be retrying, and that wait must not move the time the viewer left. `started` keeps the time
     * loading began, including a re-send after those retries give up. Safe to call more than once,
     * from any thread.
     */
    fun stop() {
        val started: Job?
        val stats: Job?
        val startedAt: Long?
        val endedAt: Long
        synchronized(lock) {
            if (stopped) return
            stopped = true
            endedAt = clock.wallMs()
            endedAtMs = endedAt
            started = startedJob
            stats = statsJob
            startedAt = startedAtMs
        }
        collector.finish()
        stats?.cancel()
        if (started == null) return
        scope.launch {
            // Waits for an in-flight `started` instead of cancelling it, which could send it twice.
            started.join()
            stats?.join()
            if (!startedSent) send(TYPE_STARTED, withStats = false, retry = true, at = startedAt)
            send(TYPE_ENDED, withStats = stats != null, retry = true, at = endedAt)
        }
    }

    private fun begin() {
        synchronized(lock) {
            if (stopped || startedJob != null) return
            val at = clock.wallMs()
            startedAtMs = at
            startedJob = scope.launch { send(TYPE_STARTED, withStats = false, retry = true, at = at) }
        }
    }

    private fun startStats() {
        synchronized(lock) {
            if (stopped || statsJob != null) return
            val started = startedJob
            statsJob = scope.launch {
                started?.join()
                while (isActive && !tokenRejected) {
                    delay(config.intervalMs)
                    send(TYPE_STATS, withStats = true, retry = false)
                }
            }
        }
    }

    private suspend fun send(
        type: String,
        withStats: Boolean,
        retry: Boolean,
        at: Long? = null,
    ) = sendMutex.withLock {
        var attempt = 0
        while (!tokenRejected) {
            val metrics = if (withStats) readMetrics() else null
            val events = collector.pendingEvents(MAX_EVENTS_PER_REPORT)
            val result = delivery.deliver(
                buildReport(
                    type = type,
                    stats = if (withStats) collector.stats(metrics) else null,
                    events = events,
                    timestamp = at,
                ),
            )
            when (result) {
                HlsStatsDeliveryResult.Delivered -> {
                    collector.acknowledgeEvents(events)
                    if (type == TYPE_STARTED) startedSent = true
                    return@withLock
                }
                HlsStatsDeliveryResult.Rejected -> {
                    logger.e { "[send] The backend rejected the $type report as invalid" }
                    collector.acknowledgeEvents(events)
                    if (type == TYPE_STARTED) startedSent = true
                    return@withLock
                }
                HlsStatsDeliveryResult.Forbidden -> {
                    logger.w { "[send] Stats token rejected, HLS stats reporting stopped" }
                    tokenRejected = true
                    return@withLock
                }
                HlsStatsDeliveryResult.Failed -> {
                    if (!retry || attempt >= retryDelaysMs.size) {
                        logger.w { "[send] Could not send the $type report" }
                        return@withLock
                    }
                    delay(retryDelaysMs[attempt++])
                }
            }
        }
    }

    private suspend fun readMetrics(): HlsPlaybackMetrics? = try {
        withContext(mainDispatcher) { player.readPlaybackMetrics() }
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        logger.w { "[readMetrics] Could not read player metrics: ${e.message}" }
        null
    }

    /** Now, but not after [endedAtMs]: an in-flight stats report can be built after [stop]. */
    private fun reportTimeMs(): Long {
        val now = clock.wallMs()
        val ended = endedAtMs ?: return now
        return min(now, ended)
    }

    private fun buildReport(
        type: String,
        stats: HLSPlaybackStats?,
        events: List<HLSPlayerEvent>,
        timestamp: Long? = null,
    ): ReportHLSStatsRequest {
        val errorCode = if (type == TYPE_ENDED) collector.errorCode else null
        return ReportHLSStatsRequest(
            statsToken = config.statsToken,
            callSessionId = config.callSessionId,
            userSessionId = userSessionId,
            unifiedSessionId = config.unifiedSessionId,
            type = type,
            timestamp = timestamp ?: reportTimeMs(),
            sdk = clientInfo.sdk.take(MAX_SDK_LENGTH),
            sdkVersion = clientInfo.sdkVersion.take(MAX_SDK_LENGTH),
            os = clientInfo.os.take(MAX_CLIENT_FIELD_LENGTH),
            osVersion = clientInfo.osVersion.take(MAX_CLIENT_FIELD_LENGTH),
            endReason = when {
                type != TYPE_ENDED -> null
                errorCode != null -> END_REASON_ERROR
                else -> END_REASON_LEFT
            },
            errorCode = errorCode,
            stats = stats,
            events = events.takeIf { it.isNotEmpty() },
        )
    }
}
