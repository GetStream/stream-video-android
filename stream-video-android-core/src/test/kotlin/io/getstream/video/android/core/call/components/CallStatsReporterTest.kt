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

import com.google.common.truth.Truth.assertThat
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.CallStats
import io.getstream.video.android.core.call.RtcSession
import io.getstream.video.android.core.call.stats.model.RtcStatsReport
import io.mockk.coEvery
import io.mockk.coJustRun
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.webrtc.RTCStats
import org.webrtc.RTCStatsReport

@OptIn(ExperimentalCoroutinesApi::class)
class CallStatsReporterTest {

    private val testDispatcher = StandardTestDispatcher()

    private fun createReporter(
        testScope: TestScope,
        sessionManager: CallSessionManager = CallSessionManager(),
    ): Pair<CallStatsReporter, CallState> {
        val call = mockk<Call>(relaxed = true)
        every { call.session } returns sessionManager.session
        every { call.camera.resolution } returns MutableStateFlow(null)
        every { call.camera.availableResolutions } returns MutableStateFlow(emptyList())
        val callStats = CallStats(call, testScope.backgroundScope)
        val state = mockk<CallState>(relaxed = true)
        every { state.stats } returns callStats
        val reporter = CallStatsReporter(
            type = "default",
            id = "call-1",
            scope = testScope.backgroundScope,
            sessionManager = sessionManager,
            state = state,
        )
        return reporter to state
    }

    private fun mockSession(): RtcSession = mockk<RtcSession>(relaxed = true).also { session ->
        every { session.subscriber } returns MutableStateFlow(null)
    }

    private fun inboundAudioReport(bytesReceived: Long, timestampUs: Long): RtcStatsReport {
        val stat = RTCStats(
            timestampUs,
            "inbound-rtp",
            "inbound-audio",
            mapOf("kind" to "audio", "bytesReceived" to bytesReceived),
        )
        val origin = RTCStatsReport(timestampUs, mapOf(stat.id to stat))
        return RtcStatsReport(origin, emptyMap())
    }

    private fun subscriberBytes(reporter: CallStatsReporter): Long? =
        reporter.statsReport.value
            ?.subscriber
            ?.origin
            ?.statsMap
            ?.get("inbound-audio")
            ?.members
            ?.get("bytesReceived") as? Long

    @Test
    fun `start refreshes stats immediately and polls on a single reporting interval`() =
        runTest(testDispatcher) {
            val sessionManager = CallSessionManager()
            val session = mockSession()
            var bytes = 1_000L
            coEvery { session.getPublisherStats() } returns null
            coEvery { session.getSubscriberStats() } answers {
                inboundAudioReport(bytesReceived = bytes, timestampUs = 1_000_000L)
            }
            coJustRun { session.sendCallStats(any(), any()) }
            sessionManager.setActiveSession(session)

            val (reporter, _) = createReporter(this, sessionManager)

            reporter.start(reportingIntervalMs = 10_000L)
            runCurrent()

            // Initial local refresh runs immediately without sending duplicate SFU stats.
            assertThat(subscriberBytes(reporter)).isEqualTo(1_000L)
            coVerify(exactly = 0) { session.sendCallStats(any(), any()) }

            // First periodic tick fires at 1x reportingIntervalMs (10 s), not 2x (20 s).
            bytes = 9_000L
            advanceTimeBy(10_000L)
            runCurrent()

            assertThat(subscriberBytes(reporter)).isEqualTo(9_000L)
            coVerify(exactly = 1) { session.sendCallStats(any(), any()) }

            // Second periodic tick fires at 20 s.
            bytes = 17_000L
            advanceTimeBy(10_000L)
            runCurrent()

            assertThat(subscriberBytes(reporter)).isEqualTo(17_000L)
            coVerify(exactly = 2) { session.sendCallStats(any(), any()) }
        }

    @Test
    fun `rejoin refreshes stats from the new session without a 20s freeze`() =
        runTest(testDispatcher) {
            val sessionManager = CallSessionManager()
            val oldSession = mockSession()
            coEvery { oldSession.getPublisherStats() } returns null
            coEvery { oldSession.getSubscriberStats() } returns
                inboundAudioReport(bytesReceived = 50_000L, timestampUs = 10_000_000L)
            coJustRun { oldSession.sendCallStats(any(), any()) }
            sessionManager.setActiveSession(oldSession)

            val (reporter, state) = createReporter(this, sessionManager)
            reporter.start(reportingIntervalMs = 10_000L)
            runCurrent()
            assertThat(subscriberBytes(reporter)).isEqualTo(50_000L)

            // Rejoin swaps in a new session and restarts monitoring.
            val newSession = mockSession()
            var newBytes = 2_000L
            var newTimestampUs = 20_000_000L
            coEvery { newSession.getPublisherStats() } returns null
            coEvery { newSession.getSubscriberStats() } answers {
                inboundAudioReport(bytesReceived = newBytes, timestampUs = newTimestampUs)
            }
            coJustRun { newSession.sendCallStats(any(), any()) }

            sessionManager.setActiveSession(newSession)
            reporter.start(reportingIntervalMs = 10_000L)
            runCurrent()

            // Stale pre-rejoin counters are evicted immediately instead of staying frozen for 20 s.
            assertThat(subscriberBytes(reporter)).isEqualTo(2_000L)
            assertThat(state.stats.subscriber.lastAudioBytes).isEqualTo(2_000L)
            coVerify(exactly = 0) { newSession.sendCallStats(any(), any()) }

            // After one 10 s interval, new-session counters advance and bitrate is derived from
            // the new session's baseline (80 000 bytes over 10 s = 64 kbps).
            newBytes = 82_000L
            newTimestampUs = 30_000_000L
            advanceTimeBy(10_000L)
            runCurrent()

            assertThat(subscriberBytes(reporter)).isEqualTo(82_000L)
            assertThat(state.stats.subscriber.audioBitrateKbps.value).isEqualTo(64F)
            coVerify(exactly = 1) { newSession.sendCallStats(any(), any()) }
            coVerify(exactly = 0) { oldSession.sendCallStats(any(), any()) }
        }

    @Test
    fun `rejoin resets audio bitrate baseline so new counters are not diffed against old session`() =
        runTest(testDispatcher) {
            val sessionManager = CallSessionManager()
            val oldSession = mockSession()
            coEvery { oldSession.getPublisherStats() } returns null
            coEvery { oldSession.getSubscriberStats() } returns
                inboundAudioReport(bytesReceived = 1_000L, timestampUs = 1_000_000L)
            sessionManager.setActiveSession(oldSession)

            val (reporter, state) = createReporter(this, sessionManager)
            reporter.start(reportingIntervalMs = 10_000L)
            runCurrent()

            // New session starts with a higher byte count than the old session ended on.
            val newSession = mockSession()
            coEvery { newSession.getPublisherStats() } returns null
            coEvery { newSession.getSubscriberStats() } returns
                inboundAudioReport(bytesReceived = 50_000L, timestampUs = 2_000_000L)
            sessionManager.setActiveSession(newSession)
            reporter.start(reportingIntervalMs = 10_000L)
            runCurrent()

            // First sample on the new session seeds the baseline instead of deriving a bogus rate
            // from (50_000 - 1_000) across two different peer connections.
            assertThat(state.stats.subscriber.audioBitrateKbps.value).isEqualTo(0F)
            assertThat(state.stats.subscriber.lastAudioBytes).isEqualTo(50_000L)
        }

    @Test
    fun `non-positive reporting interval falls back to default instead of spin-looping`() =
        runTest(testDispatcher) {
            val sessionManager = CallSessionManager()
            val session = mockSession()
            coEvery { session.getPublisherStats() } returns null
            coEvery { session.getSubscriberStats() } returns null
            coJustRun { session.sendCallStats(any(), any()) }
            sessionManager.setActiveSession(session)

            val (reporter, _) = createReporter(this, sessionManager)

            reporter.start(reportingIntervalMs = 0L)
            runCurrent()
            coVerify(exactly = 0) { session.sendCallStats(any(), any()) }

            advanceTimeBy(CallStatsReporter.DEFAULT_REPORTING_INTERVAL_MS)
            runCurrent()
            coVerify(exactly = 1) { session.sendCallStats(any(), any()) }
        }

    @Test
    fun `stop cancels periodic stats collection and reporting`() = runTest(testDispatcher) {
        val sessionManager = CallSessionManager()
        val session = mockSession()
        coEvery { session.getPublisherStats() } returns null
        coEvery { session.getSubscriberStats() } returns null
        coJustRun { session.sendCallStats(any(), any()) }
        sessionManager.setActiveSession(session)

        val (reporter, _) = createReporter(this, sessionManager)

        reporter.start(reportingIntervalMs = 10_000L)
        runCurrent()
        reporter.stop()

        advanceTimeBy(30_000L)
        runCurrent()

        coVerify(exactly = 0) { session.sendCallStats(any(), any()) }
    }

    @Test
    fun `stale session stats finishing after session swap do not overwrite new session report`() =
        runTest(testDispatcher) {
            val sessionManager = CallSessionManager()
            val oldGate = CompletableDeferred<RtcStatsReport?>()
            val oldSession = mockSession()
            coEvery { oldSession.getPublisherStats() } returns null
            coEvery { oldSession.getSubscriberStats() } coAnswers { oldGate.await() }
            sessionManager.setActiveSession(oldSession)

            val (reporter, _) = createReporter(this, sessionManager)

            // Start an out-of-band collectStats() against oldSession that suspends mid-flight.
            val staleCollect = launch { reporter.collectStats() }
            runCurrent()

            // Rejoin swaps in newSession and refreshes statsReport with newSession's data.
            val newSession = mockSession()
            coEvery { newSession.getPublisherStats() } returns null
            coEvery { newSession.getSubscriberStats() } returns
                inboundAudioReport(bytesReceived = 4_000L, timestampUs = 5_000_000L)
            sessionManager.setActiveSession(newSession)
            reporter.collectStats()
            assertThat(subscriberBytes(reporter)).isEqualTo(4_000L)

            // Old session's slow getSubscriberStats() finally returns — must not clobber newSession.
            oldGate.complete(inboundAudioReport(bytesReceived = 999_999L, timestampUs = 1_000_000L))
            staleCollect.join()

            assertThat(subscriberBytes(reporter)).isEqualTo(4_000L)
        }

    @Test
    fun `cancelling an in-flight stats fetch does not overwrite statsReport with null stats`() =
        runTest(testDispatcher) {
            val sessionManager = CallSessionManager()
            val stuckGate = CompletableDeferred<RtcStatsReport?>()
            var fetchCount = 0
            val session = mockSession()
            coEvery { session.getPublisherStats() } coAnswers {
                fetchCount++
                if (fetchCount == 1) {
                    null
                } else {
                    stuckGate.await()
                }
            }
            coEvery { session.getSubscriberStats() } returns
                inboundAudioReport(bytesReceived = 7_500L, timestampUs = 1_000_000L)
            sessionManager.setActiveSession(session)

            val (reporter, _) = createReporter(this, sessionManager)

            reporter.start(reportingIntervalMs = 10_000L)
            runCurrent()
            assertThat(subscriberBytes(reporter)).isEqualTo(7_500L)

            // Advance to the next tick, which suspends inside getPublisherStats().
            advanceTimeBy(10_000L)
            runCurrent()

            // Cancelling the reporter must propagate CancellationException instead of swallowing it
            // and overwriting statsReport with a null/partial report.
            reporter.stop()
            runCurrent()

            assertThat(subscriberBytes(reporter)).isEqualTo(7_500L)
        }
}
