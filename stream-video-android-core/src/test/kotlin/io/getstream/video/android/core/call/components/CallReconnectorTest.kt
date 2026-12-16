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
import io.getstream.android.video.generated.models.JoinCallResponse
import io.getstream.result.Error
import io.getstream.result.Result.Failure
import io.getstream.result.Result.Success
import io.getstream.video.android.core.BackendCause
import io.getstream.video.android.core.CallLeaveReason
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.RealtimeConnection
import io.getstream.video.android.core.SdkCause
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.analytics.call.CallAnalytics
import io.getstream.video.android.core.call.FastReconnectResult
import io.getstream.video.android.core.call.RtcSession
import io.getstream.video.android.core.call.SfuConnectFailureCause
import io.getstream.video.android.core.call.SfuConnectionResult
import io.getstream.video.android.core.call.connection.Publisher
import io.getstream.video.android.core.errors.VideoErrorCode
import io.getstream.video.android.core.model.PreferredVideoPublishOptions
import io.getstream.video.android.core.model.VideoCodec
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Before
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import stream.video.sfu.models.Codec
import stream.video.sfu.models.PublishOption
import stream.video.sfu.models.TrackType
import stream.video.sfu.models.WebsocketReconnectStrategy

/**
 * Tests the reconnect state-machine branches of [CallReconnector] that do not require a
 * live [RtcSession]: early exits, the DISCONNECT strategy, and the precondition guards
 * for REJOIN / MIGRATE. The happy-path reconnect flows are covered by the RTC tests.
 */
class CallReconnectorTest {

    private val testDispatcher = StandardTestDispatcher()

    private lateinit var clientImpl: StreamVideoClient
    private lateinit var state: CallState
    private lateinit var connectionFlow: MutableStateFlow<RealtimeConnection>
    private lateinit var sessionManager: CallSessionManager
    private lateinit var sessionMonitor: SessionMonitor
    private lateinit var lifecycle: CallLifecycleManager
    private lateinit var apiClient: CallApiClient
    private lateinit var callAnalytics: CallAnalytics
    private lateinit var sessionFactory: RtcSessionFactory

    @Before
    fun setup() {
        clientImpl = mockk(relaxed = true)
        state = mockk(relaxed = true)
        connectionFlow = MutableStateFlow(RealtimeConnection.Reconnecting)
        sessionMonitor = mockk(relaxed = true)
        lifecycle = mockk(relaxed = true)
        apiClient = mockk(relaxed = true)
        callAnalytics = mockk(relaxed = true)
        sessionFactory = mockk(relaxed = true)

        // A real session manager — it is a plain state holder, so the reconnector's writes
        // to the session and the reconnect bookkeeping behave exactly as in production.
        sessionManager = CallSessionManager().apply { reconnectDeadlineMillis = 60_000 }

        every { clientImpl.leaveAfterDisconnectSeconds } returns 120L

        every { lifecycle.isDestroyed } returns false
        every {
            clientImpl.coordinatorConnectionModule.networkStateProvider.isConnected()
        } returns true
        every { state.connection } returns connectionFlow
        every { state._connection } returns connectionFlow
    }

    private fun reconnector(
        preferredPublishOptions: () -> List<PublishOption> = { emptyList() },
    ) = CallReconnector(
        clientImpl = clientImpl,
        sessionManager = sessionManager,
        sessionFactory = sessionFactory,
        lifecycle = lifecycle,
        apiClient = apiClient,
        state = state,
        callAnalytics = callAnalytics,
        sessionMonitor = { sessionMonitor },
        type = "default",
        id = "call-id",
        preferredPublishOptions = preferredPublishOptions,
    )

    @Test
    fun `reconnect is skipped when the call is destroyed`() = runTest(testDispatcher) {
        every { lifecycle.isDestroyed } returns true

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
            "test",
        )
        advanceUntilIdle()

        // No leave / failure driven when we bail out immediately.
        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
    }

    @Test
    fun `reconnect is skipped when already disconnected`() = runTest(testDispatcher) {
        connectionFlow.value = RealtimeConnection.Disconnected

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
            "test",
        )
        advanceUntilIdle()

        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
    }

    @Test
    fun `disconnect strategy leaves the call`() = runTest(testDispatcher) {
        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_DISCONNECT,
            "server-disconnect",
        )
        advanceUntilIdle()

        verify { lifecycle.leave(any<CallLeaveReason>()) }
    }

    @Test
    fun `rejoin without a location gives up and leaves`() = runTest(testDispatcher) {
        sessionManager.location = null

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
            "rejoin",
        )
        advanceUntilIdle()

        assertThat(connectionFlow.value)
            .isInstanceOf(RealtimeConnection.ReconnectingFailed::class.java)
        verify { lifecycle.leave(any<CallLeaveReason>()) }
    }

    @Test
    fun `cancelActiveReconnect cancels an in-flight rejoin and frees the mutex without cancelling caller`() =
        runTest(testDispatcher) {
            val oldSession = mockk<RtcSession>(relaxed = true)
            val newSession = mockk<RtcSession>(relaxed = true)
            val joinResponse = mockk<JoinCallResponse>(relaxed = true)
            prepareRejoinOrMigrate(oldSession, newSession, joinResponse)
            val gate = CompletableDeferred<Unit>()
            var joinRequestCancelled = false
            coEvery {
                apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
            } coAnswers {
                try {
                    gate.await()
                } catch (ce: CancellationException) {
                    joinRequestCancelled = true
                    throw ce
                }
                Success(joinResponse)
            }

            val target = reconnector()
            var callerContinuedAfterReconnect = false
            val callerJob = launch {
                target.reconnect(
                    WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
                    "rejoin",
                )
                callerContinuedAfterReconnect = true
            }
            testScheduler.runCurrent()

            target.cancelActiveReconnect()
            testScheduler.runCurrent()

            assertThat(joinRequestCancelled).isTrue()
            assertThat(callerJob.isCancelled).isFalse()
            assertThat(callerContinuedAfterReconnect).isTrue()
            assertThat(sessionManager.session.value).isSameInstanceAs(oldSession)

            // A later reconnect can acquire the mutex and succeed.
            coEvery {
                apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
            } returns Success(joinResponse)
            coEvery { newSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success
            target.reconnect(
                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
                "rejoin-after-cancel",
            )
            advanceUntilIdle()
            assertThat(sessionManager.session.value).isSameInstanceAs(newSession)
        }

    @Test
    fun `fast reconnect without a session gives up and leaves`() = runTest(testDispatcher) {
        sessionManager.setActiveSession(null)

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
            "fast",
        )
        advanceUntilIdle()

        assertThat(connectionFlow.value)
            .isInstanceOf(RealtimeConnection.ReconnectingFailed::class.java)
    }

    @Test
    fun `strategy helpers forward to reconnect without throwing`() = runTest(testDispatcher) {
        val reconnector = reconnector()
        reconnector.fastReconnect("helper")
        reconnector.rejoin("helper")
        reconnector.migrate()
        advanceUntilIdle()
    }

    @Test
    fun `rejoin swaps in the new session and monitors it on success`() = runTest(testDispatcher) {
        val oldSession = mockk<RtcSession>(relaxed = true)
        val newSession = mockk<RtcSession>(relaxed = true)
        val joinResponse = mockk<JoinCallResponse>(relaxed = true)
        prepareRejoinOrMigrate(oldSession, newSession, joinResponse)
        coEvery { newSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
            "rejoin",
        )
        advanceUntilIdle()

        assertThat(sessionManager.session.value).isSameInstanceAs(newSession)
        verify { sessionMonitor.monitorSession(joinResponse) }
    }

    @Test
    fun `rejoin and migrate pass the preferred camera codec`() = runTest(testDispatcher) {
        val oldSession = mockk<RtcSession>(relaxed = true)
        val newSession = mockk<RtcSession>(relaxed = true)
        val joinResponse = mockk<JoinCallResponse>(relaxed = true)
        prepareRejoinOrMigrate(oldSession, newSession, joinResponse)
        coEvery { newSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success
        val option = PreferredVideoPublishOptions(codec = VideoCodec.VP8).toCameraPublishOption()!!
        val target = reconnector(preferredPublishOptions = { listOf(option) })

        target.reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
            "rejoin",
        )
        advanceUntilIdle()
        sessionManager.setActiveSession(oldSession)
        target.reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_MIGRATE,
            "migrate",
        )
        advanceUntilIdle()

        coVerify(exactly = 2) {
            newSession.connectInternal(
                any(),
                match { options -> options?.singleOrNull()?.codec?.name == "VP8" },
            )
        }
    }

    @Test
    fun `rejoin replaces only the camera option and keeps the other current options`() =
        runTest(testDispatcher) {
            val oldSession = mockk<RtcSession>(relaxed = true)
            val newSession = mockk<RtcSession>(relaxed = true)
            prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
            val screenShare = publishOption(TrackType.TRACK_TYPE_SCREEN_SHARE, "VP8")
            val audio = publishOption(TrackType.TRACK_TYPE_AUDIO, "opus")
            stubCurrentOptions(
                oldSession,
                listOf(publishOption(TrackType.TRACK_TYPE_VIDEO, "VP9"), screenShare, audio),
            )
            coEvery { newSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success
            val preferred = PreferredVideoPublishOptions(codec = VideoCodec.H264)
                .toCameraPublishOption()!!

            reconnector(preferredPublishOptions = { listOf(preferred) }).reconnect(
                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
                "rejoin",
            )
            advanceUntilIdle()

            coVerify(exactly = 1) {
                newSession.connectInternal(any(), listOf(screenShare, audio, preferred))
            }
        }

    @Test
    fun `migrate replaces only the camera option and keeps the other current options`() =
        runTest(testDispatcher) {
            val oldSession = mockk<RtcSession>(relaxed = true)
            val newSession = mockk<RtcSession>(relaxed = true)
            prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
            val screenShare = publishOption(TrackType.TRACK_TYPE_SCREEN_SHARE, "VP8")
            val audio = publishOption(TrackType.TRACK_TYPE_AUDIO, "opus")
            stubCurrentOptions(
                oldSession,
                listOf(publishOption(TrackType.TRACK_TYPE_VIDEO, "VP9"), screenShare, audio),
            )
            coEvery { newSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success
            val preferred = PreferredVideoPublishOptions(codec = VideoCodec.H264)
                .toCameraPublishOption()!!

            reconnector(preferredPublishOptions = { listOf(preferred) }).reconnect(
                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_MIGRATE,
                "migrate",
            )
            advanceUntilIdle()

            coVerify(exactly = 1) {
                newSession.connectInternal(any(), listOf(screenShare, audio, preferred))
            }
        }

    @Test
    fun `rejoin without a preference sends the current options unchanged`() =
        runTest(testDispatcher) {
            val oldSession = mockk<RtcSession>(relaxed = true)
            val newSession = mockk<RtcSession>(relaxed = true)
            prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
            val current = listOf(
                publishOption(TrackType.TRACK_TYPE_VIDEO, "VP9"),
                publishOption(TrackType.TRACK_TYPE_AUDIO, "opus"),
            )
            stubCurrentOptions(oldSession, current)
            coEvery { newSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success

            reconnector().reconnect(
                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
                "rejoin",
            )
            advanceUntilIdle()

            coVerify(exactly = 1) { newSession.connectInternal(any(), current) }
        }

    @Test
    fun `rejoin failures are retried until the attempts are exhausted`() = runTest(testDispatcher) {
        val oldSession = mockk<RtcSession>(relaxed = true)
        val newSession = mockk<RtcSession>(relaxed = true)
        val joinResponse = mockk<JoinCallResponse>(relaxed = true)
        prepareRejoinOrMigrate(oldSession, newSession, joinResponse)
        coEvery { newSession.connectInternal(any(), any()) } returns SfuConnectionResult.Failure(
            Exception("rejoin failed"),
            cause = io.getstream.video.android.core.call.SfuConnectFailureCause.RecoverableSocketFailure,
        )

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
            "rejoin",
        )
        advanceUntilIdle()

        verify { lifecycle.leave(any<CallLeaveReason>()) }
    }

    @Test
    fun `a rejoin refused as unrecoverable leaves without another join`() = runTest(
        testDispatcher,
    ) {
        val oldSession = mockk<RtcSession>(relaxed = true)
        val newSession = mockk<RtcSession>(relaxed = true)
        prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
        coEvery {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
        } returns refusedJoin("""{"code":17,"unrecoverable":true}""")

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
            "rejoin",
        )
        advanceUntilIdle()

        coVerify(exactly = 1) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
        }
        val joinAnalytics = callAnalytics.joinAnalytics
        assertThat(connectionFlow.value)
            .isInstanceOf(RealtimeConnection.ReconnectingFailed::class.java)
        verify(exactly = 1) {
            joinAnalytics.onJoinRequestPermanentError(any(), "SERVER_ERROR", any())
        }
        verify(exactly = 0) {
            joinAnalytics.onJoinRequestRetryExhausted(any(), any(), any())
        }
        verify(exactly = 1) {
            lifecycle.leave(
                match<CallLeaveReason> {
                    it is CallLeaveReason.Backend && it.cause == BackendCause.JOIN_UNRECOVERABLE
                },
            )
        }
        verify(
            exactly = 0,
        ) { sessionFactory.create(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a migrate refused as unrecoverable leaves without another join`() = runTest(
        testDispatcher,
    ) {
        val oldSession = mockk<RtcSession>(relaxed = true)
        val newSession = mockk<RtcSession>(relaxed = true)
        prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
        coEvery {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
        } returns refusedJoin("""{"code":17,"unrecoverable":true}""")

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_MIGRATE,
            "migrate",
        )
        advanceUntilIdle()

        val joinAnalytics = callAnalytics.joinAnalytics
        coVerify(exactly = 1) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertThat(connectionFlow.value)
            .isInstanceOf(RealtimeConnection.ReconnectingFailed::class.java)
        verify(exactly = 1) {
            joinAnalytics.onJoinRequestPermanentError(any(), "SERVER_ERROR", any())
        }
        verify(exactly = 0) {
            joinAnalytics.onJoinRequestRetryExhausted(any(), any(), any())
        }
        verify(exactly = 1) {
            lifecycle.leave(
                match<CallLeaveReason> {
                    it is CallLeaveReason.Backend && it.cause == BackendCause.JOIN_UNRECOVERABLE
                },
            )
        }
    }

    @Test
    fun `a refused rejoin without the unrecoverable flag is tried again`() = runTest(
        testDispatcher,
    ) {
        val oldSession = mockk<RtcSession>(relaxed = true)
        val newSession = mockk<RtcSession>(relaxed = true)
        val joinResponse = mockk<JoinCallResponse>(relaxed = true)
        prepareRejoinOrMigrate(oldSession, newSession, joinResponse)
        coEvery {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
        } returnsMany listOf(refusedJoin("""{"code":17}"""), Success(joinResponse))
        coEvery { newSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
            "rejoin",
        )
        advanceUntilIdle()

        coVerify(exactly = 2) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertThat(sessionManager.session.value).isSameInstanceAs(newSession)
        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
    }

    @Test
    fun `migrate swaps in the new session and finalizes the old one on success`() = runTest(
        testDispatcher,
    ) {
        val oldSession = mockk<RtcSession>(relaxed = true)
        val newSession = mockk<RtcSession>(relaxed = true)
        val joinResponse = mockk<JoinCallResponse>(relaxed = true)
        prepareRejoinOrMigrate(oldSession, newSession, joinResponse)
        coEvery { newSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_MIGRATE,
            "migrate",
        )
        advanceUntilIdle()

        assertThat(sessionManager.session.value).isSameInstanceAs(newSession)
        coVerify { oldSession.finalizeMigration() }
        verify { sessionMonitor.monitorSession(joinResponse) }
    }

    @Test
    fun `rejoin leaves the call once the rejoin budget is spent`() = runTest(testDispatcher) {
        val oldSession = mockk<RtcSession>(relaxed = true)
        val newSession = mockk<RtcSession>(relaxed = true)
        prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
        repeat(RejoinRateLimiter.MAX_ATTEMPTS) { sessionManager.rejoinRateLimiter.tryRegister() }

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
            "rejoin",
        )
        advanceUntilIdle()

        verify {
            lifecycle.leave(CallLeaveReason.SdkDriven(SdkCause.REJOIN_ATTEMPT_LIMIT_EXCEEDED))
        }
        coVerify(exactly = 0) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `migrate counts against the rejoin budget`() = runTest(testDispatcher) {
        val oldSession = mockk<RtcSession>(relaxed = true)
        val newSession = mockk<RtcSession>(relaxed = true)
        prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
        repeat(RejoinRateLimiter.MAX_ATTEMPTS) { sessionManager.rejoinRateLimiter.tryRegister() }

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_MIGRATE,
            "migrate",
        )
        advanceUntilIdle()

        verify {
            lifecycle.leave(CallLeaveReason.SdkDriven(SdkCause.REJOIN_ATTEMPT_LIMIT_EXCEEDED))
        }
        coVerify(exactly = 0) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `fast reconnect does not count against the rejoin budget`() = runTest(testDispatcher) {
        sessionManager.setActiveSession(null)
        repeat(RejoinRateLimiter.MAX_ATTEMPTS) { sessionManager.rejoinRateLimiter.tryRegister() }

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
            "fast",
        )
        advanceUntilIdle()

        verify(exactly = 0) {
            lifecycle.leave(CallLeaveReason.SdkDriven(SdkCause.REJOIN_ATTEMPT_LIMIT_EXCEEDED))
        }
    }

    @Test
    fun `a rejoin with budget left still issues a join request`() = runTest(testDispatcher) {
        val oldSession = mockk<RtcSession>(relaxed = true)
        val newSession = mockk<RtcSession>(relaxed = true)
        prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
        coEvery { newSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success
        repeat(RejoinRateLimiter.MAX_ATTEMPTS - 1) {
            sessionManager.rejoinRateLimiter.tryRegister()
        }

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
            "rejoin",
        )
        advanceUntilIdle()

        assertThat(sessionManager.session.value).isSameInstanceAs(newSession)
        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
    }

    @Test
    fun `reconnect is skipped during HLS playback`() = runTest(testDispatcher) {
        sessionManager.playbackSession = mockk(relaxed = true)

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
            "network",
        )
        advanceUntilIdle()

        coVerify(exactly = 0) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
        }
        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
        assertThat(connectionFlow.value).isEqualTo(RealtimeConnection.Reconnecting)
    }

    @Test
    fun `a fast failure that carries REJOIN escalates without another fast attempt`() = runTest(
        testDispatcher,
    ) {
        val oldSession = mockk<RtcSession>(relaxed = true)
        val newSession = mockk<RtcSession>(relaxed = true)
        val joinResponse = mockk<JoinCallResponse>(relaxed = true)
        prepareRejoinOrMigrate(oldSession, newSession, joinResponse)
        coEvery { oldSession.fastReconnect(any()) } returns FastReconnectResult.Failed(
            Exception("PARTICIPANT_NOT_FOUND"),
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
        )
        coEvery { newSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
            "thaw",
        )
        advanceUntilIdle()

        coVerify(exactly = 1) { oldSession.fastReconnect(any()) }
        coVerify(exactly = 1) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertThat(sessionManager.session.value).isSameInstanceAs(newSession)
        // The escalation skips the retry delay, so no virtual time passed.
        assertThat(testScheduler.currentTime).isEqualTo(0L)
    }

    @Test
    fun `a fast failure without a strategy still waits before the next attempt`() = runTest(
        testDispatcher,
    ) {
        val oldSession = mockk<RtcSession>(relaxed = true)
        val newSession = mockk<RtcSession>(relaxed = true)
        prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
        coEvery { oldSession.fastReconnect(any()) } returnsMany listOf(
            FastReconnectResult.Failed(Exception("socket dropped")),
            FastReconnectResult.Connected,
        )

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
            "network",
        )
        advanceUntilIdle()

        coVerify(exactly = 2) { oldSession.fastReconnect(any()) }
        assertThat(testScheduler.currentTime).isEqualTo(500L)
        coVerify(exactly = 0) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `a rejoin requested while the loop runs is applied on the next iteration`() = runTest(
        testDispatcher,
    ) {
        val oldSession = mockk<RtcSession>(relaxed = true)
        val newSession = mockk<RtcSession>(relaxed = true)
        prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
        val fastAttemptGate = CompletableDeferred<Unit>()
        coEvery { oldSession.fastReconnect(any()) } coAnswers {
            fastAttemptGate.await()
            FastReconnectResult.Failed(Exception("no subscriber offer"))
        }
        coEvery { newSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success
        val reconnector = reconnector()

        val loop = launch {
            reconnector.reconnect(
                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
                "thaw",
            )
        }
        runCurrent()
        // PARTICIPANT_NOT_FOUND on a publisher RPC arrives while the FAST attempt is in flight.
        reconnector.reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
            "PARTICIPANT_NOT_FOUND",
        )
        // A later FAST request must not downgrade the pending REJOIN.
        reconnector.reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
            "network",
        )
        fastAttemptGate.complete(Unit)
        advanceUntilIdle()
        loop.join()

        coVerify(exactly = 1) { oldSession.fastReconnect(any()) }
        coVerify(exactly = 1) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertThat(sessionManager.session.value).isSameInstanceAs(newSession)
    }

    @Test
    fun `a fast request while the loop runs does not become a rejoin`() = runTest(
        testDispatcher,
    ) {
        val oldSession = mockk<RtcSession>(relaxed = true)
        val newSession = mockk<RtcSession>(relaxed = true)
        prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
        val fastAttemptGate = CompletableDeferred<Unit>()
        coEvery { oldSession.fastReconnect(any()) } coAnswers {
            fastAttemptGate.await()
            FastReconnectResult.Failed(Exception("socket dropped"))
        }
        coEvery { newSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success
        val reconnector = reconnector()

        val loop = launch {
            reconnector.reconnect(
                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
                "thaw",
            )
        }
        runCurrent()
        reconnector.reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
            "network",
        )
        // The first attempt fails; the loop must retry FAST rather than rejoin.
        coEvery { oldSession.fastReconnect(any()) } returns FastReconnectResult.Connected
        fastAttemptGate.complete(Unit)
        advanceUntilIdle()
        loop.join()

        coVerify(exactly = 0) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `a pending rejoin does not outlive a cancelled loop`() = runTest(testDispatcher) {
        val oldSession = mockk<RtcSession>(relaxed = true)
        val newSession = mockk<RtcSession>(relaxed = true)
        prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
        val neverCompletes = CompletableDeferred<Unit>()
        coEvery { oldSession.fastReconnect(any()) } coAnswers {
            neverCompletes.await()
            FastReconnectResult.Connected
        }
        val reconnector = reconnector()

        val loop = launch {
            reconnector.reconnect(
                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
                "thaw",
            )
        }
        runCurrent()
        reconnector.reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
            "PARTICIPANT_NOT_FOUND",
        )
        loop.cancelAndJoin()

        // The mutex is free again and the stale REJOIN is gone: this FAST stays FAST.
        coEvery { oldSession.fastReconnect(any()) } returns FastReconnectResult.Connected
        reconnector.reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
            "network",
        )
        advanceUntilIdle()

        coVerify(exactly = 2) { oldSession.fastReconnect(any()) }
        coVerify(exactly = 0) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `three failed fast attempts escalate to rejoin before the sfu deadline`() = runTest(
        testDispatcher,
    ) {
        val oldSession = mockk<RtcSession>(relaxed = true)
        val newSession = mockk<RtcSession>(relaxed = true)
        prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
        coEvery { oldSession.fastReconnect(any()) } returns
            FastReconnectResult.Failed(Exception("socket dropped"))
        coEvery { newSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
            "network",
        )
        advanceUntilIdle()

        // The deadline is a minute away, so only the failure count can have escalated.
        coVerify(exactly = 3) { oldSession.fastReconnect(any()) }
        coVerify(exactly = 1) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertThat(sessionManager.session.value).isSameInstanceAs(newSession)
    }

    @Test
    fun `rejoin failures do not count towards the fast attempt limit`() = runTest(
        testDispatcher,
    ) {
        val oldSession = mockk<RtcSession>(relaxed = true)
        val newSession = mockk<RtcSession>(relaxed = true)
        prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
        coEvery { newSession.connectInternal(any(), any()) } returnsMany listOf(
            SfuConnectionResult.Failure(
                Exception("one"),
                SfuConnectFailureCause.RecoverableSocketFailure,
            ),
            SfuConnectionResult.Failure(
                Exception("two"),
                SfuConnectFailureCause.RecoverableSocketFailure,
            ),
            SfuConnectionResult.Failure(
                Exception("three"),
                SfuConnectFailureCause.RecoverableSocketFailure,
            ),
            SfuConnectionResult.Success,
        )

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
            "rejoin",
        )
        advanceUntilIdle()

        // Four rejoins in a row: failed REJOINs never fall back to FAST or give up early.
        coVerify(exactly = 4) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) { oldSession.fastReconnect(any()) }
        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
    }

    @Test
    fun `an unrecoverable join on the rejoin after a fast failure gives up`() = runTest(
        testDispatcher,
    ) {
        val oldSession = mockk<RtcSession>(relaxed = true)
        val newSession = mockk<RtcSession>(relaxed = true)
        prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
        coEvery { oldSession.fastReconnect(any()) } returns FastReconnectResult.Failed(
            Exception("PARTICIPANT_NOT_FOUND"),
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
        )
        coEvery {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
        } returns refusedJoin("""{"code":17,"unrecoverable":true}""")

        reconnector().reconnect(
            WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
            "thaw",
        )
        advanceUntilIdle()

        coVerify(exactly = 1) { oldSession.fastReconnect(any()) }
        coVerify(exactly = 1) {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertThat(connectionFlow.value)
            .isInstanceOf(RealtimeConnection.ReconnectingFailed::class.java)
        verify { lifecycle.leave(any<CallLeaveReason>()) }
        verify(
            exactly = 0,
        ) { sessionFactory.create(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a fast request before the sfu accepted the join rejoins without a fast attempt`() =
        runTest(testDispatcher) {
            val oldSession = mockk<RtcSession>(relaxed = true)
            val newSession = mockk<RtcSession>(relaxed = true)
            prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
            every { oldSession.isAwaitingSfuJoin } returns true
            coEvery { newSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success

            reconnector().reconnect(
                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
                "SFU:socket dropped:WEBSOCKET_RECONNECT_STRATEGY_FAST",
            )
            advanceUntilIdle()

            coVerify(exactly = 0) { oldSession.prepareReconnect() }
            coVerify(exactly = 0) { oldSession.fastReconnect(any()) }
            coVerify(exactly = 1) {
                apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
            }
            assertThat(sessionManager.session.value).isSameInstanceAs(newSession)
            assertThat(testScheduler.currentTime).isEqualTo(0L)
        }

    @Test
    fun `a join response timeout before the sfu accepted the join rejoins`() =
        runTest(testDispatcher) {
            val oldSession = mockk<RtcSession>(relaxed = true)
            val newSession = mockk<RtcSession>(relaxed = true)
            prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
            every { oldSession.isAwaitingSfuJoin } returns true
            coEvery { newSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success

            // SfuSocket's join-response timeout always asks for FAST.
            reconnector().reconnect(
                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
                "SFU:${VideoErrorCode.SFU_JOIN_RESPONSE_TIMEOUT.description}:" +
                    "WEBSOCKET_RECONNECT_STRATEGY_FAST",
            )
            advanceUntilIdle()

            coVerify(exactly = 0) { oldSession.fastReconnect(any()) }
            coVerify(exactly = 1) {
                apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
            }
            assertThat(sessionManager.session.value).isSameInstanceAs(newSession)
        }

    @Test
    fun `an unspecified strategy before the sfu accepted the join also rejoins`() =
        runTest(testDispatcher) {
            val oldSession = mockk<RtcSession>(relaxed = true)
            val newSession = mockk<RtcSession>(relaxed = true)
            prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
            every { oldSession.isAwaitingSfuJoin } returns true
            coEvery { newSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success

            reconnector().reconnect(
                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_UNSPECIFIED,
                "SFU:socket dropped:WEBSOCKET_RECONNECT_STRATEGY_UNSPECIFIED",
            )
            advanceUntilIdle()

            coVerify(exactly = 0) { oldSession.fastReconnect(any()) }
            coVerify(exactly = 1) {
                apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
            }
        }

    @Test
    fun `a fast request after the sfu accepted the join still fast reconnects`() =
        runTest(testDispatcher) {
            val oldSession = mockk<RtcSession>(relaxed = true)
            val newSession = mockk<RtcSession>(relaxed = true)
            prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
            every { oldSession.isAwaitingSfuJoin } returns false
            coEvery { oldSession.fastReconnect(any()) } returns FastReconnectResult.Connected

            reconnector().reconnect(
                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
                "SFU:socket dropped:WEBSOCKET_RECONNECT_STRATEGY_FAST",
            )
            advanceUntilIdle()

            coVerify(exactly = 1) { oldSession.fastReconnect(any()) }
            coVerify(exactly = 0) {
                apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
            }
            assertThat(sessionManager.session.value).isSameInstanceAs(oldSession)
        }

    @Test
    fun `a reconnect after a pre-join rejoin fast reconnects the joined session`() =
        runTest(testDispatcher) {
            val oldSession = mockk<RtcSession>(relaxed = true)
            val newSession = mockk<RtcSession>(relaxed = true)
            prepareRejoinOrMigrate(oldSession, newSession, mockk(relaxed = true))
            every { oldSession.isAwaitingSfuJoin } returns true
            every { newSession.isAwaitingSfuJoin } returns false
            coEvery { newSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success
            coEvery { newSession.fastReconnect(any()) } returns FastReconnectResult.Connected
            val reconnector = reconnector()

            reconnector.reconnect(
                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
                "SFU:timeout",
            )
            advanceUntilIdle()
            reconnector.reconnect(
                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
                "network",
            )
            advanceUntilIdle()

            coVerify(exactly = 0) { oldSession.fastReconnect(any()) }
            coVerify(exactly = 1) { newSession.fastReconnect(any()) }
            coVerify(exactly = 1) {
                apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
            }
        }

    @Test
    fun `requests during a pre-join rejoin neither block nor outlive the loop`() =
        runTest(testDispatcher) {
            val oldSession = mockk<RtcSession>(relaxed = true)
            val newSession = mockk<RtcSession>(relaxed = true)
            val joinResponse = mockk<JoinCallResponse>(relaxed = true)
            prepareRejoinOrMigrate(oldSession, newSession, joinResponse)
            every { oldSession.isAwaitingSfuJoin } returns true
            every { newSession.isAwaitingSfuJoin } returns false
            val joinGate = CompletableDeferred<Unit>()
            coEvery {
                apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
            } coAnswers {
                joinGate.await()
                Success(joinResponse)
            }
            coEvery { newSession.connectInternal(any(), any()) } returns SfuConnectionResult.Success
            coEvery { newSession.fastReconnect(any()) } returns FastReconnectResult.Connected
            val reconnector = reconnector()

            val loop = launch {
                reconnector.reconnect(
                    WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
                    "SFU:timeout",
                )
            }
            runCurrent()
            reconnector.reconnect(
                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
                "PARTICIPANT_NOT_FOUND",
            )
            reconnector.reconnect(
                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
                "network",
            )
            joinGate.complete(Unit)
            advanceUntilIdle()
            loop.join()

            coVerify(exactly = 1) {
                apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
            }

            // The mutex is free and the pending REJOIN ended with the loop.
            reconnector.reconnect(
                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
                "network",
            )
            advanceUntilIdle()

            coVerify(exactly = 1) { newSession.fastReconnect(any()) }
            coVerify(exactly = 1) {
                apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
            }
        }

    private fun refusedJoin(body: String) = Failure(
        Error.ThrowableError(
            "Safe call failed with HTTP 403",
            HttpException(Response.error<Any>(403, body.toResponseBody())),
        ),
    )

    /**
     * Wires up the shared happy-path state a rejoin/migrate needs: a resolvable location,
     * an existing (old) session, a stubbed join request and an injected new session.
     */
    private fun publishOption(trackType: TrackType, codecName: String) =
        PublishOption(track_type = trackType, codec = Codec(name = codecName))

    private fun stubCurrentOptions(session: RtcSession, options: List<PublishOption>) {
        val publisher = mockk<Publisher>(relaxed = true)
        every { publisher.currentOptions() } returns options
        every { session.publisher } returns MutableStateFlow<Publisher?>(publisher)
    }

    private fun prepareRejoinOrMigrate(
        oldSession: RtcSession,
        newSession: RtcSession,
        joinResponse: JoinCallResponse,
    ) {
        sessionManager.location = "test-location"
        sessionManager.setActiveSession(oldSession)
        // The old session becomes the new one on every retry, so both need the same stubs.
        for (s in listOf(oldSession, newSession)) {
            every { s.currentSfuInfo() } returns Triple("prev-session", emptyList(), emptyList())
            every { s.publisher } returns MutableStateFlow<Publisher?>(null)
        }
        coEvery {
            apiClient.joinRequest(any(), any(), any(), any(), any(), any(), any(), any())
        } returns Success(joinResponse)
        every {
            sessionFactory.create(any(), any(), any(), any(), any(), any(), any())
        } returns newSession
    }
}
