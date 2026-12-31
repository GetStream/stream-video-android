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
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.CallStatsReport
import io.getstream.video.android.core.call.stats.model.RtcStatsReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Periodically collects WebRTC stats for a call, reports them to the SFU, and exposes
 * the latest report and latency history as observable flows.
 */
internal class CallStatsReporter(
    private val type: String,
    private val id: String,
    private val scope: CoroutineScope,
    private val sessionManager: CallSessionManager,
    private val state: CallState,
) {
    internal companion object {
        const val DEFAULT_REPORTING_INTERVAL_MS: Long = 10_000L
    }

    private val logger by taggedLogger("Call:StatsReporter:$type:$id")

    private val _statsReport: MutableStateFlow<CallStatsReport?> = MutableStateFlow(null)

    /** Contains stats events for observation. */
    val statsReport: StateFlow<CallStatsReport?> = _statsReport.asStateFlow()

    private val _statLatencyHistory: MutableStateFlow<List<Int>> =
        MutableStateFlow(listOf(0, 0, 0))

    /** Contains stats history. */
    val statLatencyHistory: StateFlow<List<Int>> = _statLatencyHistory.asStateFlow()

    private var callStatsReportingJob: Job? = null

    @OptIn(DelicateCoroutinesApi::class)
    fun start(reportingIntervalMs: Long = DEFAULT_REPORTING_INTERVAL_MS) {
        val intervalMs = reportingIntervalMs.takeIf { it > 0 } ?: DEFAULT_REPORTING_INTERVAL_MS
        val previousJob = callStatsReportingJob
        previousJob?.cancel()
        // ATOMIC: a start() cancelled before its first dispatch still enters this body
        // and joins [previousJob]. DEFAULT completes that cancelled job without joining,
        // and the next start() then clears the baseline while the pass is still writing.
        callStatsReportingJob = scope.launch(start = CoroutineStart.ATOMIC) {
            // updateFromRTCStats does not suspend, so cancel() does not stop a pass that
            // is already past the session check. Wait for that pass to finish before
            // clearing the bitrate baseline, or it writes the previous session's counters
            // on top of the reset and the next sample is wrong.
            awaitCancelledReportingJob(previousJob)
            // A cancelled restart must not clear the baseline after the join.
            // CancellationException extends Exception, so it has to surface here.
            ensureActive()
            state.stats.publisher.resetAudioBitrateBaseline()
            state.stats.subscriber.resetAudioBitrateBaseline()
            // Refresh local observers immediately so a rejoin or migration does not keep
            // exposing the previous session's frozen report while waiting for the first
            // interval tick. Connection-time stats are already reported on SFU connect, so
            // periodic SFU reporting starts after one interval.
            collectStats()

            while (isActive) {
                delay(intervalMs)
                // Still collected on every tick: it refreshes [statsReport],
                // [statLatencyHistory] and [state.stats] for local observers.
                collectStats()
                sessionManager.session.value?.sendCallStats()
            }
        }
    }

    /**
     * Waits until [previousJob] has left its in-flight stats pass.
     *
     * The wait stays on [NonCancellable] so a cancelled restart still joins. A plain
     * [Job.join] throws [CancellationException] immediately when this start is already
     * cancelled, which skips the wait. [start] calls [ensureActive] after this returns
     * so that cancellation surfaces before the baseline reset.
     */
    private suspend fun awaitCancelledReportingJob(previousJob: Job?) {
        if (previousJob == null) return
        withContext(NonCancellable) {
            previousJob.join()
        }
    }

    fun stop() {
        callStatsReportingJob?.cancel()
        callStatsReportingJob = null
    }

    suspend fun collectStats(): CallStatsReport {
        val currentSession = sessionManager.session.value
        val publisherStats = fetchStats { currentSession?.getPublisherStats() }
        val subscriberStats = fetchStats { currentSession?.getSubscriberStats() }
        if (sessionManager.session.value !== currentSession) {
            return CallStatsReport(
                publisher = publisherStats,
                subscriber = subscriberStats,
                local = state.stats._local.value,
                stateStats = state.stats,
            )
        }
        try {
            state.stats.updateFromRTCStats(publisherStats, isPublisher = true)
            state.stats.updateFromRTCStats(subscriberStats, isPublisher = false)
            state.stats.updateLocalStats()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            logger.w { "[collectStats] Failed to update stats: ${e.message}" }
        }
        val local = state.stats._local.value

        val report = CallStatsReport(
            publisher = publisherStats,
            subscriber = subscriberStats,
            local = local,
            stateStats = state.stats,
        )

        _statsReport.value = report
        _statLatencyHistory.value += report.stateStats.publisher.latency.value
        if (_statLatencyHistory.value.size > 20) {
            _statLatencyHistory.value = _statLatencyHistory.value.takeLast(20)
        }

        return report
    }

    private suspend fun fetchStats(block: suspend () -> RtcStatsReport?): RtcStatsReport? =
        try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            logger.w { "[collectStats] Failed to fetch stats: ${e.message}" }
            null
        }
}
