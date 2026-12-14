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
import io.getstream.video.android.core.call.connection.Subscriber
import io.getstream.video.android.core.call.stats.model.RtcStatsReport
import io.getstream.webrtc.RTCStats
import io.getstream.webrtc.RTCStatsReport
import io.mockk.coEvery
import io.mockk.coJustRun
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume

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

            // The pre-fix path caught CancellationException and still published a new
            // report. Subscriber bytes stayed 7_500 either way, so lock the report
            // instance and the history instead of the byte count.
            val reportBeforeStop = reporter.statsReport.value
            val historyBeforeStop = reporter.statLatencyHistory.value.toList()

            reporter.stop()
            runCurrent()

            assertThat(reporter.statsReport.value).isSameInstanceAs(reportBeforeStop)
            assertThat(reporter.statLatencyHistory.value).isEqualTo(historyBeforeStop)
            assertThat(subscriberBytes(reporter)).isEqualTo(7_500L)
        }

    @Test
    fun `restart joins an in-flight stats pass before resetting the bitrate baseline`() =
        runBlocking {
            val harness = InFlightStatsHarness()
            try {
                val (reporter, state) = harness.startBlockedOnPreviousSample()
                assertThat(state.stats.subscriber.lastAudioBytes).isEqualTo(1_000L)

                // Run the new loop on this thread until its first suspend. That suspend is
                // the previous-job join, so the baseline is still the in-flight sample when
                // start() returns. Without the join, this call resets and collects 2_000
                // before returning. A single stats thread cannot show that, because the
                // new loop cannot run until the old pass releases it.
                harness.dispatcher.runInline = true
                harness.installNewSession()
                reporter.start(reportingIntervalMs = 20L)
                harness.dispatcher.runInline = false

                assertThat(harness.releaseInFlightUpdate.count).isEqualTo(1L)
                assertThat(state.stats.subscriber.lastAudioBytes).isEqualTo(1_000L)
                assertThat(harness.newSessionFetches.get()).isEqualTo(0)
                assertThat(subscriberBytes(reporter)).isEqualTo(1_000L)

                harness.releaseInFlightUpdate.countDown()
                harness.awaitSubscriberBytes(reporter, 2_000L)

                assertThat(subscriberBytes(reporter)).isEqualTo(2_000L)
                assertThat(state.stats.subscriber.lastAudioBytes).isEqualTo(2_000L)
                assertThat(state.stats.subscriber.audioBitrateKbps.value).isEqualTo(0F)
            } finally {
                harness.close()
            }
        }

    @Test
    fun `cancelled restart still joins the in-flight stats pass before the next start resets`() =
        runBlocking {
            val harness = InFlightStatsHarness()
            try {
                val (reporter, state) = harness.startBlockedOnPreviousSample()
                assertThat(state.stats.subscriber.lastAudioBytes).isEqualTo(1_000L)

                // Queue the restarted loops instead of running them. The second start()
                // cancels the first before its body is dispatched. Both bodies then run
                // while the previous pass is still inside updateFromRTCStats.
                harness.dispatcher.hold = true
                harness.installNewSession()
                reporter.start(reportingIntervalMs = 20L)
                reporter.start(reportingIntervalMs = 20L)
                val started = harness.dispatcher.startHeldTasks()

                assertThat(started).isAtLeast(2)
                assertThat(harness.releaseInFlightUpdate.count).isEqualTo(1L)
                // The cancelled restart joined the in-flight pass, and the following
                // start is waiting on that join. Resetting here would let the pass
                // seed the new baseline with the previous session's counters.
                assertThat(state.stats.subscriber.lastAudioBytes).isEqualTo(1_000L)
                assertThat(harness.newSessionFetches.get()).isEqualTo(0)
                assertThat(subscriberBytes(reporter)).isEqualTo(1_000L)

                harness.dispatcher.hold = false
                harness.releaseInFlightUpdate.countDown()
                harness.awaitSubscriberBytes(reporter, 2_000L)

                assertThat(subscriberBytes(reporter)).isEqualTo(2_000L)
                assertThat(state.stats.subscriber.lastAudioBytes).isEqualTo(2_000L)
                assertThat(state.stats.subscriber.audioBitrateKbps.value).isEqualTo(0F)
            } finally {
                harness.close()
            }
        }

    /**
     * Holds one stats pass inside [io.getstream.video.android.core.CallStats.updateFromRTCStats]
     * on a two-thread pool so a restarted loop can run at the same time.
     */
    private inner class InFlightStatsHarness : AutoCloseable {
        val dispatcher = GatedReportingDispatcher()
        val releaseInFlightUpdate = CountDownLatch(1)
        val newSessionFetches = AtomicInteger(0)

        private val enteredInFlightUpdate = CountDownLatch(1)
        private val scope = CoroutineScope(SupervisorJob() + dispatcher)
        private val sessionManager = CallSessionManager()

        fun startBlockedOnPreviousSample(): Pair<CallStatsReporter, CallState> {
            var statsPasses = 0
            val oldSubscriber = mockk<Subscriber>(relaxed = true)
            every { oldSubscriber.trackIdToParticipant() } answers {
                statsPasses += 1
                if (statsPasses == 2) {
                    enteredInFlightUpdate.countDown()
                    check(releaseInFlightUpdate.await(5, TimeUnit.SECONDS)) {
                        "in-flight stats pass was not released"
                    }
                }
                emptyMap()
            }
            val oldSession = mockk<RtcSession>(relaxed = true)
            every { oldSession.subscriber } returns MutableStateFlow<Subscriber?>(oldSubscriber)
            coEvery { oldSession.getPublisherStats() } returns null
            coEvery { oldSession.getSubscriberStats() } returns inboundAudioReport(
                bytesReceived = 1_000L,
                timestampUs = 1_000_000L,
            )
            sessionManager.setActiveSession(oldSession)

            val call = mockk<Call>(relaxed = true)
            every { call.session } returns sessionManager.session
            every { call.camera.resolution } returns MutableStateFlow(null)
            every { call.camera.availableResolutions } returns MutableStateFlow(emptyList())
            val state = mockk<CallState>(relaxed = true)
            every { state.stats } returns CallStats(call, scope)
            val reporter = CallStatsReporter(
                type = "default",
                id = "call-1",
                scope = scope,
                sessionManager = sessionManager,
                state = state,
            )
            reporter.start(reportingIntervalMs = 20L)
            check(enteredInFlightUpdate.await(5, TimeUnit.SECONDS)) {
                "in-flight stats pass did not reach the bitrate update"
            }
            return reporter to state
        }

        fun installNewSession() {
            val newSession = mockk<RtcSession>(relaxed = true)
            every { newSession.subscriber } returns MutableStateFlow(null)
            coEvery { newSession.getPublisherStats() } returns null
            coEvery { newSession.getSubscriberStats() } answers {
                newSessionFetches.incrementAndGet()
                inboundAudioReport(bytesReceived = 2_000L, timestampUs = 5_000_000L)
            }
            sessionManager.setActiveSession(newSession)
        }

        fun awaitSubscriberBytes(reporter: CallStatsReporter, bytes: Long) {
            val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadlineNs && subscriberBytes(reporter) != bytes) {
                Thread.sleep(10)
            }
        }

        override fun close() {
            releaseInFlightUpdate.countDown()
            dispatcher.hold = false
            dispatcher.runInline = false
            scope.cancel()
            dispatcher.close()
        }
    }
}

/**
 * Two-thread dispatcher that can run a stats restart on the caller, or hold it until
 * the test has cancelled that restart.
 */
@OptIn(InternalCoroutinesApi::class)
private class GatedReportingDispatcher :
    CoroutineDispatcher(),
    Delay,
    AutoCloseable {
    @Volatile var runInline: Boolean = false

    @Volatile var hold: Boolean = false

    private val executor = Executors.newScheduledThreadPool(2) { runnable ->
        Thread(runnable, "stats-reporter-test").apply { isDaemon = true }
    }
    private val lock = Any()
    private val pending = ArrayDeque<Runnable>()

    override fun isDispatchNeeded(context: CoroutineContext): Boolean = !runInline

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (runInline) {
            block.run()
            return
        }
        synchronized(lock) {
            if (hold) {
                pending.addLast(block)
                return
            }
        }
        executor.execute(block)
    }

    override fun scheduleResumeAfterDelay(
        timeMillis: Long,
        continuation: CancellableContinuation<Unit>,
    ) {
        val future = executor.schedule({
            continuation.resume(Unit)
        }, timeMillis, TimeUnit.MILLISECONDS)
        continuation.invokeOnCancellation { future.cancel(false) }
    }

    fun startHeldTasks(): Int {
        val done = CountDownLatch(1)
        val started = AtomicInteger(0)
        executor.execute {
            try {
                while (true) {
                    val block = synchronized(lock) {
                        if (pending.isEmpty()) null else pending.removeFirst()
                    } ?: break
                    started.incrementAndGet()
                    block.run()
                }
            } finally {
                done.countDown()
            }
        }
        check(done.await(5, TimeUnit.SECONDS)) {
            "held stats coroutines did not reach a suspend point"
        }
        return started.get()
    }

    override fun close() {
        executor.shutdownNow()
        executor.awaitTermination(5, TimeUnit.SECONDS)
    }
}
