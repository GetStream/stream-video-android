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
import io.getstream.video.android.core.ClientState
import io.getstream.video.android.core.RealtimeConnection
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.call.RtcSession
import io.getstream.video.android.core.call.hls.HlsPlaybackError
import io.getstream.video.android.core.call.hls.HlsPlaybackObserver
import io.getstream.video.android.core.call.hls.HlsPlaybackState
import io.getstream.video.android.core.call.hls.HlsPlayer
import io.getstream.video.android.core.call.hls.HlsStatsReporter
import io.getstream.video.android.core.model.PlaybackType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test

class CallLifecycleManagerTest {

    private val testDispatcher = StandardTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    private lateinit var state: CallState
    private lateinit var sessionManager: CallSessionManager
    private lateinit var playbackTypeFlow: MutableStateFlow<PlaybackType>
    private lateinit var activeCallFlow: MutableStateFlow<Call?>
    private lateinit var media: CallMediaManager
    private lateinit var callRegistry: ClientCallRegistry
    private lateinit var thisCall: Call
    private val hlsPlaybackStateFlow = MutableStateFlow<HlsPlaybackState?>(null)
    private val hlsPlaybackErrorFlow = MutableStateFlow<HlsPlaybackError?>(null)

    @Before
    fun setup() {
        state = mockk(relaxed = true)
        sessionManager = CallSessionManager()
        playbackTypeFlow = MutableStateFlow(PlaybackType.Hls("https://hls.example.com/playlist.m3u8"))
        activeCallFlow = MutableStateFlow(null)
        media = mockk(relaxed = true)
        thisCall = mockCall("livestream:test-call")
        callRegistry = mockk(relaxed = true)
        every { callRegistry.isSameCall(any()) } answers { firstArg<Call>() === thisCall }
        every { state._connection } returns MutableStateFlow(RealtimeConnection.Connected)
        every { state._playbackType } returns playbackTypeFlow
        every { state._hlsPlaybackState } returns hlsPlaybackStateFlow
        every { state._hlsPlaybackError } returns hlsPlaybackErrorFlow
    }

    private fun manager(
        type: String = "livestream",
        id: String = "test-call",
    ): CallLifecycleManager {
        val clientState = mockk<ClientState>(relaxed = true)
        every { clientState.activeCall } returns activeCallFlow
        val clientImpl = mockk<StreamVideoClient>(relaxed = true)
        every { clientImpl.scope } returns testScope
        every { clientImpl.state } returns clientState
        return CallLifecycleManager(
            clientImpl = clientImpl,
            sessionManager = sessionManager,
            scopeProvider = mockk(relaxed = true),
            callRegistry = callRegistry,
            shutDownJobs = {},
            state = state,
            callAnalytics = mockk(relaxed = true),
            statsReporter = mockk(relaxed = true),
            media = media,
            iceMonitor = mockk(relaxed = true),
            sessionMonitor = { mockk(relaxed = true) },
            connectivityMonitor = { mockk(relaxed = true) },
            type = type,
            id = id,
        )
    }

    private fun mockCall(cid: String): Call = mockk(relaxed = true) {
        every { this@mockk.cid } returns cid
    }

    @Test
    fun `leave after HLS playback releases the player and resets the playback type`() =
        runTest(testDispatcher) {
            val playbackSession = mockk<RtcSession>(relaxed = true)
            val player = mockk<HlsPlayer>(relaxed = true)
            sessionManager.playbackSession = playbackSession
            sessionManager.hlsPlayer.value = player

            manager().leave("user")
            advanceUntilIdle()

            assertThat(sessionManager.playbackSession).isNull()
            assertThat(sessionManager.hlsPlayer.value).isNull()
            assertThat(playbackTypeFlow.value).isEqualTo(PlaybackType.WebRtc)
            verify { playbackSession.cleanup() }
            verify(exactly = 1) { player.release() }
            coVerify(exactly = 0) { playbackSession.sendLeaveEvent(any()) }
        }

    @Test
    fun `leave stops HLS stats reporting before releasing the player`() = runTest(testDispatcher) {
        val player = mockk<HlsPlayer>(relaxed = true)
        val reporter = mockk<HlsStatsReporter>(relaxed = true)
        sessionManager.playbackSession = mockk(relaxed = true)
        sessionManager.hlsPlayer.value = player
        sessionManager.hlsStatsReporter = reporter

        manager().leave("user")
        advanceUntilIdle()

        assertThat(sessionManager.hlsStatsReporter).isNull()
        verifyOrder {
            reporter.stop()
            player.release()
        }
    }

    @Test
    fun `leave stops listening to the player and resets the HLS playback state`() = runTest(
        testDispatcher,
    ) {
        val player = mockk<HlsPlayer>(relaxed = true)
        val reporter = mockk<HlsStatsReporter>(relaxed = true)
        val observer = HlsPlaybackObserver(hlsPlaybackStateFlow, hlsPlaybackErrorFlow, reporter)
        sessionManager.playbackSession = mockk(relaxed = true)
        sessionManager.hlsPlayer.value = player
        sessionManager.hlsStatsReporter = reporter
        sessionManager.hlsPlaybackObserver = observer
        observer.onPlaybackStateChanged(HlsPlaybackState.Ended)
        observer.onPlaybackError(
            HlsPlaybackError(
                HlsPlaybackError.Reason.Network,
                "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            ),
        )

        manager().leave("user")
        advanceUntilIdle()

        assertThat(sessionManager.hlsPlaybackObserver).isNull()
        assertThat(hlsPlaybackStateFlow.value).isNull()
        assertThat(hlsPlaybackErrorFlow.value).isNull()
        verifyOrder {
            reporter.stop()
            player.setPlaybackListener(null)
            player.release()
        }

        observer.onPlaybackStateChanged(HlsPlaybackState.Playing)
        assertThat(hlsPlaybackStateFlow.value).isNull()
    }

    @Test
    fun `leave clears the HLS pause so a later join plays`() = runTest(testDispatcher) {
        sessionManager.playbackSession = mockk(relaxed = true)
        sessionManager.hlsPlayer.value = mockk(relaxed = true)
        sessionManager.hlsPaused.value = true

        manager().leave("user")
        advanceUntilIdle()

        assertThat(sessionManager.hlsPaused.value).isFalse()
    }

    @Test
    fun `leave marks the call left until the next join resets the guard`() = runTest(
        testDispatcher,
    ) {
        val manager = manager()

        assertThat(manager.hasLeaveStarted()).isFalse()
        manager.leave("user")
        assertThat(manager.hasLeaveStarted()).isTrue()

        manager.resetLeaveGuard()
        assertThat(manager.hasLeaveStarted()).isFalse()
    }

    @Test
    fun `leave releases audio routing before sendCallStats and sendLeaveEvent complete`() =
        runTest(testDispatcher) {
            val statsGate = CompletableDeferred<Unit>()
            val session = mockk<RtcSession>(relaxed = true)
            coEvery { session.sendCallStats(any(), any()) } coAnswers { statsGate.await() }
            sessionManager.setActiveSession(session)
            activeCallFlow.value = thisCall

            manager().leave("user")
            // Let the launched coroutine reach sendCallStats() and suspend on statsGate.
            runCurrent()

            // Audio routing is already released while stats are still in flight, and WebRTC
            // tracks/sources have not been disposed yet so stats can still inspect senders.
            verifyOrder {
                media.disableLocalCapture()
                media.releaseAudioRouting()
                callRegistry.detach()
            }
            verify(exactly = 0) { media.cleanup(any()) }
            coVerify(exactly = 1) { session.sendCallStats(any(), any()) }
            coVerify(exactly = 0) { session.sendLeaveEvent(any()) }

            statsGate.complete(Unit)
            advanceUntilIdle()

            coVerifyOrder {
                session.sendCallStats(any(), any())
                session.sendLeaveEvent(any())
                media.cleanup(releaseAudioRouting = true)
            }
            verify(exactly = 1) { media.releaseAudioRouting() }
        }

    @Test
    fun `leave does not release audio routing when another call is active`() =
        runTest(testDispatcher) {
            activeCallFlow.value = mockCall("default:newer-call")

            manager().leave("user")
            advanceUntilIdle()

            verify(exactly = 0) { media.releaseAudioRouting() }
            verify(exactly = 1) { media.disableLocalCapture() }
            verify(exactly = 1) { media.cleanup(releaseAudioRouting = false) }
        }

    @Test
    fun `leave releases audio routing immediately when no active call is registered`() =
        runTest(testDispatcher) {
            activeCallFlow.value = null

            manager().leave("user")
            advanceUntilIdle()

            verifyOrder {
                media.disableLocalCapture()
                media.releaseAudioRouting()
                callRegistry.detach()
                media.cleanup(releaseAudioRouting = true)
            }
            verify(exactly = 1) { media.releaseAudioRouting() }
        }

    @Test
    fun `deferred cleanup does not release audio routing again when a newer call joins during stats`() =
        runTest(testDispatcher) {
            val statsGate = CompletableDeferred<Unit>()
            val session = mockk<RtcSession>(relaxed = true)
            coEvery { session.sendCallStats(any(), any()) } coAnswers { statsGate.await() }
            sessionManager.setActiveSession(session)
            activeCallFlow.value = thisCall
            every { callRegistry.detach() } answers { activeCallFlow.value = null }

            manager().leave("user")
            runCurrent()

            verify(exactly = 1) { media.releaseAudioRouting() }
            // A second call becomes active before the previous call's deferred cleanup finishes.
            activeCallFlow.value = mockCall("default:second-call")

            statsGate.complete(Unit)
            advanceUntilIdle()

            verify(exactly = 1) { media.releaseAudioRouting() }
            verify(exactly = 1) { media.cleanup(releaseAudioRouting = false) }
            verify(exactly = 0) { media.cleanup(releaseAudioRouting = true) }
        }

    @Test
    fun `deferred cleanup releases audio routing if a newer call left before cleanup ran`() =
        runTest(testDispatcher) {
            val statsGate = CompletableDeferred<Unit>()
            val session = mockk<RtcSession>(relaxed = true)
            coEvery { session.sendCallStats(any(), any()) } coAnswers { statsGate.await() }
            sessionManager.setActiveSession(session)
            activeCallFlow.value = mockCall("default:newer-call")

            manager().leave("user")
            runCurrent()

            // Newer call owned audio at leave start, so nothing was released yet.
            verify(exactly = 0) { media.releaseAudioRouting() }

            // Newer call finishes before this call's deferred cleanup runs.
            activeCallFlow.value = null
            statsGate.complete(Unit)
            advanceUntilIdle()

            verify(exactly = 1) { media.cleanup(releaseAudioRouting = true) }
        }

    @Test
    fun `direct cleanup respects active call ownership`() = runTest(testDispatcher) {
        activeCallFlow.value = mockCall("default:other-call")
        manager().cleanup()
        verify(exactly = 1) { media.cleanup(releaseAudioRouting = false) }

        activeCallFlow.value = thisCall
        manager().cleanup()
        verify(exactly = 1) { media.cleanup(releaseAudioRouting = true) }
    }

    @Test
    fun `leave does not release audio routing when a newer instance of the same cid is active`() =
        runTest(testDispatcher) {
            // Different Call instance with the exact same cid as thisCall.
            activeCallFlow.value = mockCall("livestream:test-call")

            manager().leave("user")
            advanceUntilIdle()

            verify(exactly = 0) { media.releaseAudioRouting() }
            verify(exactly = 1) { media.cleanup(releaseAudioRouting = false) }
            verify(exactly = 0) { media.cleanup(releaseAudioRouting = true) }
        }

    @Test
    fun `deferred cleanup does not release audio routing when a newer instance of the same cid joins during stats`() =
        runTest(testDispatcher) {
            val statsGate = CompletableDeferred<Unit>()
            val session = mockk<RtcSession>(relaxed = true)
            coEvery { session.sendCallStats(any(), any()) } coAnswers { statsGate.await() }
            sessionManager.setActiveSession(session)
            activeCallFlow.value = thisCall
            every { callRegistry.detach() } answers { activeCallFlow.value = null }

            manager().leave("user")
            runCurrent()

            verify(exactly = 1) { media.releaseAudioRouting() }
            // A fresh Call instance for the same cid joins before this instance's deferred cleanup runs.
            activeCallFlow.value = mockCall("livestream:test-call")

            statsGate.complete(Unit)
            advanceUntilIdle()

            verify(exactly = 1) { media.releaseAudioRouting() }
            verify(exactly = 1) { media.cleanup(releaseAudioRouting = false) }
            verify(exactly = 0) { media.cleanup(releaseAudioRouting = true) }
        }
}
