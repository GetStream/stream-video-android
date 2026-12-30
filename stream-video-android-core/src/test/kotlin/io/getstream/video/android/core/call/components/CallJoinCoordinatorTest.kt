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
import io.getstream.android.video.api.generated.models.CallSessionResponse
import io.getstream.android.video.api.generated.models.CallSettingsResponse
import io.getstream.android.video.api.generated.models.JoinCallResponse
import io.getstream.android.video.api.generated.models.OwnCapability
import io.getstream.android.video.api.generated.models.PlaybackResponse
import io.getstream.android.video.api.generated.models.RingCallRequest
import io.getstream.android.video.api.generated.models.RingCallResponse
import io.getstream.result.Error
import io.getstream.result.Result.Failure
import io.getstream.result.Result.Success
import io.getstream.video.android.core.BackendCause
import io.getstream.video.android.core.CallJoinInterceptor
import io.getstream.video.android.core.CallLeaveReason
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.MISSING_LOCATION
import io.getstream.video.android.core.RealtimeConnection
import io.getstream.video.android.core.RingingState
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.analytics.call.CallAnalytics
import io.getstream.video.android.core.analytics.call.observer.JoinAnalytics
import io.getstream.video.android.core.analytics.call.observer.model.JoinAnalyticsModel
import io.getstream.video.android.core.analytics.call.observer.model.JoinReason
import io.getstream.video.android.core.base.DispatcherRule
import io.getstream.video.android.core.call.RtcSession
import io.getstream.video.android.core.call.SfuConnectFailureCause
import io.getstream.video.android.core.call.SfuConnectionResult
import io.getstream.video.android.core.call.hls.HlsPlaybackError
import io.getstream.video.android.core.call.hls.HlsPlaybackListener
import io.getstream.video.android.core.call.hls.HlsPlaybackObserver
import io.getstream.video.android.core.call.hls.HlsPlaybackState
import io.getstream.video.android.core.call.hls.HlsPlayer
import io.getstream.video.android.core.call.hls.HlsStatsReporter
import io.getstream.video.android.core.call.scope.ScopeProvider
import io.getstream.video.android.core.model.PlaybackType
import io.getstream.video.android.core.model.PreferredVideoPublishOptions
import io.getstream.video.android.core.model.VideoCodec
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.Headers
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import stream.video.sfu.models.PublishOption
import java.io.InterruptedIOException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertFailsWith
import kotlin.time.Instant
import okhttp3.Response as OkHttpResponse

/**
 * Tests the join orchestration in [CallJoinCoordinator]: the [join] retry loop, join-and-ring,
 * the coordinator's own join request, and permanent-vs-transient error handling. The coordinator
 * is constructed directly with mocked collaborators so the sibling fan-out (media / lifecycle /
 * apiClient / reconnector / sessionMonitor) and the client-state registrations (via
 * [ClientCallRegistry]) can be stubbed and verified precisely.
 */
class CallJoinCoordinatorTest {

    private companion object {
        const val HLS_URL = "https://hls.example.com/playlist.m3u8"
        const val RESTARTED_HLS_URL = "https://hls.example.com/restarted/playlist.m3u8"
        const val HLS_ERROR = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED"
        val HLS_PLAYBACK_ERROR = HlsPlaybackError(HlsPlaybackError.Reason.Network, HLS_ERROR)
    }

    @get:Rule
    val dispatcherRule = DispatcherRule()

    private val testDispatcher = StandardTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    private lateinit var clientImpl: StreamVideoClient
    private lateinit var state: CallState
    private lateinit var callAnalytics: CallAnalytics
    private lateinit var sessionManager: CallSessionManager
    private lateinit var media: CallMediaManager
    private lateinit var lifecycle: CallLifecycleManager
    private lateinit var apiClient: CallApiClient
    private lateinit var reconnector: CallReconnector
    private lateinit var sessionMonitor: SessionMonitor
    private lateinit var callRegistry: ClientCallRegistry

    private lateinit var sessionFlow: MutableStateFlow<RtcSession?>
    private lateinit var connectionFlow: MutableStateFlow<RealtimeConnection>
    private lateinit var mockSession: RtcSession
    private lateinit var mockJoinResponse: JoinCallResponse
    private lateinit var playbackTypeFlow: MutableStateFlow<PlaybackType>
    private lateinit var playbackSession: RtcSession
    private var heldPlaybackSession: RtcSession? = null
    private lateinit var hlsPlayer: HlsPlayer
    private lateinit var hlsPlayerFlow: MutableStateFlow<HlsPlayer?>
    private lateinit var callSessionFlow: MutableStateFlow<CallSessionResponse?>
    private lateinit var backstageFlow: MutableStateFlow<Boolean>
    private lateinit var capabilitiesFlow: MutableStateFlow<List<OwnCapability>>
    private var heldPlaybackEndedJob: Job? = null
    private var heldLiveEndedJob: Job? = null
    private lateinit var hlsPlaybackStateFlow: MutableStateFlow<HlsPlaybackState?>
    private lateinit var hlsPlaybackErrorFlow: MutableStateFlow<HlsPlaybackError?>
    private var heldPlaybackObserver: HlsPlaybackObserver? = null
    private var playerListener: HlsPlaybackListener? = null
    private lateinit var ringingStateFlow: MutableStateFlow<RingingState>

    @Before
    fun setup() {
        clientImpl = mockk(relaxed = true)
        state = mockk(relaxed = true)
        callAnalytics = mockk(relaxed = true)
        sessionManager = mockk(relaxed = true)
        media = mockk(relaxed = true)
        lifecycle = mockk(relaxed = true)
        apiClient = mockk(relaxed = true)
        reconnector = mockk(relaxed = true)
        sessionMonitor = mockk(relaxed = true)
        callRegistry = mockk(relaxed = true)
        mockSession = mockk(relaxed = true)
        mockJoinResponse = mockk(relaxed = true)

        sessionFlow = MutableStateFlow(null)
        connectionFlow = MutableStateFlow(RealtimeConnection.InProgress)

        every { sessionManager.session } returns sessionFlow
        every { sessionManager.setActiveSession(any()) } answers { sessionFlow.value = firstArg() }
        every { state._connection } returns connectionFlow
        every { state.connection } returns connectionFlow
        every { state.settings } returns MutableStateFlow<CallSettingsResponse?>(null)
        every { state.e2eeEnabled } returns MutableStateFlow(false)
        val joinAndRingProgress = AtomicBoolean(false)
        every { state.isJoinAndRingInProgress } returns joinAndRingProgress
        every { state.toggleJoinAndRingProgress(any()) } answers {
            joinAndRingProgress.set(firstArg())
        }
        coEvery { clientImpl.getCachedLocation() } returns Success("test-location")

        playbackTypeFlow = MutableStateFlow(PlaybackType.WebRtc)
        playbackSession = mockk(relaxed = true)
        heldPlaybackSession = null
        every { state._playbackType } returns playbackTypeFlow
        every { mockJoinResponse.playback } returns null
        every { sessionManager.playbackSession } answers { heldPlaybackSession }
        every { sessionManager.playbackSession = any() } answers {
            heldPlaybackSession = firstArg()
        }
        hlsPlayer = mockk(relaxed = true)
        playerListener = null
        every { hlsPlayer.setPlaybackListener(any()) } answers { playerListener = firstArg() }
        hlsPlayerFlow = MutableStateFlow(null)
        hlsPlaybackStateFlow = MutableStateFlow(null)
        hlsPlaybackErrorFlow = MutableStateFlow(null)
        every { state._hlsPlaybackState } returns hlsPlaybackStateFlow
        every { state._hlsPlaybackError } returns hlsPlaybackErrorFlow
        heldPlaybackObserver = null
        every { sessionManager.hlsPlaybackObserver } answers { heldPlaybackObserver }
        every { sessionManager.hlsPlaybackObserver = any() } answers {
            heldPlaybackObserver = firstArg()
        }
        every { sessionManager.hlsPlayer } returns hlsPlayerFlow
        every { sessionManager.hlsPaused } returns MutableStateFlow(false)
        callSessionFlow = MutableStateFlow(null)
        every { state.session } returns callSessionFlow
        backstageFlow = MutableStateFlow(false)
        capabilitiesFlow = MutableStateFlow(emptyList())
        every { state.backstage } returns backstageFlow
        every { state.ownCapabilities } returns capabilitiesFlow
        heldPlaybackEndedJob = null
        every { sessionManager.playbackEndedJob } answers { heldPlaybackEndedJob }
        every { sessionManager.playbackEndedJob = any() } answers {
            heldPlaybackEndedJob = firstArg()
        }
        heldLiveEndedJob = null
        every { sessionManager.liveEndedJob } answers { heldLiveEndedJob }
        every { sessionManager.liveEndedJob = any() } answers {
            heldLiveEndedJob = firstArg()
        }
        every { lifecycle.hasLeaveStarted() } returns false
        every { lifecycle.withLeaveLock(any<() -> Any?>()) } answers {
            firstArg<() -> Any?>().invoke()
        }
        ringingStateFlow = MutableStateFlow(RingingState.Idle)
        every { state.ringingState } returns ringingStateFlow
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private fun coordinator(
        createHlsPlayer: ((String) -> HlsPlayer)? = { hlsPlayer },
        createHlsStatsReporter: (
            HlsPlayer,
            JoinCallResponse,
        ) -> HlsStatsReporter? = { _, _ -> null },
        preferredPublishOptions: () -> List<PublishOption> = { emptyList() },
        scope: CoroutineScope = testScope,
    ) = CallJoinCoordinator(
        clientImpl = clientImpl,
        state = state,
        callAnalytics = callAnalytics,
        type = "default",
        id = "test-call",
        scope = scope,
        sessionManager = sessionManager,
        sessionFactory = RtcSessionFactory { _, _, _, _, _, _, _ -> mockSession },
        media = media,
        lifecycle = lifecycle,
        apiClient = apiClient,
        reconnector = reconnector,
        sessionMonitor = sessionMonitor,
        callRegistry = callRegistry,
        hasRequiredPermissions = { true },
        createPlaybackSession = { playbackSession },
        hlsPlayerFactory = { createHlsPlayer },
        createHlsStatsReporter = createHlsStatsReporter,
        clockMs = { testDispatcher.scheduler.currentTime },
        preferredPublishOptions = preferredPublishOptions,
    )

    /** Replaces the mocked session manager and lifecycle with real ones sharing the test scope. */
    private fun useRealLifecycle(): CallSessionManager {
        val sessions = CallSessionManager()
        sessionManager = sessions
        lifecycle = CallLifecycleManager(
            clientImpl = clientImpl,
            sessionManager = sessions,
            scopeProvider = mockk<ScopeProvider>(relaxed = true),
            callRegistry = callRegistry,
            shutDownJobs = {},
            state = state,
            callAnalytics = callAnalytics,
            statsReporter = mockk<CallStatsReporter>(relaxed = true),
            media = media,
            iceMonitor = mockk<CallIceConnectionMonitor>(relaxed = true),
            sessionMonitor = { sessionMonitor },
            connectivityMonitor = { mockk<CallConnectivityMonitor>(relaxed = true) },
            type = "default",
            id = "test-call",
        )
        every { clientImpl.scope } returns testScope
        return sessions
    }

    private fun stubJoinCall(result: io.getstream.result.Result<JoinCallResponse>) {
        coEvery {
            apiClient.joinRequest(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        } returns result
    }

    private fun stubHlsPlayback() {
        every { mockJoinResponse.playback } returns PlaybackResponse(
            playlistUrl = HLS_URL,
            reason = PlaybackResponse.Reason.Percentage,
            type = PlaybackResponse.Type.Hls,
        )
        stubJoinCall(Success(mockJoinResponse))
    }

    @Test
    fun `join passes the preferred camera codec to connectInternal`() = runTest(testDispatcher) {
        stubJoinCall(Success(mockJoinResponse))
        val option = PreferredVideoPublishOptions(codec = VideoCodec.H264).toCameraPublishOption()!!
        coEvery { mockSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success

        coordinator(preferredPublishOptions = { listOf(option) }).join()
        advanceUntilIdle()

        coVerify {
            mockSession.connectInternal(
                null,
                match { options ->
                    val preferred = options?.singleOrNull()
                    preferred?.codec?.name == "H264" &&
                        preferred.codec?.fmtp?.contains("42e01f") == true
                },
            )
        }
    }

    @Test
    fun `join without a preferred codec sends no publish options`() = runTest(testDispatcher) {
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success

        coordinator().join()
        advanceUntilIdle()

        coVerify(exactly = 1) { mockSession.connectInternal(null, null) }
    }

    @Test
    fun `join succeeds and returns the connected session`() = runTest(testDispatcher) {
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success

        val result = coordinator().join()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Success::class.java)
        assertThat((result as Success).value).isSameInstanceAs(mockSession)
        verify { sessionMonitor.monitorSession(mockJoinResponse) }
    }

    @Test
    fun `join restores the full rejoin budget`() = runTest(testDispatcher) {
        val rejoinRateLimiter = RejoinRateLimiter()
        repeat(RejoinRateLimiter.MAX_ATTEMPTS) { rejoinRateLimiter.tryRegister() }
        every { sessionManager.rejoinRateLimiter } returns rejoinRateLimiter
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success

        coordinator().join()
        advanceUntilIdle()

        assertThat(rejoinRateLimiter.tryRegister()).isTrue()
    }

    @Test
    fun `first join passes e2ee from call state`() = runTest(testDispatcher) {
        every { state.e2eeEnabled } returns MutableStateFlow(true)
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success

        coordinator().join()
        advanceUntilIdle()

        coVerify {
            apiClient.joinRequest(
                create = any(),
                location = any(),
                migratingFrom = any(),
                migratingFromList = any(),
                ring = any(),
                notify = any(),
                hintHighScaleLivestreamPublisher = any(),
                joinAnalyticsModel = any(),
                e2ee = true,
                playbackCapabilities = any(),
            )
        }
    }

    @Test
    fun `first join declares HLS playback when the caller opts in and a player exists`() =
        runTest(testDispatcher) {
            stubJoinCall(Success(mockJoinResponse))
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success

            coordinator().join(enableHlsPlayback = true)
            advanceUntilIdle()

            verifyPlaybackCapabilities(listOf("hls"))
        }

    @Test
    fun `first join does not declare HLS playback without an opt in`() = runTest(testDispatcher) {
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success

        coordinator().join()
        advanceUntilIdle()

        verifyPlaybackCapabilities(null)
    }

    @Test
    fun `first join does not declare HLS playback without a player factory`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success

        coordinator(createHlsPlayer = null).join(enableHlsPlayback = true)
        advanceUntilIdle()

        verifyPlaybackCapabilities(null)
    }

    private fun verifyPlaybackCapabilities(expected: List<String>?) {
        coVerify {
            apiClient.joinRequest(
                create = any(),
                location = any(),
                migratingFrom = any(),
                migratingFromList = any(),
                ring = any(),
                notify = any(),
                hintHighScaleLivestreamPublisher = any(),
                joinAnalyticsModel = any(),
                e2ee = any(),
                playbackCapabilities = expected,
            )
        }
    }

    @Test
    fun `join fails permanently on a terminal SFU failure without retrying`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Failure(
            Exception("permanent auth error"),
            cause = SfuConnectFailureCause.TerminalSocketFailure,
        )

        val result = coordinator().join()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Failure::class.java)
        assertThat(connectionFlow.value).isInstanceOf(RealtimeConnection.Failed::class.java)
    }

    @Test
    fun `a join that fails after leave started returns without marking the call failed`() =
        runTest(testDispatcher) {
            val joinAnalytics = mockk<JoinAnalytics>(relaxed = true)
            every { callAnalytics.joinAnalytics } returns joinAnalytics
            var leaveStarted = false
            every { lifecycle.hasLeaveStarted() } answers { leaveStarted }
            coEvery {
                apiClient.joinRequest(
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                )
            } coAnswers {
                // Leave lands while the coordinator request is in flight.
                leaveStarted = true
                connectionFlow.value = RealtimeConnection.Disconnected
                Failure(Error.GenericError("join rejected"))
            }

            val result = coordinator().join()
            advanceUntilIdle()

            assertThat(result).isInstanceOf(Failure::class.java)
            assertThat(connectionFlow.value).isEqualTo(RealtimeConnection.Disconnected)
            coVerify(exactly = 1) {
                apiClient.joinRequest(
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                )
            }
            verify(exactly = 0) { sessionManager.setActiveSession(null) }
            verify(exactly = 0) { joinAnalytics.onJoinRequestPermanentError(any(), any(), any()) }
        }

    @Test
    fun `join retries transient errors and gives up after three attempts`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(dnsFailure())

        val result = coordinator().join()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Failure::class.java)
        // The join request is issued once per retry (3 attempts total).
        coVerify(exactly = 3) {
            apiClient.joinRequest(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
            )
        }
    }

    @Test
    fun `join returns the existing session when the call is already joined`() = runTest(
        testDispatcher,
    ) {
        val existing = mockk<RtcSession>(relaxed = true)
        sessionFlow.value = existing
        connectionFlow.value = RealtimeConnection.Connected

        val result = coordinator().join()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Success::class.java)
        assertThat((result as Success).value).isSameInstanceAs(existing)
        assertThat(sessionFlow.value).isSameInstanceAs(existing)
        assertThat(connectionFlow.value).isEqualTo(RealtimeConnection.Connected)
        verify(exactly = 0) { sessionManager.setActiveSession(null) }
        verify(exactly = 1) { callAnalytics.joinAnalytics.onJoinFunctionStart() }
        coVerify(exactly = 0) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        // The single outer gate must also stop a second RtcSession from being installed.
        verify(exactly = 0) { sessionManager.setActiveSession(mockSession) }
        verify { existing.sfuTracer.trace("join-already-joined", any()) }
    }

    @Test
    fun `join that keeps the leave guard fails after leave even if the session is still live`() =
        runTest(testDispatcher) {
            val existing = mockk<RtcSession>(relaxed = true)
            sessionFlow.value = existing
            connectionFlow.value = RealtimeConnection.Connected
            every { lifecycle.hasLeaveStarted() } returns true

            val result = coordinator().join(resetLeaveGuard = false)
            advanceUntilIdle()

            assertThat(result).isInstanceOf(Failure::class.java)
            assertThat(sessionFlow.value).isSameInstanceAs(existing)
            coVerify(exactly = 0) {
                apiClient.joinRequest(
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                )
            }
        }

    @Test
    fun `join reports JoinInitiated even when the call scope is already cancelled`() = runTest(
        testDispatcher,
    ) {
        testScope.cancel()

        assertFailsWith<CancellationException> { coordinator().join() }

        val joinAnalytics = callAnalytics.joinAnalytics
        verify(exactly = 1) { joinAnalytics.onJoinFunctionStart() }
        coVerify(exactly = 0) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `join can skip JoinInitiated for an internal call-scoped waiter`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success

        val result = coordinator().join(reportJoinStart = false)
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Success::class.java)
        verify(exactly = 0) { callAnalytics.joinAnalytics.onJoinFunctionStart() }
    }

    @Test
    fun `joinInternal returns the existing session when the call is already joined`() = runTest(
        testDispatcher,
    ) {
        val existing = mockk<RtcSession>(relaxed = true)
        sessionFlow.value = existing

        val result = coordinator().joinInternal(
            joinAnalyticsModel = JoinAnalyticsModel(0, JoinReason.FirstAttempt),
        )
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Success::class.java)
        assertThat((result as Success).value).isSameInstanceAs(existing)
        coVerify(exactly = 0) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        verify { existing.sfuTracer.trace("join-already-joined", any()) }
        // The guard must not tear down the live session's SFU observers: nothing on this path
        // re-registers them, so cancelling here would silently stop event monitoring.
        verify(exactly = 0) { sessionMonitor.cancelSfuObservers() }
    }

    @Test
    fun `a failed location lookup joins with the fallback location`() = runTest(testDispatcher) {
        coEvery { clientImpl.getCachedLocation() } returns
            Failure(Error.GenericError("no location"))
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success

        val result = coordinator().join()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Success::class.java)
        verifyJoinLocation(MISSING_LOCATION, times = 1)
    }

    @Test
    fun `a retry after a failed location lookup looks the location up again`() = runTest(
        testDispatcher,
    ) {
        coEvery { clientImpl.getCachedLocation() } returnsMany listOf(
            Failure(Error.GenericError("no location")),
            Success("AMS"),
        )
        coEvery {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returnsMany listOf(timeoutFailure(), Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        stubJoinAnalytics()

        val result = coordinator().join()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Success::class.java)
        coVerify(exactly = 2) { clientImpl.getCachedLocation() }
        verifyJoinLocation(MISSING_LOCATION, times = 1)
        verifyJoinLocation("AMS", times = 1)
    }

    private fun verifyJoinLocation(expected: String, times: Int) {
        coVerify(exactly = times) {
            apiClient.joinRequest(
                create = any(),
                location = expected,
                migratingFrom = any(),
                migratingFromList = any(),
                ring = any(),
                notify = any(),
                hintHighScaleLivestreamPublisher = any(),
                joinAnalyticsModel = any(),
                e2ee = any(),
                playbackCapabilities = any(),
            )
        }
    }

    @Test
    fun `isPermanentError treats transport failures as transient`() = runTest(
        testDispatcher,
    ) {
        val coordinator = coordinator()

        assertThat(coordinator.isPermanentError(dnsFailure().value)).isFalse()
        assertThat(coordinator.isPermanentError(timeoutFailure().value)).isFalse()
        assertThat(coordinator.isPermanentError(httpFailure(503).value)).isFalse()
        assertThat(coordinator.isPermanentError(httpFailure(403).value)).isTrue()
        assertThat(
            coordinator.isPermanentError(
                Error.ThrowableError("bad state", IllegalStateException()),
            ),
        ).isTrue()
        assertThat(coordinator.isPermanentError(Error.GenericError("server error"))).isTrue()
    }

    @Test
    fun `a timed out join is retried on a fresh connection and succeeds`() = runTest(
        testDispatcher,
    ) {
        coEvery {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returnsMany listOf(timeoutFailure(), Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        val joinAnalytics = stubJoinAnalytics()

        val result = coordinator().join()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Success::class.java)
        coVerify(exactly = 2) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 1) { clientImpl.evictIdleCoordinatorConnections() }
        verify(exactly = 0) { joinAnalytics.onJoinRequestPermanentError(any(), any(), any()) }
    }

    @Test
    fun `a 5xx join is retried without dropping pooled connections`() = runTest(testDispatcher) {
        coEvery {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returnsMany listOf(httpFailure(500), Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success

        val result = coordinator().join()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Success::class.java)
        coVerify(exactly = 2) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) { clientImpl.evictIdleCoordinatorConnections() }
    }

    @Test
    fun `a 4xx join fails at once without retrying`() = runTest(testDispatcher) {
        stubJoinCall(httpFailure(403))
        val joinAnalytics = stubJoinAnalytics()

        val result = coordinator().join()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Failure::class.java)
        assertThat(connectionFlow.value).isInstanceOf(RealtimeConnection.Failed::class.java)
        coVerify(exactly = 1) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        verify(exactly = 1) { joinAnalytics.onJoinRequestPermanentError(0, "403", any()) }
    }

    @Test
    fun `a join that keeps timing out stops after the last attempt without waiting`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(timeoutFailure())
        val joinAnalytics = stubJoinAnalytics()

        val result = coordinator().join()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Failure::class.java)
        coVerify(exactly = JoinRetryPolicy.MAX_ATTEMPTS) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = JoinRetryPolicy.MAX_ATTEMPTS - 1) {
            clientImpl.evictIdleCoordinatorConnections()
        }
        verify(exactly = 1) {
            joinAnalytics.onJoinRequestRetryExhausted(
                JoinRetryPolicy.MAX_ATTEMPTS,
                "REQUEST_TIMEOUT",
                any(),
            )
        }
        // Two retry delays at most (500 ms + 2.5 s); none after the last attempt.
        assertThat(currentTime).isAtMost(3_000L)
    }

    @Test
    fun `a join that keeps timing out is cancelled when its deadline elapses`() = runTest(
        testDispatcher,
    ) {
        coEvery {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            delay(10_000L)
            timeoutFailure()
        }
        val joinAnalytics = stubJoinAnalytics()

        val result = coordinator().join()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Failure::class.java)
        assertThat(connectionFlow.value).isInstanceOf(RealtimeConnection.Failed::class.java)
        // Two attempts finish, the third is in flight when the 30s deadline cancels it.
        coVerify(exactly = JoinRetryPolicy.MAX_ATTEMPTS) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        verify(exactly = 1) {
            joinAnalytics.onJoinRequestRetryExhausted(
                JoinRetryPolicy.MAX_ATTEMPTS,
                "REQUEST_TIMEOUT",
                any(),
            )
        }
        assertThat(currentTime).isEqualTo(JoinRetryPolicy.MAX_JOIN_DURATION_MS)
    }

    @Test
    fun `a deadline cancellation wrapped by the safe call is a request timeout`() = runTest(
        testDispatcher,
    ) {
        // safeSuspendingCallWithResult catches the deadline and returns it as a failure.
        coEvery {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            try {
                delay(10_000L)
                timeoutFailure()
            } catch (e: TimeoutCancellationException) {
                Failure(Error.ThrowableError("Safe call failed with ${e.message}", e))
            }
        }
        val joinAnalytics = stubJoinAnalytics()

        val result = coordinator().join()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Failure::class.java)
        val timedOut = (result as Failure).value as Error.NetworkError
        assertThat(timedOut.message).isEqualTo("Join timed out after 3 attempts")
        assertThat(timedOut.statusCode).isEqualTo(-1)
        assertThat(timedOut.serverErrorCode).isEqualTo(-1)
        assertThat(timedOut.cause).isInstanceOf(TimeoutCancellationException::class.java)
        assertThat(connectionFlow.value).isEqualTo(RealtimeConnection.Failed(timedOut))
        verify(exactly = 0) {
            joinAnalytics.onJoinRequestPermanentError(any(), "SERVER_ERROR", any())
        }
        verify(exactly = 1) {
            joinAnalytics.onJoinRequestRetryExhausted(
                JoinRetryPolicy.MAX_ATTEMPTS,
                "REQUEST_TIMEOUT",
                "Join timed out after 3 attempts",
            )
        }
        assertThat(currentTime).isEqualTo(JoinRetryPolicy.MAX_JOIN_DURATION_MS)
    }

    @Test
    fun `a timeout cancellation before the deadline is not reported as the join deadline`() =
        runTest(testDispatcher) {
            coEvery {
                apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            } coAnswers {
                try {
                    withTimeout(1_000L) { delay(5_000L) }
                    timeoutFailure()
                } catch (e: TimeoutCancellationException) {
                    Failure(Error.ThrowableError("Safe call failed with ${e.message}", e))
                }
            }
            val joinAnalytics = stubJoinAnalytics()

            val result = coordinator().join()
            advanceUntilIdle()

            assertThat(result).isInstanceOf(Failure::class.java)
            val surfaced = (result as Failure).value as Error.ThrowableError
            assertThat(surfaced.message).startsWith("Safe call failed with")
            assertThat(surfaced.cause).isInstanceOf(TimeoutCancellationException::class.java)
            assertThat(connectionFlow.value).isEqualTo(RealtimeConnection.Failed(surfaced))
            coVerify(exactly = JoinRetryPolicy.MAX_ATTEMPTS) {
                apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            }
            verify(exactly = 0) {
                joinAnalytics.onJoinRequestPermanentError(any(), any(), any())
            }
            verify(exactly = 1) {
                joinAnalytics.onJoinRequestRetryExhausted(
                    JoinRetryPolicy.MAX_ATTEMPTS,
                    "RETRY_EXHAUSTED",
                    "Join failed after ${JoinRetryPolicy.MAX_ATTEMPTS} attempts",
                )
            }
            assertThat(currentTime).isLessThan(JoinRetryPolicy.MAX_JOIN_DURATION_MS)
        }

    @Test
    fun `an outer cancellation wrapped by the safe call propagates without reporting SERVER_ERROR`() =
        runTest(testDispatcher) {
            val started = CompletableDeferred<Unit>()
            coEvery {
                apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            } coAnswers {
                started.complete(Unit)
                try {
                    delay(10_000L)
                    timeoutFailure()
                } catch (e: CancellationException) {
                    Failure(Error.ThrowableError("Safe call failed with ${e.message}", e))
                }
            }
            val joinAnalytics = stubJoinAnalytics()

            val joinJob = launch { coordinator().join() }
            started.await()
            joinJob.cancelAndJoin()

            verify(exactly = 0) {
                joinAnalytics.onJoinRequestPermanentError(any(), any(), any())
            }
            verify(exactly = 0) {
                joinAnalytics.onJoinRequestRetryExhausted(any(), any(), any())
            }
        }

    @Test
    fun `join deadline cancels recovery rejoin so it cannot install a session after failure`() =
        runTest(testDispatcher) {
            stubJoinCall(Success(mockJoinResponse))
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Failure(
                Exception("sfu timeout"),
                cause = SfuConnectFailureCause.SocketStateObservationTimeout,
            )
            var rejoinCancelled = false
            var rejoinInstalledAfterDeadline = false
            val replacementSession = mockk<RtcSession>(relaxed = true)
            coEvery { reconnector.reconnect(any(), any()) } coAnswers {
                try {
                    delay(JoinRetryPolicy.MAX_JOIN_DURATION_MS + 10_000L)
                    rejoinInstalledAfterDeadline = true
                    sessionManager.setActiveSession(replacementSession)
                    connectionFlow.value = RealtimeConnection.Connected
                } catch (ce: CancellationException) {
                    rejoinCancelled = true
                    throw ce
                }
            }

            val result = coordinator().join()
            advanceUntilIdle()

            assertThat(result).isInstanceOf(Failure::class.java)
            assertThat(rejoinCancelled).isTrue()
            assertThat(rejoinInstalledAfterDeadline).isFalse()
            assertThat(sessionFlow.value).isNull()
            assertThat(connectionFlow.value).isInstanceOf(RealtimeConnection.Failed::class.java)
            coVerify(atLeast = 1) { reconnector.cancelActiveReconnect() }
        }

    @Test
    fun `fast failures get every attempt inside the time budget`() = runTest(testDispatcher) {
        stubJoinCall(httpFailure(503))
        val joinAnalytics = stubJoinAnalytics()

        coordinator().join()
        advanceUntilIdle()

        coVerify(exactly = JoinRetryPolicy.MAX_ATTEMPTS) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        verify(exactly = 1) {
            joinAnalytics.onJoinRequestRetryExhausted(
                JoinRetryPolicy.MAX_ATTEMPTS,
                "RETRY_EXHAUSTED",
                any(),
            )
        }
    }

    @Test
    fun `a join refused as unrecoverable fails at once without retrying`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(httpFailure(503, """{"code":17,"unrecoverable":true}"""))
        val joinAnalytics = stubJoinAnalytics()

        val result = coordinator().join()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Failure::class.java)
        assertThat(connectionFlow.value).isInstanceOf(RealtimeConnection.Failed::class.java)
        coVerify(exactly = 1) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        verify(exactly = 1) { joinAnalytics.onJoinRequestPermanentError(0, "503", any()) }
    }

    @Test
    fun `a 403 ended livestream NetworkError is returned verbatim with backend message and codes`() =
        runTest(testDispatcher) {
            val body =
                """{"code":17,"message":"Can't join call, it has already ended","StatusCode":403,"unrecoverable":true}"""
            val raw = OkHttpResponse.Builder()
                .code(403)
                .message("Forbidden")
                .protocol(Protocol.HTTP_1_1)
                .request(Request.Builder().url("https://video.stream-io-api.com/join").build())
                .build()
            val httpException = HttpException(Response.error<Any>(body.toResponseBody(), raw))
            val networkError = Error.NetworkError(
                message = "Can't join call, it has already ended",
                serverErrorCode = 17,
                statusCode = 403,
                cause = httpException,
            )
            stubJoinCall(Failure(networkError))
            val joinAnalytics = stubJoinAnalytics()

            val result = coordinator().join()
            advanceUntilIdle()

            assertThat(result).isInstanceOf(Failure::class.java)
            val returnedError = (result as Failure).value as Error.NetworkError
            assertThat(returnedError.message).isEqualTo("Can't join call, it has already ended")
            assertThat(returnedError.serverErrorCode).isEqualTo(17)
            assertThat(returnedError.statusCode).isEqualTo(403)
            assertThat(connectionFlow.value).isEqualTo(RealtimeConnection.Failed(networkError))
            coVerify(exactly = 1) {
                apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            }
            verify(exactly = 1) {
                joinAnalytics.onJoinRequestPermanentError(
                    0,
                    "403",
                    "Can't join call, it has already ended",
                )
            }
        }

    @Test
    fun `a leave during the retry delay stops the join without another attempt`() = runTest(
        testDispatcher,
    ) {
        var leaveStarted = false
        every { lifecycle.hasLeaveStarted() } answers { leaveStarted }
        coEvery {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers { timeoutFailure() }
        coEvery { clientImpl.evictIdleCoordinatorConnections() } answers { leaveStarted = true }
        val joinAnalytics = stubJoinAnalytics()

        val result = coordinator().join()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Failure::class.java)
        coVerify(exactly = 1) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        verify(exactly = 0) { joinAnalytics.onJoinRequestRetryExhausted(any(), any(), any()) }
    }

    private fun stubJoinAnalytics(): JoinAnalytics {
        val joinAnalytics = mockk<JoinAnalytics>(relaxed = true)
        every { callAnalytics.joinAnalytics } returns joinAnalytics
        return joinAnalytics
    }

    private fun dnsFailure() = Failure(
        Error.ThrowableError(
            "Safe call failed with Unable to resolve host",
            UnknownHostException("Unable to resolve host"),
        ),
    )

    private fun timeoutFailure() = Failure(
        Error.ThrowableError(
            "Safe call failed with POST video.stream-io-api.com/join failed: request timed out",
            InterruptedIOException("timeout"),
        ),
    )

    private fun httpFailure(
        code: Int,
        body: String = "{}",
        headers: Headers = Headers.headersOf(),
    ): Failure {
        val raw = OkHttpResponse.Builder()
            .code(code)
            .message("HTTP $code")
            .protocol(Protocol.HTTP_1_1)
            .request(Request.Builder().url("https://video.stream-io-api.com/join").build())
            .headers(headers)
            .build()
        return Failure(
            Error.ThrowableError(
                "Safe call failed with HTTP $code",
                HttpException(Response.error<Any>(body.toResponseBody(), raw)),
            ),
        )
    }

    @Test
    fun `repeated 429 responses exhaust attempts and report 429`() =
        runTest(testDispatcher) {
            stubJoinCall(httpFailure(429))
            val joinAnalytics = stubJoinAnalytics()

            val result = coordinator().join()
            advanceUntilIdle()

            assertThat(result).isInstanceOf(Failure::class.java)
            coVerify(exactly = JoinRetryPolicy.MAX_ATTEMPTS) {
                apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            }
            verify(exactly = 1) {
                joinAnalytics.onJoinRequestRetryExhausted(
                    JoinRetryPolicy.MAX_ATTEMPTS,
                    "429",
                    any(),
                )
            }
        }

    @Test
    fun `an exhausted 429 returns the server NetworkError instead of a generic message`() =
        runTest(testDispatcher) {
            val networkError = Error.NetworkError(
                message = "Too many requests",
                serverErrorCode = 9,
                statusCode = 429,
            )
            stubJoinCall(Failure(networkError))
            val joinAnalytics = stubJoinAnalytics()

            val result = coordinator().join()
            advanceUntilIdle()

            val returned = (result as Failure).value as Error.NetworkError
            assertThat(returned.message).isEqualTo("Too many requests")
            assertThat(returned.serverErrorCode).isEqualTo(9)
            assertThat(returned.statusCode).isEqualTo(429)
            assertThat(connectionFlow.value).isEqualTo(RealtimeConnection.Failed(networkError))
            coVerify(exactly = JoinRetryPolicy.MAX_ATTEMPTS) {
                apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            }
            verify(exactly = 1) {
                joinAnalytics.onJoinRequestRetryExhausted(
                    JoinRetryPolicy.MAX_ATTEMPTS,
                    "429",
                    "Join failed after ${JoinRetryPolicy.MAX_ATTEMPTS} attempts",
                )
            }
        }

    @Test
    fun `an exhausted 503 returns the server NetworkError`() = runTest(testDispatcher) {
        val networkError = Error.NetworkError(
            message = "Service unavailable",
            serverErrorCode = 17,
            statusCode = 503,
        )
        stubJoinCall(Failure(networkError))

        val result = coordinator().join()
        advanceUntilIdle()

        val returned = (result as Failure).value as Error.NetworkError
        assertThat(returned.message).isEqualTo("Service unavailable")
        assertThat(returned.serverErrorCode).isEqualTo(17)
        assertThat(returned.statusCode).isEqualTo(503)
        assertThat(connectionFlow.value).isEqualTo(RealtimeConnection.Failed(networkError))
    }

    @Test
    fun `concurrent joins issue a single coordinator join and share one session`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(Success(mockJoinResponse))
        // Suspends until released, so all callers are inside join at the same time —
        // which is exactly the window the old session.value check failed to cover.
        val connectGate = CompletableDeferred<Unit>()
        coEvery { mockSession.connectInternal() } coAnswers {
            connectGate.await()
            SfuConnectionResult.Success
        }
        val coordinator = coordinator()

        val joins = (1..5).map {
            async { coordinator.join() }
        }
        runCurrent()
        connectGate.complete(Unit)
        val results = joins.awaitAll()
        advanceUntilIdle()

        results.forEach { assertThat(it).isInstanceOf(Success::class.java) }
        assertThat(results.map { (it as Success).value }.distinct()).hasSize(1)
        // One join request and one SFU connect for five callers.
        coVerify(exactly = 1) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 1) { mockSession.connectInternal() }
        verify(exactly = 1) { sessionManager.setActiveSession(mockSession) }
        verify(exactly = 4) { mockSession.sfuTracer.trace("join-coalesced", any()) }
        val joinAnalytics = callAnalytics.joinAnalytics
        verify(exactly = 5) { joinAnalytics.onJoinFunctionStart() }
    }

    @Test
    fun `concurrent joins run the join setup exactly once`() = runTest(testDispatcher) {
        stubJoinCall(Success(mockJoinResponse))
        val connectGate = CompletableDeferred<Unit>()
        coEvery { mockSession.connectInternal() } coAnswers {
            connectGate.await()
            SfuConnectionResult.Success
        }
        val coordinator = coordinator()
        val interceptor = mockk<CallJoinInterceptor>(relaxed = true)

        // The interceptor-carrying caller goes first, then a bare join() like the auto-join in
        // CallState — which used to overwrite the interceptor with null.
        val first = async { coordinator.join(callJoinInterceptor = interceptor) }
        runCurrent()
        val second = async { coordinator.join() }
        runCurrent()
        connectGate.complete(Unit)
        val results = listOf(first, second).awaitAll()
        advanceUntilIdle()

        results.forEach { assertThat(it).isInstanceOf(Success::class.java) }
        val joinAnalytics = callAnalytics.joinAnalytics
        verify(exactly = 2) { joinAnalytics.onJoinFunctionStart() }
        verify(exactly = 1) { callAnalytics.mediaPermissionObserver.mediaPermissionStatus() }
        verify(exactly = 1) { lifecycle.resetLeaveGuard() }
        verify { state.callJoinInterceptor = interceptor }
        verify(exactly = 0) { state.callJoinInterceptor = null }
    }

    @Test
    fun `cancelled first waiter yields the next still-active interceptor`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(Success(mockJoinResponse))
        val connectGate = CompletableDeferred<Unit>()
        coEvery { mockSession.connectInternal() } coAnswers {
            connectGate.await()
            SfuConnectionResult.Success
        }
        val coordinator = coordinator()
        val firstInterceptor = mockk<CallJoinInterceptor>(relaxed = true)
        val secondInterceptor = mockk<CallJoinInterceptor>(relaxed = true)

        val first = async { coordinator.join(callJoinInterceptor = firstInterceptor) }
        runCurrent()
        first.cancel()
        runCurrent()
        assertFailsWith<CancellationException> { first.await() }

        val second = async { coordinator.join(callJoinInterceptor = secondInterceptor) }
        runCurrent()
        verify { state.callJoinInterceptor = secondInterceptor }

        connectGate.complete(Unit)
        assertThat(second.await()).isInstanceOf(Success::class.java)
    }

    @Test
    fun `active first waiter keeps its interceptor when a later join coalesces`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(Success(mockJoinResponse))
        val connectGate = CompletableDeferred<Unit>()
        coEvery { mockSession.connectInternal() } coAnswers {
            connectGate.await()
            SfuConnectionResult.Success
        }
        val coordinator = coordinator()
        val firstInterceptor = mockk<CallJoinInterceptor>(relaxed = true)
        val secondInterceptor = mockk<CallJoinInterceptor>(relaxed = true)

        val first = async { coordinator.join(callJoinInterceptor = firstInterceptor) }
        runCurrent()
        val second = async { coordinator.join(callJoinInterceptor = secondInterceptor) }
        runCurrent()

        verify { state.callJoinInterceptor = firstInterceptor }

        connectGate.complete(Unit)
        listOf(first, second).awaitAll()
        advanceUntilIdle()
        verify { state.callJoinInterceptor = firstInterceptor }
    }

    @Test
    fun `leader installs interceptor before awaiting the guest token`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        val guestGate = CompletableDeferred<Unit>()
        every { clientImpl.guestUserJob } returns testScope.async { guestGate.await() }
        val interceptor = mockk<CallJoinInterceptor>(relaxed = true)
        val coordinator = coordinator()

        val join = async { coordinator.join(callJoinInterceptor = interceptor) }
        runCurrent()

        verify(atLeast = 1) { state.callJoinInterceptor = interceptor }
        coVerify(exactly = 0) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }

        guestGate.complete(Unit)
        advanceUntilIdle()
        assertThat(join.await()).isInstanceOf(Success::class.java)
    }

    @Test
    fun `a join after the previous one finished starts a fresh attempt`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        val coordinator = coordinator()

        coordinator.join()
        advanceUntilIdle()
        // The completed in-flight join must not be reused, otherwise a later join() would
        // replay a stale result instead of starting again.
        sessionFlow.value = null
        coordinator.join()
        advanceUntilIdle()

        coVerify(exactly = 2) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `cancelling one waiter leaves the shared join running for others`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(Success(mockJoinResponse))
        val connectGate = CompletableDeferred<Unit>()
        coEvery { mockSession.connectInternal() } coAnswers {
            connectGate.await()
            SfuConnectionResult.Success
        }
        val coordinator = coordinator()

        // Two different caller jobs (e.g. Activity A and Activity B / CallState auto-join).
        val first = async { coordinator.join() }
        runCurrent()
        val second = async { coordinator.join() }
        runCurrent()

        first.cancel()
        runCurrent()
        assertFailsWith<CancellationException> { first.await() }

        // Shared call-scoped join must still be alive for the second waiter.
        connectGate.complete(Unit)
        val secondResult = second.await()
        advanceUntilIdle()

        assertThat(secondResult).isInstanceOf(Success::class.java)
        coVerify(exactly = 1) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 1) { mockSession.connectInternal() }
    }

    @Test
    fun `cancelling the last waiter does not abort the shared join`() = runTest(testDispatcher) {
        val joinRequestGate = CompletableDeferred<Unit>()
        coEvery {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            joinRequestGate.await()
            Success(mockJoinResponse)
        }
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        val coordinator = coordinator()

        val first = async { coordinator.join() }
        runCurrent()
        val second = async { coordinator.join() }
        runCurrent()

        first.cancel()
        second.cancel()
        runCurrent()
        assertFailsWith<CancellationException> { first.await() }
        assertFailsWith<CancellationException> { second.await() }

        joinRequestGate.complete(Unit)
        advanceUntilIdle()

        // Call-scoped join keeps running after the UI waiters drop (incoming accept can
        // finish/recreate the Activity). Leave still aborts it by cancelling the call scope.
        assertThat(sessionFlow.value).isSameInstanceAs(mockSession)
        verify { sessionManager.setActiveSession(mockSession) }

        val retry = coordinator.join()
        advanceUntilIdle()
        assertThat(retry).isInstanceOf(Success::class.java)
        assertThat((retry as Success).value).isSameInstanceAs(mockSession)
        coVerify(exactly = 1) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `cancelling the sole waiter does not abort the call-scoped join`() = runTest(
        testDispatcher,
    ) {
        val joinRequestGate = CompletableDeferred<Unit>()
        coEvery {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            joinRequestGate.await()
            Success(mockJoinResponse)
        }
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        val coordinator = coordinator()

        val join = async { coordinator.join() }
        runCurrent()
        join.cancel()
        runCurrent()
        assertFailsWith<CancellationException> { join.await() }

        joinRequestGate.complete(Unit)
        advanceUntilIdle()

        assertThat(sessionFlow.value).isSameInstanceAs(mockSession)
        verify { sessionManager.setActiveSession(mockSession) }
    }

    @Test
    fun `cancelling after setActiveSession lets the in-flight join finish`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(Success(mockJoinResponse))
        val connectGate = CompletableDeferred<Unit>()
        coEvery { mockSession.connectInternal() } coAnswers {
            connectGate.await()
            SfuConnectionResult.Success
        }
        val coordinator = coordinator()

        val join = async { coordinator.join() }
        runCurrent()
        assertThat(sessionFlow.value).isSameInstanceAs(mockSession)
        assertThat(connectionFlow.value).isInstanceOf(RealtimeConnection.Joined::class.java)

        join.cancel()
        runCurrent()
        assertFailsWith<CancellationException> { join.await() }

        connectGate.complete(Unit)
        advanceUntilIdle()

        assertThat(sessionFlow.value).isSameInstanceAs(mockSession)
        assertThat(connectionFlow.value).isInstanceOf(RealtimeConnection.Joined::class.java)
        verify(exactly = 0) { mockSession.cleanup() }

        val retry = coordinator.join()
        advanceUntilIdle()
        assertThat(retry).isInstanceOf(Success::class.java)
        assertThat((retry as Success).value).isSameInstanceAs(mockSession)
        coVerify(exactly = 1) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `a session that cannot connect is cleaned up rather than left running`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Failure(
            Exception("permanent auth error"),
            cause = SfuConnectFailureCause.TerminalSocketFailure,
        )

        val result = coordinator().joinInternal(
            joinAnalyticsModel = JoinAnalyticsModel(0, JoinReason.FirstAttempt),
        )
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Failure::class.java)
        verify { mockSession.cleanup() }
        assertThat(sessionFlow.value).isNull()
    }

    @Test
    fun `failed recovery tears down the join session and any reconnect replacement`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(Success(mockJoinResponse))
        val replacement = mockk<RtcSession>(relaxed = true)
        coEvery { mockSession.connectInternal() } coAnswers {
            // Reconnect swapped the active session before recovery settled as failed.
            sessionFlow.value = replacement
            connectionFlow.value = RealtimeConnection.ReconnectingFailed
            SfuConnectionResult.Failure(
                Exception("recoverable socket failure"),
                cause = SfuConnectFailureCause.RecoverableSocketFailure,
            )
        }

        val result = coordinator().joinInternal(
            joinAnalyticsModel = JoinAnalyticsModel(0, JoinReason.FirstAttempt),
        )
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Failure::class.java)
        verify { mockSession.cleanup() }
        verify { replacement.cleanup() }
        assertThat(sessionFlow.value).isNull()
    }

    @Test
    fun `join succeeds when a recoverable socket failure recovers`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } coAnswers {
            // The reconnect settled as Connected before recovery was evaluated.
            connectionFlow.value = RealtimeConnection.Connected
            SfuConnectionResult.Failure(
                Exception("recoverable socket failure"),
                cause = SfuConnectFailureCause.RecoverableSocketFailure,
            )
        }

        val result = coordinator().joinInternal(
            joinAnalyticsModel = JoinAnalyticsModel(0, JoinReason.FirstAttempt),
        )
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Success::class.java)
    }

    @Test
    fun `joinAndRing joins then rings the members`() = runTest(testDispatcher) {
        val callSettings = mockk<CallSettingsResponse>(relaxed = true)
        every { state.settings } returns MutableStateFlow(callSettings)
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        coEvery { apiClient.ring(any<RingCallRequest>()) } returns
            Success(mockk<RingCallResponse>(relaxed = true))

        val result = coordinator().joinAndRing(members = listOf("u1"))
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Success::class.java)
        // Media setup must run only after registerOutgoingRing and Telecom registration settle so
        // MicrophoneManager observes TelecomCall.Registered and skips starting AudioSwitch.
        coVerifyOrder {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            mockSession.connectInternal()
            apiClient.ring(any<RingCallRequest>())
            callRegistry.registerOutgoingRing()
            callRegistry.awaitOutgoingTelecomRegistration()
            state.updateRingingState()
            media.updateMediaManagerFromSettings(callSettings)
        }
    }

    @Test
    fun `joinAndRing rings with the video param when it differs from the settings`() =
        runTest(testDispatcher) {
            every { state.settings } returns MutableStateFlow(settingsWithVideo(enabled = true))
            stubSuccessfulJoinAndRing()

            coordinator().joinAndRing(members = listOf("u1"), video = false)
            advanceUntilIdle()

            coVerify(exactly = 1) { apiClient.ring(RingCallRequest(false, listOf("u1"))) }
        }

    @Test
    fun `joinAndRing rings as video when asked to and the settings disable video`() =
        runTest(testDispatcher) {
            every { state.settings } returns MutableStateFlow(settingsWithVideo(enabled = false))
            stubSuccessfulJoinAndRing()

            coordinator().joinAndRing(members = listOf("u1"), video = true)
            advanceUntilIdle()

            coVerify(exactly = 1) { apiClient.ring(RingCallRequest(true, listOf("u1"))) }
        }

    @Test
    fun `joinAndRing without a video param uses the settings that arrive with the join`() =
        runTest(testDispatcher) {
            val settings = MutableStateFlow<CallSettingsResponse?>(null)
            every { state.settings } returns settings
            stubSuccessfulJoinAndRing()
            coEvery { mockSession.connectInternal() } coAnswers {
                settings.value = settingsWithVideo(enabled = true)
                SfuConnectionResult.Success
            }

            coordinator().joinAndRing(members = listOf("u1"))
            advanceUntilIdle()

            coVerify(exactly = 1) { apiClient.ring(RingCallRequest(true, listOf("u1"))) }
        }

    private fun settingsWithVideo(enabled: Boolean): CallSettingsResponse =
        mockk(relaxed = true) { every { video.enabled } returns enabled }

    private fun stubSuccessfulJoinAndRing() {
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        coEvery { apiClient.ring(any<RingCallRequest>()) } returns
            Success(mockk<RingCallResponse>(relaxed = true))
    }

    @Test
    fun `joinAndRing leaves the call when ringing fails`() = runTest(testDispatcher) {
        val callSettings = mockk<CallSettingsResponse>(relaxed = true)
        every { state.settings } returns MutableStateFlow(callSettings)
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        coEvery { apiClient.ring(any<RingCallRequest>()) } returns
            Failure(Error.GenericError("ring failed"))

        val result = coordinator().joinAndRing(members = listOf("u1"))
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Failure::class.java)
        coVerify { lifecycle.leave(any<CallLeaveReason>()) }
        verify { state.toggleJoinAndRingProgress(false) }
        verify(exactly = 0) { callRegistry.registerOutgoingRing() }
        coVerify(exactly = 0) { callRegistry.awaitOutgoingTelecomRegistration() }
        verify(exactly = 0) { media.updateMediaManagerFromSettings(any()) }
    }

    @Test
    fun `joinAndRing resets progress and skips Telecom and media when join fails`() =
        runTest(testDispatcher) {
            val callSettings = mockk<CallSettingsResponse>(relaxed = true)
            every { state.settings } returns MutableStateFlow(callSettings)
            stubJoinCall(httpFailure(403))

            val result = coordinator().joinAndRing(members = listOf("u1"))
            advanceUntilIdle()

            assertThat(result).isInstanceOf(Failure::class.java)
            verify { state.toggleJoinAndRingProgress(true) }
            verify { state.toggleJoinAndRingProgress(false) }
            coVerify(exactly = 0) { apiClient.ring(any<RingCallRequest>()) }
            verify(exactly = 0) { callRegistry.registerOutgoingRing() }
            coVerify(exactly = 0) { callRegistry.awaitOutgoingTelecomRegistration() }
            verify(exactly = 0) { media.updateMediaManagerFromSettings(any()) }
        }

    @Test
    fun `joinAndRing skips outgoing registration and media when leave starts during ring`() =
        runTest(testDispatcher) {
            val callSettings = mockk<CallSettingsResponse>(relaxed = true)
            every { state.settings } returns MutableStateFlow(callSettings)
            stubJoinCall(Success(mockJoinResponse))
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
            var leaveStarted = false
            every { lifecycle.hasLeaveStarted() } answers { leaveStarted }
            coEvery { apiClient.ring(any<RingCallRequest>()) } coAnswers {
                leaveStarted = true
                Success(mockk<RingCallResponse>(relaxed = true))
            }

            val result = coordinator().joinAndRing(members = listOf("u1"))
            advanceUntilIdle()

            assertThat(result).isInstanceOf(Failure::class.java)
            verify { state.toggleJoinAndRingProgress(false) }
            verify(exactly = 0) { callRegistry.registerOutgoingRing() }
            coVerify(exactly = 0) { callRegistry.awaitOutgoingTelecomRegistration() }
            verify(exactly = 0) { media.updateMediaManagerFromSettings(any()) }
        }

    @Test
    fun `joinAndRing skips media setup when leave starts while awaiting Telecom`() =
        runTest(testDispatcher) {
            val callSettings = mockk<CallSettingsResponse>(relaxed = true)
            every { state.settings } returns MutableStateFlow(callSettings)
            stubJoinCall(Success(mockJoinResponse))
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
            coEvery { apiClient.ring(any<RingCallRequest>()) } returns
                Success(mockk<RingCallResponse>(relaxed = true))
            var leaveStarted = false
            every { lifecycle.hasLeaveStarted() } answers { leaveStarted }
            coEvery { callRegistry.awaitOutgoingTelecomRegistration() } coAnswers {
                leaveStarted = true
            }

            val result = coordinator().joinAndRing(members = listOf("u1"))
            advanceUntilIdle()

            assertThat(result).isInstanceOf(Failure::class.java)
            verify { state.toggleJoinAndRingProgress(false) }
            verify(exactly = 1) { callRegistry.registerOutgoingRing() }
            verify(exactly = 0) { media.updateMediaManagerFromSettings(any()) }
        }

    @Test
    fun `cancelling joinAndRing during join still rings and initializes media`() =
        runTest(testDispatcher) {
            val callSettings = mockk<CallSettingsResponse>(relaxed = true)
            every { state.settings } returns MutableStateFlow(callSettings)
            val joinGate = CompletableDeferred<Unit>()
            coEvery {
                apiClient.joinRequest(
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                )
            } coAnswers {
                joinGate.await()
                Success(mockJoinResponse)
            }
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
            coEvery { apiClient.ring(any<RingCallRequest>()) } returns
                Success(mockk<RingCallResponse>(relaxed = true))

            val ringJoin = async { coordinator().joinAndRing(members = listOf("u1")) }
            runCurrent()
            ringJoin.cancel()
            runCurrent()
            assertFailsWith<CancellationException> { ringJoin.await() }

            joinGate.complete(Unit)
            advanceUntilIdle()

            coVerify(exactly = 1) { apiClient.ring(any<RingCallRequest>()) }
            verify(exactly = 1) { callRegistry.registerOutgoingRing() }
            verify(exactly = 1) { media.updateMediaManagerFromSettings(callSettings) }
            verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
        }

    @Test
    fun `leave during join skips ring after the joinAndRing waiter is cancelled`() =
        runTest(testDispatcher) {
            val joinGate = CompletableDeferred<Unit>()
            coEvery {
                apiClient.joinRequest(
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                )
            } coAnswers {
                joinGate.await()
                Success(mockJoinResponse)
            }
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
            var leaveStarted = false
            every { lifecycle.hasLeaveStarted() } answers { leaveStarted }

            val ringJoin = async { coordinator().joinAndRing(members = listOf("u1")) }
            runCurrent()
            ringJoin.cancel()
            runCurrent()
            leaveStarted = true
            joinGate.complete(Unit)
            advanceUntilIdle()

            coVerify(exactly = 0) { apiClient.ring(any<RingCallRequest>()) }
            verify(exactly = 0) { callRegistry.registerOutgoingRing() }
            verify(exactly = 0) { media.updateMediaManagerFromSettings(any()) }
        }

    @Test
    fun `cancelling joinAndRing during ring does not leave the call`() = runTest(testDispatcher) {
        val callSettings = mockk<CallSettingsResponse>(relaxed = true)
        every { state.settings } returns MutableStateFlow(callSettings)
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        val ringGate = CompletableDeferred<Unit>()
        coEvery { apiClient.ring(any<RingCallRequest>()) } coAnswers {
            ringGate.await()
            Success(mockk<RingCallResponse>(relaxed = true))
        }

        val subject = coordinator()
        val ringJoin = async { subject.joinAndRing(members = listOf("u1")) }
        runCurrent()
        ringJoin.cancel()
        runCurrent()
        assertFailsWith<CancellationException> { ringJoin.await() }

        ringGate.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 1) { apiClient.ring(any<RingCallRequest>()) }
        verify(exactly = 1) { callRegistry.registerOutgoingRing() }
        verify(exactly = 1) { media.updateMediaManagerFromSettings(callSettings) }
        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
    }

    @Test
    fun `cancelling joinAndRing during Telecom wait still initializes media`() =
        runTest(testDispatcher) {
            val callSettings = mockk<CallSettingsResponse>(relaxed = true)
            every { state.settings } returns MutableStateFlow(callSettings)
            stubJoinCall(Success(mockJoinResponse))
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
            coEvery { apiClient.ring(any<RingCallRequest>()) } returns
                Success(mockk<RingCallResponse>(relaxed = true))
            val telecomGate = CompletableDeferred<Unit>()
            coEvery { callRegistry.awaitOutgoingTelecomRegistration() } coAnswers {
                telecomGate.await()
            }

            val ringJoin = async { coordinator().joinAndRing(members = listOf("u1")) }
            runCurrent()
            ringJoin.cancel()
            runCurrent()
            assertFailsWith<CancellationException> { ringJoin.await() }

            telecomGate.complete(Unit)
            advanceUntilIdle()

            verify(exactly = 1) { media.updateMediaManagerFromSettings(callSettings) }
            verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
        }

    @Test
    fun `ring cancellation is not treated as ring failure`() = runTest(testDispatcher) {
        val callSettings = mockk<CallSettingsResponse>(relaxed = true)
        every { state.settings } returns MutableStateFlow(callSettings)
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        coEvery { apiClient.ring(any<RingCallRequest>()) } throws CancellationException("Job was cancelled")

        assertFailsWith<CancellationException> {
            coordinator().joinAndRing(members = listOf("u1"))
        }
        advanceUntilIdle()

        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
        verify(exactly = 0) { callRegistry.registerOutgoingRing() }
        verify(exactly = 0) { media.updateMediaManagerFromSettings(any()) }
    }

    @Test
    fun `a completed joinAndRing does not ring again`() = runTest(testDispatcher) {
        val callSettings = mockk<CallSettingsResponse>(relaxed = true)
        every { state.settings } returns MutableStateFlow(callSettings)
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        coEvery { apiClient.ring(any<RingCallRequest>()) } returns
            Success(mockk<RingCallResponse>(relaxed = true))

        val subject = coordinator()
        assertThat(subject.joinAndRing(members = listOf("u1"))).isInstanceOf(Success::class.java)
        advanceUntilIdle()
        assertThat(subject.joinAndRing(members = listOf("u1"))).isInstanceOf(Success::class.java)
        advanceUntilIdle()

        coVerify(exactly = 1) { apiClient.ring(any<RingCallRequest>()) }
        verify(exactly = 1) { callRegistry.registerOutgoingRing() }
        verify(exactly = 1) { media.updateMediaManagerFromSettings(callSettings) }
    }

    @Test
    fun `cancelled joinAndRing waiter yields the next still-active interceptor`() = runTest(
        testDispatcher,
    ) {
        val callSettings = mockk<CallSettingsResponse>(relaxed = true)
        every { state.settings } returns MutableStateFlow(callSettings)
        stubJoinCall(Success(mockJoinResponse))
        val connectGate = CompletableDeferred<Unit>()
        coEvery { mockSession.connectInternal() } coAnswers {
            connectGate.await()
            SfuConnectionResult.Success
        }
        coEvery { apiClient.ring(any<RingCallRequest>()) } returns
            Success(mockk<RingCallResponse>(relaxed = true))
        val coordinator = coordinator()
        val firstInterceptor = mockk<CallJoinInterceptor>(relaxed = true)
        val secondInterceptor = mockk<CallJoinInterceptor>(relaxed = true)

        val first = async {
            coordinator.joinAndRing(members = listOf("u1"), callJoinInterceptor = firstInterceptor)
        }
        runCurrent()
        first.cancel()
        runCurrent()
        assertFailsWith<CancellationException> { first.await() }

        val second = async {
            coordinator.joinAndRing(members = listOf("u1"), callJoinInterceptor = secondInterceptor)
        }
        runCurrent()
        verify { state.callJoinInterceptor = secondInterceptor }

        connectGate.complete(Unit)
        assertThat(second.await()).isInstanceOf(Success::class.java)
    }

    @Test
    fun `cancelled joinAndRing waiter yields a coalesced join interceptor`() = runTest(
        testDispatcher,
    ) {
        val callSettings = mockk<CallSettingsResponse>(relaxed = true)
        every { state.settings } returns MutableStateFlow(callSettings)
        stubJoinCall(Success(mockJoinResponse))
        val connectGate = CompletableDeferred<Unit>()
        coEvery { mockSession.connectInternal() } coAnswers {
            connectGate.await()
            SfuConnectionResult.Success
        }
        coEvery { apiClient.ring(any<RingCallRequest>()) } returns
            Success(mockk<RingCallResponse>(relaxed = true))
        val coordinator = coordinator()
        val firstInterceptor = mockk<CallJoinInterceptor>(relaxed = true)
        val joinInterceptor = mockk<CallJoinInterceptor>(relaxed = true)

        val first = async {
            coordinator.joinAndRing(members = listOf("u1"), callJoinInterceptor = firstInterceptor)
        }
        runCurrent()
        first.cancel()
        runCurrent()
        assertFailsWith<CancellationException> { first.await() }

        val coalescedJoin = async { coordinator.join(callJoinInterceptor = joinInterceptor) }
        runCurrent()
        verify { state.callJoinInterceptor = joinInterceptor }

        connectGate.complete(Unit)
        assertThat(coalescedJoin.await()).isInstanceOf(Success::class.java)
    }

    @Test
    fun `completed joinAndRing re-entry keeps the completed interceptor`() = runTest(
        testDispatcher,
    ) {
        val callSettings = mockk<CallSettingsResponse>(relaxed = true)
        every { state.settings } returns MutableStateFlow(callSettings)
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        coEvery { apiClient.ring(any<RingCallRequest>()) } returns
            Success(mockk<RingCallResponse>(relaxed = true))
        val coordinator = coordinator()
        val firstInterceptor = mockk<CallJoinInterceptor>(relaxed = true)
        val secondInterceptor = mockk<CallJoinInterceptor>(relaxed = true)

        assertThat(
            coordinator.joinAndRing(members = listOf("u1"), callJoinInterceptor = firstInterceptor),
        ).isInstanceOf(Success::class.java)
        advanceUntilIdle()
        ringingStateFlow.value = RingingState.Outgoing()

        assertThat(
            coordinator.joinAndRing(
                members = listOf("u1"),
                callJoinInterceptor = secondInterceptor,
            ),
        ).isInstanceOf(Success::class.java)
        verify { state.callJoinInterceptor = firstInterceptor }
        verify(exactly = 0) { state.callJoinInterceptor = secondInterceptor }
    }

    @Test
    fun `joinAndRing re-entry on Active does not install a new interceptor`() = runTest(
        testDispatcher,
    ) {
        val callSettings = mockk<CallSettingsResponse>(relaxed = true)
        every { state.settings } returns MutableStateFlow(callSettings)
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        coEvery { apiClient.ring(any<RingCallRequest>()) } returns
            Success(mockk<RingCallResponse>(relaxed = true))
        var installedInterceptor: CallJoinInterceptor? = null
        every { state.callJoinInterceptor = any() } answers {
            installedInterceptor = firstArg()
        }
        every { state.callJoinInterceptor } answers { installedInterceptor }
        val coordinator = coordinator()
        val firstInterceptor = mockk<CallJoinInterceptor>(relaxed = true)
        val secondInterceptor = mockk<CallJoinInterceptor>(relaxed = true)

        assertThat(
            coordinator.joinAndRing(members = listOf("u1"), callJoinInterceptor = firstInterceptor),
        ).isInstanceOf(Success::class.java)
        advanceUntilIdle()
        coordinator.clearJoinInterceptors()
        ringingStateFlow.value = RingingState.Active

        assertThat(
            coordinator.joinAndRing(
                members = listOf("u1"),
                callJoinInterceptor = secondInterceptor,
            ),
        ).isInstanceOf(Success::class.java)
        assertThat(installedInterceptor).isNull()
        verify(exactly = 0) { state.callJoinInterceptor = secondInterceptor }
    }

    @Test
    fun `live join keeps its interceptor when joinAndRing coalesces later`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(Success(mockJoinResponse))
        val connectGate = CompletableDeferred<Unit>()
        val ringGate = CompletableDeferred<Unit>()
        var installedInterceptor: CallJoinInterceptor? = null
        var installedProvider: (() -> CallJoinInterceptor?)? = null
        every { state.callJoinInterceptor = any() } answers {
            installedInterceptor = firstArg()
        }
        every { state.callJoinInterceptor } answers { installedInterceptor }
        every { state.callJoinInterceptorProvider = any() } answers {
            installedProvider = firstArg()
        }
        coEvery { mockSession.connectInternal() } coAnswers {
            connectGate.await()
            SfuConnectionResult.Success
        }
        coEvery { apiClient.ring(any<RingCallRequest>()) } coAnswers {
            ringGate.await()
            Success(mockk<RingCallResponse>(relaxed = true))
        }
        val coordinator = coordinator()
        val joinInterceptor = mockk<CallJoinInterceptor>(relaxed = true)
        val ringInterceptor = mockk<CallJoinInterceptor>(relaxed = true)

        val first = async { coordinator.join(callJoinInterceptor = joinInterceptor) }
        runCurrent()
        val ringJoin = async {
            coordinator.joinAndRing(members = listOf("u1"), callJoinInterceptor = ringInterceptor)
        }
        runCurrent()
        verify { state.callJoinInterceptor = joinInterceptor }

        connectGate.complete(Unit)
        assertThat(first.await()).isInstanceOf(Success::class.java)
        runCurrent()
        // Join has returned, but joinAndRing is still ringing. Active must still see J.
        assertThat(installedProvider?.invoke()).isSameInstanceAs(joinInterceptor)
        verify(exactly = 0) { state.callJoinInterceptor = ringInterceptor }

        sessionFlow.value = null
        val laterJoin = async { coordinator.join() }
        runCurrent()
        // A later bare join must not hand Active to the still-ringing joinAndRing interceptor.
        assertThat(installedProvider?.invoke()).isSameInstanceAs(joinInterceptor)
        verify(exactly = 0) { state.callJoinInterceptor = ringInterceptor }
        laterJoin.cancel()
        runCurrent()

        ringGate.complete(Unit)
        assertThat(ringJoin.await()).isInstanceOf(Success::class.java)
        advanceUntilIdle()
        verify { state.callJoinInterceptor = joinInterceptor }
        verify(exactly = 0) { state.callJoinInterceptor = ringInterceptor }
        assertThat(installedProvider?.invoke()).isSameInstanceAs(joinInterceptor)
    }

    @Test
    fun `cancelled sole waiter clears its interceptor`() = runTest(testDispatcher) {
        stubJoinCall(Success(mockJoinResponse))
        val connectGate = CompletableDeferred<Unit>()
        coEvery { mockSession.connectInternal() } coAnswers {
            connectGate.await()
            SfuConnectionResult.Success
        }
        var installedInterceptor: CallJoinInterceptor? = null
        every { state.callJoinInterceptor = any() } answers {
            installedInterceptor = firstArg()
        }
        every { state.callJoinInterceptor } answers { installedInterceptor }
        val coordinator = coordinator()
        val interceptor = mockk<CallJoinInterceptor>(relaxed = true)

        val join = async { coordinator.join(callJoinInterceptor = interceptor) }
        runCurrent()
        verify { state.callJoinInterceptor = interceptor }

        join.cancel()
        runCurrent()
        assertFailsWith<CancellationException> { join.await() }
        verify { state.callJoinInterceptor = null }
        assertThat(installedInterceptor).isNull()

        connectGate.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `cancelled waiter interceptor is cleared when a later join syncs first`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(Success(mockJoinResponse))
        val connectGate = CompletableDeferred<Unit>()
        coEvery { mockSession.connectInternal() } coAnswers {
            connectGate.await()
            SfuConnectionResult.Success
        }
        coEvery { mockSession.connectInternal(any(), any()) } coAnswers {
            connectGate.await()
            SfuConnectionResult.Success
        }
        var installedInterceptor: CallJoinInterceptor? = null
        var installedProvider: (() -> CallJoinInterceptor?)? = null
        every { state.callJoinInterceptor = any() } answers {
            installedInterceptor = firstArg()
        }
        every { state.callJoinInterceptor } answers { installedInterceptor }
        every { state.callJoinInterceptorProvider = any() } answers {
            installedProvider = firstArg()
        }
        val coordinator = coordinator()
        val interceptor = mockk<CallJoinInterceptor>(relaxed = true)

        val first = async { coordinator.join(callJoinInterceptor = interceptor) }
        runCurrent()
        verify { state.callJoinInterceptor = interceptor }

        first.cancel()
        // The waiter job is cancelled, but finally has not run yet. A later bare join
        // that registers now must not leave the cancelled interceptor on CallState.
        val second = async(start = CoroutineStart.UNDISPATCHED) { coordinator.join() }
        runCurrent()
        assertFailsWith<CancellationException> { first.await() }

        val resolved = installedProvider?.invoke() ?: installedInterceptor
        assertThat(resolved).isNull()
        verify { state.callJoinInterceptor = null }

        second.cancel()
        runCurrent()
        connectGate.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `cancelled waiter interceptor is cleared before finally when Active reads it`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(Success(mockJoinResponse))
        val connectGate = CompletableDeferred<Unit>()
        coEvery { mockSession.connectInternal() } coAnswers {
            connectGate.await()
            SfuConnectionResult.Success
        }
        coEvery { mockSession.connectInternal(any(), any()) } coAnswers {
            connectGate.await()
            SfuConnectionResult.Success
        }
        var installedInterceptor: CallJoinInterceptor? = null
        var installedProvider: (() -> CallJoinInterceptor?)? = null
        every { state.callJoinInterceptor = any() } answers {
            installedInterceptor = firstArg()
        }
        every { state.callJoinInterceptor } answers { installedInterceptor }
        every { state.callJoinInterceptorProvider = any() } answers {
            installedProvider = firstArg()
        }
        val coordinator = coordinator()
        val interceptor = mockk<CallJoinInterceptor>(relaxed = true)

        val join = async { coordinator.join(callJoinInterceptor = interceptor) }
        runCurrent()
        verify { state.callJoinInterceptor = interceptor }

        join.cancel()
        // Active can resolve the interceptor after the waiter is cancelled and before
        // finally runs. The cancelled Activity interceptor must already be gone.
        val resolved = installedProvider?.invoke() ?: installedInterceptor
        assertThat(resolved).isNull()

        runCurrent()
        assertFailsWith<CancellationException> { join.await() }
        connectGate.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `cancelled waiter finally does not wipe a newer interceptor`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(Success(mockJoinResponse))
        val connectGate = CompletableDeferred<Unit>()
        coEvery { mockSession.connectInternal() } coAnswers {
            connectGate.await()
            SfuConnectionResult.Success
        }
        coEvery { mockSession.connectInternal(any(), any()) } coAnswers {
            connectGate.await()
            SfuConnectionResult.Success
        }
        var installedInterceptor: CallJoinInterceptor? = null
        var installedProvider: (() -> CallJoinInterceptor?)? = null
        every { state.callJoinInterceptor = any() } answers {
            installedInterceptor = firstArg()
        }
        every { state.callJoinInterceptor } answers { installedInterceptor }
        every { state.callJoinInterceptorProvider = any() } answers {
            installedProvider = firstArg()
        }
        val coordinator = coordinator()
        val firstInterceptor = mockk<CallJoinInterceptor>(relaxed = true)
        val secondInterceptor = mockk<CallJoinInterceptor>(relaxed = true)

        val first = async { coordinator.join(callJoinInterceptor = firstInterceptor) }
        runCurrent()
        first.cancel()
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            coordinator.join(callJoinInterceptor = secondInterceptor)
        }
        runCurrent()
        assertFailsWith<CancellationException> { first.await() }

        assertThat(installedInterceptor).isSameInstanceAs(secondInterceptor)
        val resolved = installedProvider?.invoke() ?: installedInterceptor
        assertThat(resolved).isSameInstanceAs(secondInterceptor)

        connectGate.complete(Unit)
        assertThat(second.await()).isInstanceOf(Success::class.java)
        advanceUntilIdle()
        assertThat(installedInterceptor).isSameInstanceAs(secondInterceptor)
    }

    @Test
    fun `cancelled waiter finally does not clear a shared interceptor instance`() = runTest(
        testDispatcher,
    ) {
        val callSettings = mockk<CallSettingsResponse>(relaxed = true)
        every { state.settings } returns MutableStateFlow(callSettings)
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        coEvery { mockSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success
        val ringGate = CompletableDeferred<Unit>()
        coEvery { apiClient.ring(any<RingCallRequest>()) } coAnswers {
            ringGate.await()
            Success(mockk<RingCallResponse>(relaxed = true))
        }
        var installedInterceptor: CallJoinInterceptor? = null
        var installedProvider: (() -> CallJoinInterceptor?)? = null
        every { state.callJoinInterceptor = any() } answers {
            installedInterceptor = firstArg()
        }
        every { state.callJoinInterceptor } answers { installedInterceptor }
        every { state.callJoinInterceptorProvider = any() } answers {
            installedProvider = firstArg()
        }
        val coordinator = coordinator()
        val interceptor = mockk<CallJoinInterceptor>(relaxed = true)

        val first = async {
            coordinator.joinAndRing(members = listOf("u1"), callJoinInterceptor = interceptor)
        }
        runCurrent()
        // The coalesced join returns while joinAndRing is still ringing, so the later
        // waiter is already removed before the older waiter is cancelled.
        assertThat(coordinator.join(callJoinInterceptor = interceptor))
            .isInstanceOf(Success::class.java)
        first.cancel()
        // Active can resolve after the older waiter is cancelled and before finally.
        // The completed coalesced join still owns the shared interceptor.
        val resolvedBeforeFinally = installedProvider?.invoke() ?: installedInterceptor
        assertThat(resolvedBeforeFinally).isSameInstanceAs(interceptor)
        runCurrent()
        assertFailsWith<CancellationException> { first.await() }

        assertThat(installedInterceptor).isSameInstanceAs(interceptor)
        val resolved = installedProvider?.invoke() ?: installedInterceptor
        assertThat(resolved).isSameInstanceAs(interceptor)

        ringGate.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `cancelled owner yields the earliest completed interceptor`() = runTest(testDispatcher) {
        val callSettings = mockk<CallSettingsResponse>(relaxed = true)
        every { state.settings } returns MutableStateFlow(callSettings)
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        coEvery { mockSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success
        val ringGate = CompletableDeferred<Unit>()
        coEvery { apiClient.ring(any<RingCallRequest>()) } coAnswers {
            ringGate.await()
            Success(mockk<RingCallResponse>(relaxed = true))
        }
        var installedInterceptor: CallJoinInterceptor? = null
        var installedProvider: (() -> CallJoinInterceptor?)? = null
        every { state.callJoinInterceptor = any() } answers {
            installedInterceptor = firstArg()
        }
        every { state.callJoinInterceptor } answers { installedInterceptor }
        every { state.callJoinInterceptorProvider = any() } answers {
            installedProvider = firstArg()
        }
        val coordinator = coordinator()
        val firstInterceptor = mockk<CallJoinInterceptor>(relaxed = true)
        val secondInterceptor = mockk<CallJoinInterceptor>(relaxed = true)
        val thirdInterceptor = mockk<CallJoinInterceptor>(relaxed = true)

        val first = async {
            coordinator.joinAndRing(
                members = listOf("u1"),
                callJoinInterceptor = firstInterceptor,
            )
        }
        runCurrent()
        assertThat(coordinator.join(callJoinInterceptor = secondInterceptor))
            .isInstanceOf(Success::class.java)
        assertThat(coordinator.join(callJoinInterceptor = thirdInterceptor))
            .isInstanceOf(Success::class.java)
        first.cancel()
        val resolvedBeforeFinally = installedProvider?.invoke() ?: installedInterceptor
        assertThat(resolvedBeforeFinally).isSameInstanceAs(secondInterceptor)
        runCurrent()
        assertFailsWith<CancellationException> { first.await() }

        assertThat(installedInterceptor).isSameInstanceAs(secondInterceptor)
        val resolved = installedProvider?.invoke() ?: installedInterceptor
        assertThat(resolved).isSameInstanceAs(secondInterceptor)

        ringGate.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `cancelled owner keeps an earlier completed interceptor over a later live waiter`() =
        runTest(testDispatcher) {
            val callSettings = mockk<CallSettingsResponse>(relaxed = true)
            every { state.settings } returns MutableStateFlow(callSettings)
            stubJoinCall(Success(mockJoinResponse))
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
            coEvery { mockSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success
            val ringGate = CompletableDeferred<Unit>()
            coEvery { apiClient.ring(any<RingCallRequest>()) } coAnswers {
                ringGate.await()
                Success(mockk<RingCallResponse>(relaxed = true))
            }
            var installedInterceptor: CallJoinInterceptor? = null
            var installedProvider: (() -> CallJoinInterceptor?)? = null
            every { state.callJoinInterceptor = any() } answers {
                installedInterceptor = firstArg()
            }
            every { state.callJoinInterceptor } answers { installedInterceptor }
            every { state.callJoinInterceptorProvider = any() } answers {
                installedProvider = firstArg()
            }
            val coordinator = coordinator()
            val firstInterceptor = mockk<CallJoinInterceptor>(relaxed = true)
            val secondInterceptor = mockk<CallJoinInterceptor>(relaxed = true)
            val thirdInterceptor = mockk<CallJoinInterceptor>(relaxed = true)

            val first = async {
                coordinator.joinAndRing(
                    members = listOf("u1"),
                    callJoinInterceptor = firstInterceptor,
                )
            }
            runCurrent()
            assertThat(coordinator.join(callJoinInterceptor = secondInterceptor))
                .isInstanceOf(Success::class.java)
            val laterRing = async {
                coordinator.joinAndRing(
                    members = listOf("u1"),
                    callJoinInterceptor = thirdInterceptor,
                )
            }
            runCurrent()
            first.cancel()
            val resolvedBeforeFinally = installedProvider?.invoke() ?: installedInterceptor
            assertThat(resolvedBeforeFinally).isSameInstanceAs(secondInterceptor)
            runCurrent()
            assertFailsWith<CancellationException> { first.await() }

            assertThat(installedInterceptor).isSameInstanceAs(secondInterceptor)
            val resolved = installedProvider?.invoke() ?: installedInterceptor
            assertThat(resolved).isSameInstanceAs(secondInterceptor)

            ringGate.complete(Unit)
            laterRing.await()
            advanceUntilIdle()
        }

    @Test
    fun `cancelled owner does not revive a completed interceptor from a previous attempt`() =
        runTest(testDispatcher) {
            stubJoinCall(Success(mockJoinResponse))
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
            coEvery { mockSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success
            var installedInterceptor: CallJoinInterceptor? = null
            var installedProvider: (() -> CallJoinInterceptor?)? = null
            every { state.callJoinInterceptor = any() } answers {
                installedInterceptor = firstArg()
            }
            every { state.callJoinInterceptor } answers { installedInterceptor }
            every { state.callJoinInterceptorProvider = any() } answers {
                installedProvider = firstArg()
            }
            val coordinator = coordinator()
            val previousInterceptor = mockk<CallJoinInterceptor>(relaxed = true)
            val ownerInterceptor = mockk<CallJoinInterceptor>(relaxed = true)
            val liveInterceptor = mockk<CallJoinInterceptor>(relaxed = true)

            assertThat(coordinator.join(callJoinInterceptor = previousInterceptor))
                .isInstanceOf(Success::class.java)

            sessionFlow.value = null
            val connectGate = CompletableDeferred<Unit>()
            coEvery { mockSession.connectInternal() } coAnswers {
                connectGate.await()
                SfuConnectionResult.Success
            }
            coEvery { mockSession.connectInternal(any(), any()) } coAnswers {
                connectGate.await()
                SfuConnectionResult.Success
            }

            val owner = async { coordinator.join(callJoinInterceptor = ownerInterceptor) }
            runCurrent()
            val live = async { coordinator.join(callJoinInterceptor = liveInterceptor) }
            runCurrent()
            owner.cancel()
            // Active can resolve after the owner is cancelled and before finally.
            // A completed waiter from the previous attempt must not win over live C.
            val resolvedBeforeFinally = installedProvider?.invoke() ?: installedInterceptor
            assertThat(resolvedBeforeFinally).isSameInstanceAs(liveInterceptor)
            runCurrent()
            assertFailsWith<CancellationException> { owner.await() }

            assertThat(installedInterceptor).isSameInstanceAs(liveInterceptor)
            val resolved = installedProvider?.invoke() ?: installedInterceptor
            assertThat(resolved).isSameInstanceAs(liveInterceptor)

            connectGate.complete(Unit)
            assertThat(live.await()).isInstanceOf(Success::class.java)
            advanceUntilIdle()
        }

    @Test
    fun `new join drops a previous completed interceptor while a cancelled waiter is still listed`() =
        runTest(testDispatcher) {
            stubJoinCall(Success(mockJoinResponse))
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
            coEvery { mockSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success
            var installedInterceptor: CallJoinInterceptor? = null
            var installedProvider: (() -> CallJoinInterceptor?)? = null
            every { state.callJoinInterceptor = any() } answers {
                installedInterceptor = firstArg()
            }
            every { state.callJoinInterceptor } answers { installedInterceptor }
            every { state.callJoinInterceptorProvider = any() } answers {
                installedProvider = firstArg()
            }
            val coordinator = coordinator()
            val cancelledInterceptor = mockk<CallJoinInterceptor>(relaxed = true)
            val completedInterceptor = mockk<CallJoinInterceptor>(relaxed = true)
            val nextInterceptor = mockk<CallJoinInterceptor>(relaxed = true)
            val delayed = ManualResumeDispatcher()

            val connectGate = CompletableDeferred<Unit>()
            coEvery { mockSession.connectInternal() } coAnswers {
                connectGate.await()
                SfuConnectionResult.Success
            }
            coEvery { mockSession.connectInternal(any(), any()) } coAnswers {
                connectGate.await()
                SfuConnectionResult.Success
            }

            val cancelled = async(delayed) {
                coordinator.join(callJoinInterceptor = cancelledInterceptor)
            }
            delayed.runAll()
            val completed = async {
                coordinator.join(callJoinInterceptor = completedInterceptor)
            }
            runCurrent()
            cancelled.cancel()
            connectGate.complete(Unit)
            assertThat(completed.await()).isInstanceOf(Success::class.java)
            // The cancelled waiter stays listed until its dispatcher resumes finally.
            try {
                val next = async(start = CoroutineStart.UNDISPATCHED) {
                    coordinator.join(callJoinInterceptor = nextInterceptor)
                }
                val resolved = installedProvider?.invoke() ?: installedInterceptor
                assertThat(resolved).isSameInstanceAs(nextInterceptor)
                assertThat(installedInterceptor).isSameInstanceAs(nextInterceptor)
                delayed.runAll()
                assertThat(next.await()).isInstanceOf(Success::class.java)
                assertFailsWith<CancellationException> { cancelled.await() }
            } finally {
                delayed.runAll()
            }
            advanceUntilIdle()
        }

    @Test
    fun `cancelled owner keeps a completed successor after the join attempt ends`() = runTest(
        testDispatcher,
    ) {
        val callSettings = mockk<CallSettingsResponse>(relaxed = true)
        every { state.settings } returns MutableStateFlow(callSettings)
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        coEvery { mockSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success
        val ringGate = CompletableDeferred<Unit>()
        coEvery { apiClient.ring(any<RingCallRequest>()) } coAnswers {
            ringGate.await()
            Success(mockk<RingCallResponse>(relaxed = true))
        }
        var installedInterceptor: CallJoinInterceptor? = null
        var installedProvider: (() -> CallJoinInterceptor?)? = null
        every { state.callJoinInterceptor = any() } answers {
            installedInterceptor = firstArg()
        }
        every { state.callJoinInterceptor } answers { installedInterceptor }
        every { state.callJoinInterceptorProvider = any() } answers {
            installedProvider = firstArg()
        }
        val coordinator = coordinator()
        val firstInterceptor = mockk<CallJoinInterceptor>(relaxed = true)
        val secondInterceptor = mockk<CallJoinInterceptor>(relaxed = true)

        val first = async {
            coordinator.joinAndRing(
                members = listOf("u1"),
                callJoinInterceptor = firstInterceptor,
            )
        }
        runCurrent()
        assertThat(coordinator.join(callJoinInterceptor = secondInterceptor))
            .isInstanceOf(Success::class.java)
        first.cancel()
        ringingStateFlow.value = RingingState.Outgoing()
        // Finish the ring and drain the scheduler so both flight keys are gone
        // before the cancelled owner transfers the completed successor.
        ringGate.complete(Unit)
        runCurrent()
        val resolvedAfterAttempt = installedProvider?.invoke() ?: installedInterceptor
        assertThat(resolvedAfterAttempt).isSameInstanceAs(secondInterceptor)
        advanceUntilIdle()
        assertFailsWith<CancellationException> { first.await() }

        assertThat(installedInterceptor).isSameInstanceAs(secondInterceptor)
        val resolved = installedProvider?.invoke() ?: installedInterceptor
        assertThat(resolved).isSameInstanceAs(secondInterceptor)
    }

    @Test
    fun `cancelled bare join does not clear a completed waiter's interceptor`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        coEvery { mockSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success
        val coordinator = coordinator()
        val interceptor = mockk<CallJoinInterceptor>(relaxed = true)

        assertThat(coordinator.join(callJoinInterceptor = interceptor))
            .isInstanceOf(Success::class.java)
        verify { state.callJoinInterceptor = interceptor }
        // Incoming ringing still needs the completed waiter until Active.
        ringingStateFlow.value = RingingState.Incoming()

        sessionFlow.value = null
        val connectGate = CompletableDeferred<Unit>()
        coEvery { mockSession.connectInternal() } coAnswers {
            connectGate.await()
            SfuConnectionResult.Success
        }
        coEvery { mockSession.connectInternal(any(), any()) } coAnswers {
            connectGate.await()
            SfuConnectionResult.Success
        }

        val bareJoin = async { coordinator.join() }
        runCurrent()
        bareJoin.cancel()
        runCurrent()
        assertFailsWith<CancellationException> { bareJoin.await() }
        verify(exactly = 0) { state.callJoinInterceptor = null }
        verify { state.callJoinInterceptor = interceptor }

        connectGate.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `later bare join does not revive a completed waiter's interceptor`() = runTest(
        testDispatcher,
    ) {
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        coEvery { mockSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success
        var installedInterceptor: CallJoinInterceptor? = null
        var installedProvider: (() -> CallJoinInterceptor?)? = null
        var interceptorInstalls = 0
        val coordinator = coordinator()
        val interceptor = mockk<CallJoinInterceptor>(relaxed = true)
        every { state.callJoinInterceptor = any() } answers {
            installedInterceptor = firstArg()
            if (firstArg<CallJoinInterceptor?>() === interceptor) {
                interceptorInstalls += 1
            }
        }
        every { state.callJoinInterceptor } answers { installedInterceptor }
        every { state.callJoinInterceptorProvider = any() } answers {
            installedProvider = firstArg()
        }

        assertThat(coordinator.join(callJoinInterceptor = interceptor))
            .isInstanceOf(Success::class.java)
        verify { state.callJoinInterceptor = interceptor }
        val installsAfterCompletedJoin = interceptorInstalls

        sessionFlow.value = null
        assertThat(coordinator.join()).isInstanceOf(Success::class.java)
        advanceUntilIdle()

        assertThat(interceptorInstalls).isEqualTo(installsAfterCompletedJoin)
        assertThat(installedProvider?.invoke()).isNull()
    }

    @Test
    fun `leave clears the join interceptor`() = runTest(testDispatcher) {
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        var installedInterceptor: CallJoinInterceptor? = null
        every { state.callJoinInterceptor = any() } answers {
            installedInterceptor = firstArg()
        }
        every { state.callJoinInterceptor } answers { installedInterceptor }
        val coordinator = coordinator()
        val interceptor = mockk<CallJoinInterceptor>(relaxed = true)

        assertThat(coordinator.join(callJoinInterceptor = interceptor))
            .isInstanceOf(Success::class.java)
        assertThat(installedInterceptor).isSameInstanceAs(interceptor)

        coordinator.clearJoinInterceptors()
        assertThat(installedInterceptor).isNull()
    }

    @Test
    fun `leave during ring returns Failure when the call scope is cancelled`() = runTest(
        testDispatcher,
    ) {
        val callSettings = mockk<CallSettingsResponse>(relaxed = true)
        every { state.settings } returns MutableStateFlow(callSettings)
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        val ringGate = CompletableDeferred<Unit>()
        coEvery { apiClient.ring(any<RingCallRequest>()) } coAnswers {
            ringGate.await()
            Success(mockk<RingCallResponse>(relaxed = true))
        }
        var leaveStarted = false
        every { lifecycle.hasLeaveStarted() } answers { leaveStarted }
        val callScope = CoroutineScope(testDispatcher + SupervisorJob())
        val coordinator = coordinator(scope = callScope)

        val ringJoin = async { coordinator.joinAndRing(members = listOf("u1")) }
        runCurrent()
        leaveStarted = true
        callScope.cancel()
        advanceUntilIdle()

        assertThat(ringJoin.await()).isInstanceOf(Failure::class.java)
        verify(exactly = 0) { callRegistry.registerOutgoingRing() }
        verify(exactly = 0) { media.updateMediaManagerFromSettings(any()) }
    }

    @Test
    fun `joinAndRing coalesced onto an in-flight join still rings members and registers outgoing call`() =
        runTest(testDispatcher) {
            val callSettings = mockk<CallSettingsResponse>(relaxed = true)
            every { state.settings } returns MutableStateFlow(callSettings)
            val joinGate = CompletableDeferred<Unit>()
            coEvery {
                apiClient.joinRequest(
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                )
            } coAnswers {
                joinGate.await()
                Success(mockJoinResponse)
            }
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
            coEvery { apiClient.ring(any<RingCallRequest>()) } returns
                Success(mockk<RingCallResponse>(relaxed = true))

            val subject = coordinator()
            val plainJoin = async { subject.join() }
            runCurrent()
            val ringJoin = async { subject.joinAndRing(members = listOf("u1")) }
            runCurrent()

            joinGate.complete(Unit)
            advanceUntilIdle()

            assertThat(plainJoin.await()).isInstanceOf(Success::class.java)
            assertThat(ringJoin.await()).isInstanceOf(Success::class.java)
            coVerify(exactly = 1) { apiClient.ring(any<RingCallRequest>()) }
            verify(exactly = 1) { callRegistry.registerOutgoingRing() }
            verify(exactly = 1) { media.updateMediaManagerFromSettings(callSettings) }
        }

    @Test
    fun `plain join coalesced onto an in-flight joinAndRing returns join success even when ring fails`() =
        runTest(testDispatcher) {
            val callSettings = mockk<CallSettingsResponse>(relaxed = true)
            every { state.settings } returns MutableStateFlow(callSettings)
            val joinGate = CompletableDeferred<Unit>()
            coEvery {
                apiClient.joinRequest(
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                )
            } coAnswers {
                joinGate.await()
                Success(mockJoinResponse)
            }
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
            coEvery { apiClient.ring(any<RingCallRequest>()) } returns
                Failure(Error.GenericError("ring failed"))

            val subject = coordinator()
            val ringJoin = async { subject.joinAndRing(members = listOf("u1")) }
            runCurrent()
            val plainJoin = async { subject.join() }
            runCurrent()

            joinGate.complete(Unit)
            advanceUntilIdle()

            assertThat(ringJoin.await()).isInstanceOf(Failure::class.java)
            assertThat(plainJoin.await()).isInstanceOf(Success::class.java)
            coVerify(exactly = 1) { apiClient.ring(any<RingCallRequest>()) }
        }

    @Test
    fun `join awaits outgoing Telecom registration before initializing media`() =
        runTest(testDispatcher) {
            val callSettings = mockk<CallSettingsResponse>(relaxed = true)
            every { state.settings } returns MutableStateFlow(callSettings)
            stubJoinCall(Success(mockJoinResponse))
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success

            val result = coordinator().join()
            advanceUntilIdle()

            assertThat(result).isInstanceOf(Success::class.java)
            assertThat(currentTime).isEqualTo(0L)
            coVerifyOrder {
                callRegistry.awaitOutgoingTelecomRegistration()
                media.updateMediaManagerFromSettings(callSettings)
            }
        }

    @Test
    fun `join skips media initialization when leave starts while awaiting Telecom`() =
        runTest(testDispatcher) {
            val callSettings = mockk<CallSettingsResponse>(relaxed = true)
            every { state.settings } returns MutableStateFlow(callSettings)
            stubJoinCall(Success(mockJoinResponse))
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
            var leaveStarted = false
            every { lifecycle.hasLeaveStarted() } answers { leaveStarted }
            coEvery { callRegistry.awaitOutgoingTelecomRegistration() } coAnswers {
                leaveStarted = true
            }

            coordinator().join()
            advanceUntilIdle()

            verify(exactly = 0) { media.updateMediaManagerFromSettings(any()) }
        }

    @Test
    fun `cancelled joinAndRing waiter still rings and initializes media for a coalesced join`() =
        runTest(testDispatcher) {
            val callSettings = mockk<CallSettingsResponse>(relaxed = true)
            every { state.settings } returns MutableStateFlow(callSettings)
            val joinGate = CompletableDeferred<Unit>()
            coEvery {
                apiClient.joinRequest(
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                )
            } coAnswers {
                joinGate.await()
                Success(mockJoinResponse)
            }
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
            coEvery { apiClient.ring(any<RingCallRequest>()) } returns
                Success(mockk<RingCallResponse>(relaxed = true))

            val subject = coordinator()
            val ringJoin = async { subject.joinAndRing(members = listOf("u1")) }
            runCurrent()
            val firstPlainJoin = async { subject.join() }
            runCurrent()

            // Cancelling the joinAndRing waiter must not abort the call-scoped flight.
            ringJoin.cancel()
            runCurrent()
            joinGate.complete(Unit)
            advanceUntilIdle()

            assertThat(firstPlainJoin.await()).isInstanceOf(Success::class.java)
            coVerify(exactly = 1) { apiClient.ring(any<RingCallRequest>()) }
            verify(exactly = 1) { callRegistry.registerOutgoingRing() }
            verify(exactly = 1) { media.updateMediaManagerFromSettings(callSettings) }
        }

    @Test
    fun `cancelling joinAndRing during ring does not initialize media before ring succeeds`() =
        runTest(testDispatcher) {
            val callSettings = mockk<CallSettingsResponse>(relaxed = true)
            every { state.settings } returns MutableStateFlow(callSettings)
            stubJoinCall(Success(mockJoinResponse))
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
            val ringGate = CompletableDeferred<Unit>()
            coEvery { apiClient.ring(any<RingCallRequest>()) } coAnswers {
                ringGate.await()
                Success(mockk<RingCallResponse>(relaxed = true))
            }

            val ringJoin = async { coordinator().joinAndRing(members = listOf("u1")) }
            runCurrent()
            ringJoin.cancel()
            advanceUntilIdle()

            verify(exactly = 0) { media.updateMediaManagerFromSettings(any()) }
        }

    @Test
    fun `cancelling joinAndRing after ring still initializes deferred media`() =
        runTest(testDispatcher) {
            val callSettings = mockk<CallSettingsResponse>(relaxed = true)
            every { state.settings } returns MutableStateFlow(callSettings)
            stubJoinCall(Success(mockJoinResponse))
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
            coEvery { apiClient.ring(any<RingCallRequest>()) } returns
                Success(mockk<RingCallResponse>(relaxed = true))
            val telecomGate = CompletableDeferred<Unit>()
            coEvery { callRegistry.awaitOutgoingTelecomRegistration() } coAnswers {
                telecomGate.await()
            }

            val ringJoin = async { coordinator().joinAndRing(members = listOf("u1")) }
            runCurrent()
            ringJoin.cancel()
            runCurrent()
            telecomGate.complete(Unit)
            advanceUntilIdle()

            verify(exactly = 1) { media.updateMediaManagerFromSettings(callSettings) }
        }

    @Test
    fun `live joinAndRing keeps media init until Telecom even if the shared progress flag is cleared`() =
        runTest(testDispatcher) {
            val callSettings = mockk<CallSettingsResponse>(relaxed = true)
            every { state.settings } returns MutableStateFlow(callSettings)
            stubJoinCall(Success(mockJoinResponse))
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
            coEvery { apiClient.ring(any<RingCallRequest>()) } returns
                Success(mockk<RingCallResponse>(relaxed = true))
            val telecomGate = CompletableDeferred<Unit>()
            coEvery { callRegistry.awaitOutgoingTelecomRegistration() } coAnswers {
                telecomGate.await()
            }

            val subject = coordinator()
            val ringJoin = async { subject.joinAndRing(members = listOf("u1")) }
            runCurrent()
            state.toggleJoinAndRingProgress(false)
            val plainJoin = async { subject.join() }
            runCurrent()

            verify(exactly = 0) { media.updateMediaManagerFromSettings(any()) }

            telecomGate.complete(Unit)
            advanceUntilIdle()

            assertThat(ringJoin.await()).isInstanceOf(Success::class.java)
            assertThat(plainJoin.await()).isInstanceOf(Success::class.java)
            verify(exactly = 1) { media.updateMediaManagerFromSettings(callSettings) }
            coVerify(exactly = 1) { callRegistry.awaitOutgoingTelecomRegistration() }
        }

    @Test
    fun `deferred media recovery still initializes after the recovery waiter is cancelled`() =
        runTest(testDispatcher) {
            val callSettings = mockk<CallSettingsResponse>(relaxed = true)
            every { state.settings } returns MutableStateFlow(callSettings)
            stubJoinCall(Success(mockJoinResponse))
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
            coEvery { apiClient.ring(any<RingCallRequest>()) } returns
                Success(mockk<RingCallResponse>(relaxed = true))
            val telecomGate = CompletableDeferred<Unit>()
            coEvery { callRegistry.awaitOutgoingTelecomRegistration() } coAnswers {
                telecomGate.await()
            }

            val subject = coordinator()
            val ringJoin = async { subject.joinAndRing(members = listOf("u1")) }
            runCurrent()
            ringJoin.cancel()
            runCurrent()
            val recoveryWaiter = async { subject.join() }
            runCurrent()
            recoveryWaiter.cancel()
            runCurrent()
            telecomGate.complete(Unit)
            advanceUntilIdle()

            verify(exactly = 1) { media.updateMediaManagerFromSettings(callSettings) }
        }

    @Test
    fun `leave during deferred media recovery skips media initialization`() =
        runTest(testDispatcher) {
            val callSettings = mockk<CallSettingsResponse>(relaxed = true)
            every { state.settings } returns MutableStateFlow(callSettings)
            stubJoinCall(Success(mockJoinResponse))
            coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
            coEvery { apiClient.ring(any<RingCallRequest>()) } returns
                Success(mockk<RingCallResponse>(relaxed = true))
            var leaveStarted = false
            every { lifecycle.hasLeaveStarted() } answers { leaveStarted }
            val telecomGate = CompletableDeferred<Unit>()
            coEvery { callRegistry.awaitOutgoingTelecomRegistration() } coAnswers {
                telecomGate.await()
            }

            val ringJoin = async { coordinator().joinAndRing(members = listOf("u1")) }
            runCurrent()
            ringJoin.cancel()
            runCurrent()
            leaveStarted = true
            telecomGate.complete(Unit)
            advanceUntilIdle()

            verify(exactly = 0) { media.updateMediaManagerFromSettings(any()) }
        }

    @Test
    fun `HLS playback joins without an SFU connection`() = runTest(testDispatcher) {
        stubHlsPlayback()

        val result = coordinator().join(enableHlsPlayback = true)
        advanceUntilIdle()

        assertThat((result as Success).value).isSameInstanceAs(playbackSession)
        assertThat(playbackTypeFlow.value).isEqualTo(PlaybackType.Hls(HLS_URL))
        assertThat(connectionFlow.value).isEqualTo(RealtimeConnection.Connected)
        assertThat(heldPlaybackSession).isSameInstanceAs(playbackSession)
        assertThat(hlsPlayerFlow.value).isSameInstanceAs(hlsPlayer)
        assertThat(sessionFlow.value).isNull()
        verify { callRegistry.markActive() }
        coVerify(exactly = 0) { mockSession.connectInternal() }
        verify(exactly = 0) { sessionMonitor.monitorSession(any()) }
        verify(exactly = 0) { media.updateMediaManagerFromSettings(any()) }
    }

    @Test
    fun `HLS playback starts stats reporting for the installed player`() = runTest(testDispatcher) {
        stubHlsPlayback()
        val reporter = mockk<HlsStatsReporter>(relaxed = true)
        var reportedPlayer: HlsPlayer? = null
        var reportedResponse: JoinCallResponse? = null

        coordinator(
            createHlsStatsReporter = { player, response ->
                reportedPlayer = player
                reportedResponse = response
                reporter
            },
        ).join(enableHlsPlayback = true)
        advanceUntilIdle()

        assertThat(reportedPlayer).isSameInstanceAs(hlsPlayer)
        assertThat(reportedResponse).isSameInstanceAs(mockJoinResponse)
        verify { sessionManager.hlsStatsReporter = reporter }

        playerListener!!.onPlaybackStateChanged(HlsPlaybackState.Playing)
        playerListener!!.onPlaybackError(HLS_PLAYBACK_ERROR)

        assertThat(hlsPlaybackStateFlow.value).isEqualTo(HlsPlaybackState.Playing)
        assertThat(hlsPlaybackErrorFlow.value).isEqualTo(HLS_PLAYBACK_ERROR)
        verify { reporter.onPlaybackStateChanged(HlsPlaybackState.Playing) }
        verify { reporter.onPlaybackError(HLS_ERROR) }
    }

    @Test
    fun `HLS playback publishes the player state with stats reporting off`() = runTest(
        testDispatcher,
    ) {
        stubHlsPlayback()

        coordinator(createHlsStatsReporter = { _, _ -> null }).join(enableHlsPlayback = true)
        advanceUntilIdle()
        assertThat(hlsPlaybackStateFlow.value).isNull()
        assertThat(heldPlaybackObserver).isNotNull()

        playerListener!!.onPlaybackStateChanged(HlsPlaybackState.Playing)
        assertThat(hlsPlaybackStateFlow.value).isEqualTo(HlsPlaybackState.Playing)

        playerListener!!.onPlaybackError(HLS_PLAYBACK_ERROR)
        assertThat(hlsPlaybackErrorFlow.value).isEqualTo(HLS_PLAYBACK_ERROR)

        playerListener!!.onPlaybackStateChanged(HlsPlaybackState.Playing)
        assertThat(hlsPlaybackErrorFlow.value).isNull()

        playerListener!!.onPlaybackStateChanged(HlsPlaybackState.Ended)
        assertThat(hlsPlaybackStateFlow.value).isEqualTo(HlsPlaybackState.Ended)
    }

    @Test
    fun `a player that rejects the listener still plays`() = runTest(testDispatcher) {
        stubHlsPlayback()
        every { hlsPlayer.setPlaybackListener(any()) } throws IllegalStateException("no listener")

        val result = coordinator().join(enableHlsPlayback = true)
        advanceUntilIdle()

        assertThat((result as Success).value).isSameInstanceAs(playbackSession)
        assertThat(playbackTypeFlow.value).isEqualTo(PlaybackType.Hls(HLS_URL))
        verify { callRegistry.markActive() }
    }

    @Test
    fun `leaving resets the HLS playback state and ignores later player callbacks`() = runTest(
        testDispatcher,
    ) {
        val sessions = useRealLifecycle()
        stubHlsPlayback()
        val reporter = mockk<HlsStatsReporter>(relaxed = true)

        coordinator(createHlsStatsReporter = { _, _ -> reporter }).join(enableHlsPlayback = true)
        advanceUntilIdle()
        val listener = playerListener!!
        listener.onPlaybackStateChanged(HlsPlaybackState.Ended)
        listener.onPlaybackError(HLS_PLAYBACK_ERROR)

        lifecycle.leave("user")
        advanceUntilIdle()

        assertThat(hlsPlaybackStateFlow.value).isNull()
        assertThat(hlsPlaybackErrorFlow.value).isNull()
        assertThat(sessions.hlsPlaybackObserver).isNull()
        verify { hlsPlayer.setPlaybackListener(null) }

        // A callback already posted to the main thread before the listener was cleared.
        listener.onPlaybackStateChanged(HlsPlaybackState.Playing)
        listener.onPlaybackError(HLS_PLAYBACK_ERROR)

        assertThat(hlsPlaybackStateFlow.value).isNull()
        assertThat(hlsPlaybackErrorFlow.value).isNull()
        verify(exactly = 1) { reporter.onPlaybackStateChanged(any()) }
        verify(exactly = 1) { reporter.onPlaybackError(any()) }
    }

    @Test
    fun `a restarted broadcast moves playback to the new playlist in a new stats session`() =
        runTest(testDispatcher) {
            stubHlsPlayback()
            var heldReporter: HlsStatsReporter? = null
            every { sessionManager.hlsStatsReporter } answers { heldReporter }
            every { sessionManager.hlsStatsReporter = any() } answers { heldReporter = firstArg() }
            val firstReporter = mockk<HlsStatsReporter>(relaxed = true)
            val restartedReporter = mockk<HlsStatsReporter>(relaxed = true)
            val restartedPlayer = mockk<HlsPlayer>(relaxed = true)
            val coordinator = coordinator(
                createHlsPlayer = { url ->
                    if (url == RESTARTED_HLS_URL) restartedPlayer else hlsPlayer
                },
                createHlsStatsReporter = { player, _ ->
                    if (player === restartedPlayer) restartedReporter else firstReporter
                },
            )
            coordinator.join(enableHlsPlayback = true)
            advanceUntilIdle()
            val firstObserver = heldPlaybackObserver!!

            coordinator.onHlsBroadcastingStarted(RESTARTED_HLS_URL)

            assertThat(hlsPlayerFlow.value).isSameInstanceAs(restartedPlayer)
            assertThat(playbackTypeFlow.value).isEqualTo(PlaybackType.Hls(RESTARTED_HLS_URL))
            verify { firstReporter.stop() }
            assertThat(heldReporter).isSameInstanceAs(restartedReporter)
            assertThat(heldPlaybackObserver).isNotSameInstanceAs(firstObserver)
            verify { restartedPlayer.setPlaybackListener(heldPlaybackObserver) }
            verify { hlsPlayer.setPlaybackListener(null) }
            verify { hlsPlayer.release() }

            // The old player's late callbacks no longer reach the call state.
            firstObserver.onPlaybackStateChanged(HlsPlaybackState.Ended)
            assertThat(hlsPlaybackStateFlow.value).isNotEqualTo(HlsPlaybackState.Ended)
        }

    @Test
    fun `a call muted before HLS playback starts every player it installs muted`() =
        runTest(testDispatcher) {
            stubHlsPlayback()
            every { sessionManager.hlsAudioEnabled } returns false
            val restartedPlayer = mockk<HlsPlayer>(relaxed = true)
            val coordinator = coordinator(
                createHlsPlayer = { url ->
                    if (url == RESTARTED_HLS_URL) restartedPlayer else hlsPlayer
                },
            )

            coordinator.join(enableHlsPlayback = true)
            advanceUntilIdle()
            coordinator.onHlsBroadcastingStarted(RESTARTED_HLS_URL)

            verify { hlsPlayer.setAudioEnabled(false) }
            verify { restartedPlayer.setAudioEnabled(false) }
        }

    @Test
    fun `a call paused before HLS playback starts every player it installs paused`() =
        runTest(testDispatcher) {
            stubHlsPlayback()
            every { sessionManager.hlsPaused } returns MutableStateFlow(true)
            val restartedPlayer = mockk<HlsPlayer>(relaxed = true)
            val coordinator = coordinator(
                createHlsPlayer = { url ->
                    if (url == RESTARTED_HLS_URL) restartedPlayer else hlsPlayer
                },
            )

            coordinator.join(enableHlsPlayback = true)
            advanceUntilIdle()
            coordinator.onHlsBroadcastingStarted(RESTARTED_HLS_URL)

            verify { hlsPlayer.setPaused(true) }
            verify { restartedPlayer.setPaused(true) }
        }

    @Test
    fun `a broadcast start for the current playlist keeps the player`() = runTest(testDispatcher) {
        stubHlsPlayback()
        var created = 0
        val coordinator = coordinator(createHlsPlayer = {
            created++
            hlsPlayer
        })
        coordinator.join(enableHlsPlayback = true)
        advanceUntilIdle()

        coordinator.onHlsBroadcastingStarted(HLS_URL)

        assertThat(created).isEqualTo(1)
        verify(exactly = 0) { hlsPlayer.release() }
    }

    @Test
    fun `a broadcast start without HLS playback does nothing`() = runTest(testDispatcher) {
        var created = 0

        coordinator(createHlsPlayer = {
            created++
            hlsPlayer
        })
            .onHlsBroadcastingStarted(RESTARTED_HLS_URL)

        assertThat(created).isEqualTo(0)
        assertThat(playbackTypeFlow.value).isEqualTo(PlaybackType.WebRtc)
    }

    @Test
    fun `stats reporting that fails to start does not fail the HLS join`() = runTest(
        testDispatcher,
    ) {
        stubHlsPlayback()
        val result = coordinator(
            createHlsStatsReporter = { _, _ -> throw IllegalStateException("no stats") },
        ).join(enableHlsPlayback = true)
        advanceUntilIdle()

        assertThat((result as Success).value).isSameInstanceAs(playbackSession)
        assertThat(playbackTypeFlow.value).isEqualTo(PlaybackType.Hls(HLS_URL))
        verify { sessionManager.hlsStatsReporter = null }
        verify { callRegistry.markActive() }
    }

    @Test
    fun `a WebRTC join does not start HLS stats reporting`() = runTest(testDispatcher) {
        stubJoinCall(Success(mockJoinResponse))
        coEvery { mockSession.connectInternal() } returns SfuConnectionResult.Success
        var created = false

        coordinator(createHlsStatsReporter = { _, _ -> null.also { created = true } }).join()
        advanceUntilIdle()

        assertThat(created).isFalse()
    }

    @Test
    fun `join after HLS playback returns the playback session`() = runTest(testDispatcher) {
        stubHlsPlayback()
        val coordinator = coordinator()

        coordinator.join(enableHlsPlayback = true)
        advanceUntilIdle()
        val second = coordinator.join(enableHlsPlayback = true)
        advanceUntilIdle()

        assertThat((second as Success).value).isSameInstanceAs(playbackSession)
        coVerify(exactly = 1) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `an unplayable playback grant fails the join`() = runTest(testDispatcher) {
        every { mockJoinResponse.playback } returns PlaybackResponse(
            playlistUrl = HLS_URL,
            reason = PlaybackResponse.Reason.Percentage,
            type = PlaybackResponse.Type.Unknown("dash"),
        )
        stubJoinCall(Success(mockJoinResponse))

        val result = coordinator().join(enableHlsPlayback = true)
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Failure::class.java)
        assertThat(connectionFlow.value).isInstanceOf(RealtimeConnection.Failed::class.java)
        assertThat(playbackTypeFlow.value).isEqualTo(PlaybackType.WebRtc)
        assertThat(heldPlaybackSession).isNull()
        assertThat(hlsPlayerFlow.value).isNull()
        verify(exactly = 0) { callRegistry.markActive() }
        coVerify(exactly = 0) { mockSession.connectInternal() }
    }

    @Test
    fun `a playback grant without an absolute https URL fails the join`() = runTest(
        testDispatcher,
    ) {
        val urls = listOf(
            "",
            "http://hls.example.com/playlist.m3u8",
            "/playlist.m3u8",
            "hls.example.com/playlist.m3u8",
            "ftp://hls.example.com/playlist.m3u8",
        )
        urls.forEach { url ->
            every { mockJoinResponse.playback } returns PlaybackResponse(
                playlistUrl = url,
                reason = PlaybackResponse.Reason.Percentage,
                type = PlaybackResponse.Type.Hls,
            )
            stubJoinCall(Success(mockJoinResponse))

            val result = coordinator().join(enableHlsPlayback = true)
            advanceUntilIdle()

            assertThat(result).isInstanceOf(Failure::class.java)
            assertThat(connectionFlow.value).isInstanceOf(RealtimeConnection.Failed::class.java)
            assertThat(playbackTypeFlow.value).isEqualTo(PlaybackType.WebRtc)
            assertThat(heldPlaybackSession).isNull()
            assertThat(hlsPlayerFlow.value).isNull()
        }
        verify(exactly = 0) { callRegistry.markActive() }
    }

    @Test
    fun `an HLS grant without a player factory fails the join`() = runTest(testDispatcher) {
        stubHlsPlayback()

        val result = coordinator(createHlsPlayer = null).join(enableHlsPlayback = true)
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Failure::class.java)
        assertThat(playbackTypeFlow.value).isEqualTo(PlaybackType.WebRtc)
        assertThat(heldPlaybackSession).isNull()
        verify(exactly = 0) { callRegistry.markActive() }
    }

    @Test
    fun `an HLS grant for a join that did not opt in fails the join`() = runTest(testDispatcher) {
        stubHlsPlayback()

        val result = coordinator().join()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Failure::class.java)
        assertThat(connectionFlow.value).isInstanceOf(RealtimeConnection.Failed::class.java)
        assertThat(playbackTypeFlow.value).isEqualTo(PlaybackType.WebRtc)
        assertThat(heldPlaybackSession).isNull()
        assertThat(hlsPlayerFlow.value).isNull()
        verify(exactly = 0) { callRegistry.markActive() }
        coVerify(exactly = 0) { mockSession.connectInternal() }
        verifyPlaybackCapabilities(null)
    }

    @Test
    fun `a player that cannot be created fails the HLS join without installing it`() = runTest(
        testDispatcher,
    ) {
        stubHlsPlayback()

        val result = coordinator(
            createHlsPlayer = { error("no player") },
        ).join(enableHlsPlayback = true)
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Failure::class.java)
        assertThat(playbackTypeFlow.value).isEqualTo(PlaybackType.WebRtc)
        assertThat(heldPlaybackSession).isNull()
        assertThat(hlsPlayerFlow.value).isNull()
        assertThat(connectionFlow.value).isInstanceOf(RealtimeConnection.Failed::class.java)
        verify { playbackSession.cleanup() }
        verify(exactly = 0) { callRegistry.markActive() }
    }

    @Test
    fun `an HLS grant that arrives after leave does not activate the call`() = runTest(
        testDispatcher,
    ) {
        val sessions = useRealLifecycle()
        stubHlsPlayback()
        var requests = 0
        coEvery {
            apiClient.joinRequest(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        } coAnswers {
            requests += 1
            if (requests == 1) lifecycle.leave("user")
            Success(mockJoinResponse)
        }

        val coordinator = coordinator()
        val first = coordinator.join(enableHlsPlayback = true)

        assertThat(first).isInstanceOf(Failure::class.java)
        assertThat(playbackTypeFlow.value).isEqualTo(PlaybackType.WebRtc)
        assertThat(sessions.playbackSession).isNull()
        assertThat(sessions.hlsPlayer.value).isNull()
        assertThat(connectionFlow.value).isEqualTo(RealtimeConnection.Disconnected)
        verify(exactly = 0) { callRegistry.markActive() }

        advanceUntilIdle()
        val second = coordinator.join(enableHlsPlayback = true)
        advanceUntilIdle()

        assertThat((second as Success).value).isSameInstanceAs(playbackSession)
        assertThat(playbackTypeFlow.value).isEqualTo(PlaybackType.Hls(HLS_URL))
        assertThat(sessions.hlsPlayer.value).isSameInstanceAs(hlsPlayer)
        assertThat(connectionFlow.value).isEqualTo(RealtimeConnection.Connected)
        verify(exactly = 1) { callRegistry.markActive() }
    }

    @Test
    fun `the call ending during HLS playback leaves the call`() = runTest(testDispatcher) {
        stubHlsPlayback()

        coordinator().join(enableHlsPlayback = true)
        advanceUntilIdle()
        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }

        callSessionFlow.value = callSession(endedAt = Instant.parse("2026-01-02T00:00:00Z"))
        advanceUntilIdle()

        verify(exactly = 1) {
            lifecycle.leave(
                match<CallLeaveReason> {
                    it is CallLeaveReason.Backend && it.cause == BackendCause.CALL_ENDED_EVENT
                },
            )
        }
        assertThat(heldPlaybackEndedJob!!.isCompleted).isTrue()
    }

    @Test
    fun `an end time already set at HLS join does not leave the call`() = runTest(
        testDispatcher,
    ) {
        val previousEnd = Instant.parse("2026-01-01T00:00:00Z")
        callSessionFlow.value = callSession(endedAt = previousEnd)
        stubHlsPlayback()

        coordinator().join(enableHlsPlayback = true)
        advanceUntilIdle()
        // A call update that writes the same end time again is not a new end.
        callSessionFlow.value = callSession()
        callSessionFlow.value = callSession(endedAt = previousEnd)
        advanceUntilIdle()

        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
        assertThat(heldPlaybackEndedJob!!.isActive).isTrue()
    }

    @Test
    fun `a live end time on the session does not by itself leave an HLS viewer`() = runTest(
        testDispatcher,
    ) {
        stubHlsPlayback()

        coordinator().join(enableHlsPlayback = true)
        advanceUntilIdle()
        callSessionFlow.value = callSession(
            liveEndedAt = Instant.parse("2026-01-02T00:00:00Z"),
        )
        advanceUntilIdle()

        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
        assertThat(heldPlaybackEndedJob!!.isActive).isTrue()
        assertThat(heldLiveEndedJob!!.isActive).isTrue()
    }

    @Test
    fun `returning to backstage leaves an HLS viewer without join-backstage`() = runTest(
        testDispatcher,
    ) {
        stubHlsPlayback()

        coordinator().join(enableHlsPlayback = true)
        advanceUntilIdle()
        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }

        backstageFlow.value = true
        advanceUntilIdle()

        verify(exactly = 1) {
            lifecycle.leave(
                match<CallLeaveReason> {
                    it is CallLeaveReason.Backend &&
                        it.cause == BackendCause.CALL_ENDED_EVENT &&
                        it.message == "live-ended-during-hls-playback"
                },
            )
        }
    }

    @Test
    fun `an HLS viewer with join-backstage stays when the call returns to backstage`() = runTest(
        testDispatcher,
    ) {
        stubHlsPlayback()
        capabilitiesFlow.value = listOf(OwnCapability.JoinBackstage)

        coordinator().join(enableHlsPlayback = true)
        advanceUntilIdle()
        backstageFlow.value = true
        advanceUntilIdle()
        backstageFlow.value = false
        backstageFlow.value = true
        advanceUntilIdle()

        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
        assertThat(heldLiveEndedJob!!.isActive).isTrue()
    }

    @Test
    fun `returning to backstage after leave has started does not leave again`() = runTest(
        testDispatcher,
    ) {
        stubHlsPlayback()

        coordinator().join(enableHlsPlayback = true)
        advanceUntilIdle()
        assertThat(heldLiveEndedJob!!.isActive).isTrue()
        every { lifecycle.hasLeaveStarted() } returns true

        backstageFlow.value = true
        advanceUntilIdle()

        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
    }

    @Test
    fun `joining an HLS call that is already backstage does not leave`() = runTest(
        testDispatcher,
    ) {
        stubHlsPlayback()
        backstageFlow.value = true

        coordinator().join(enableHlsPlayback = true)
        advanceUntilIdle()

        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
        assertThat(heldLiveEndedJob!!.isActive).isTrue()
    }

    @Test
    fun `leaving the call stops watching for the end of HLS playback`() = runTest(
        testDispatcher,
    ) {
        val sessions = useRealLifecycle()
        stubHlsPlayback()

        coordinator().join(enableHlsPlayback = true)
        advanceUntilIdle()
        val observer = sessions.playbackEndedJob!!
        val liveEnded = sessions.liveEndedJob!!
        assertThat(observer.isActive).isTrue()
        assertThat(liveEnded.isActive).isTrue()

        lifecycle.leave("user")
        advanceUntilIdle()

        assertThat(observer.isCancelled).isTrue()
        assertThat(liveEnded.isCancelled).isTrue()
        assertThat(sessions.playbackEndedJob).isNull()
        assertThat(sessions.liveEndedJob).isNull()
    }

    @Test
    fun `a leave while the join waits for the guest token is not reset by that join`() = runTest(
        testDispatcher,
    ) {
        val sessions = useRealLifecycle()
        stubHlsPlayback()
        val guestGate = CompletableDeferred<Unit>()
        every { clientImpl.guestUserJob } returns testScope.async { guestGate.await() }

        val join = async { coordinator().join(enableHlsPlayback = true) }
        runCurrent()
        lifecycle.leave("user")
        guestGate.complete(Unit)
        advanceUntilIdle()

        assertThat(join.await()).isInstanceOf(Failure::class.java)
        assertThat(lifecycle.hasLeaveStarted()).isTrue()
        assertThat(sessions.playbackSession).isNull()
        assertThat(sessions.hlsPlayer.value).isNull()
        assertThat(playbackTypeFlow.value).isEqualTo(PlaybackType.WebRtc)
        verify(exactly = 0) { callRegistry.markActive() }
    }

    private fun callSession(
        endedAt: Instant? = null,
        liveEndedAt: Instant? = null,
    ): CallSessionResponse = mockk(relaxed = true) {
        every { this@mockk.endedAt } returns endedAt
        every { this@mockk.liveEndedAt } returns liveEndedAt
    }

    /** Holds cancelled-waiter continuations until the test resumes them. */
    private class ManualResumeDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun runAll() {
            while (queue.isNotEmpty()) {
                queue.removeFirst().run()
            }
        }
    }
}
