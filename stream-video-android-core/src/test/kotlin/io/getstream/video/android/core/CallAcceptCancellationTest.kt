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

package io.getstream.video.android.core

import com.google.common.truth.Truth.assertThat
import io.getstream.android.video.api.generated.models.AcceptCallResponse
import io.getstream.result.Error
import io.getstream.result.Result
import io.getstream.video.android.core.analytics.reporting.ClientEventReporter
import io.getstream.video.android.core.call.RtcSession
import io.getstream.video.android.core.call.components.CallLifecycleManager
import io.getstream.video.android.core.call.components.CallSessionManager
import io.getstream.video.android.core.internal.module.CoordinatorConnectionModule
import io.getstream.video.android.core.internal.network.NetworkStateProvider
import io.getstream.video.android.core.notifications.internal.telecom.TelecomCallController
import io.getstream.video.android.model.User
import io.mockk.MockKAnnotations
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.impl.annotations.RelaxedMockK
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CallAcceptCancellationTest {

    private val testDispatcher = StandardTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    @RelaxedMockK
    private lateinit var mockClientImpl: StreamVideoClient

    private lateinit var eventReporter: ClientEventReporter
    private lateinit var call: Call

    @Before
    fun setup() {
        MockKAnnotations.init(this, relaxUnitFun = true)
        StreamVideo.install(mockk(relaxed = true))
        mockkConstructor(TelecomCallController::class)
        every { anyConstructed<TelecomCallController>().onAnswer(any()) } just Runs

        val mockNetworkStateProvider = mockk<NetworkStateProvider>(relaxed = true)
        every { mockNetworkStateProvider.isConnected() } returns true
        val mockCoordinatorModule = mockk<CoordinatorConnectionModule>(relaxed = true)
        every { mockCoordinatorModule.networkStateProvider } returns mockNetworkStateProvider
        every { mockClientImpl.coordinatorConnectionModule } returns mockCoordinatorModule
        every { mockClientImpl.scope } returns testScope as CoroutineScope
        every { mockClientImpl.leaveAfterDisconnectSeconds } returns 120L
        every { mockClientImpl.apiKey } returns "test-api-key"
        every { mockClientImpl.context } returns mockk(relaxed = true)
        eventReporter = mockk(relaxed = true)
        val clientState = mockk<ClientState>(relaxed = true)
        every { clientState.clientEventReporter } returns eventReporter
        every { mockClientImpl.state } returns clientState
        coEvery { mockClientImpl.endCall(any(), any()) } returns Result.Success(Unit)

        call = Call(
            client = mockClientImpl,
            type = "default",
            id = "test-call",
            user = User(id = "test-user", role = "user"),
        )
    }

    @After
    fun tearDown() {
        StreamVideo.removeClient()
        unmockkAll()
    }

    @Test
    fun `cancelling the caller does not abort accept`() = runTest(testDispatcher) {
        val acceptGate = CompletableDeferred<Unit>()
        coEvery { mockClientImpl.accept(any(), any(), any()) } coAnswers {
            acceptGate.await()
            Result.Success(mockk<AcceptCallResponse>(relaxed = true))
        }

        val accepting = async { call.accept() }
        runCurrent()
        accepting.cancel()
        runCurrent()
        acceptGate.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 1) { mockClientImpl.accept("default", "test-call", any()) }
        val replay = call.accept()
        assertThat(replay).isInstanceOf(Result.Success::class.java)
        coVerify(exactly = 1) { mockClientImpl.accept("default", "test-call", any()) }
    }

    @Test
    fun `concurrent acceptAndJoin shares one accept request`() = runTest(testDispatcher) {
        val acceptGate = CompletableDeferred<Unit>()
        coEvery { mockClientImpl.accept(any(), any(), any()) } coAnswers {
            acceptGate.await()
            Result.Success(mockk<AcceptCallResponse>(relaxed = true))
        }
        val first = async { call.acceptAndJoin() }
        val second = async { call.acceptAndJoin() }
        runCurrent()
        acceptGate.complete(Unit)
        advanceUntilIdle()

        assertThat(first.await()).isInstanceOf(Result.Failure::class.java)
        assertThat(second.await()).isInstanceOf(Result.Failure::class.java)
        coVerify(exactly = 1) { mockClientImpl.accept("default", "test-call", any()) }
    }

    @Test
    fun `acceptAndJoin skips join when accept fails`() = runTest(testDispatcher) {
        coEvery { mockClientImpl.accept(any(), any(), any()) } returns
            Result.Failure(Error.GenericError("accept failed"))

        val result = call.acceptAndJoin()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Result.Failure::class.java)
        verify(exactly = 0) { mockClientImpl.permissionCheck }
        verify(exactly = 0) { anyConstructed<TelecomCallController>().onAnswer(any()) }
    }

    @Test
    fun `acceptAndJoin skips Telecom answer when join fails`() = runTest(testDispatcher) {
        coEvery { mockClientImpl.accept(any(), any(), any()) } returns
            Result.Success(mockk<AcceptCallResponse>(relaxed = true))
        val result = call.acceptAndJoin()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Result.Failure::class.java)
        verify(atLeast = 1) { mockClientImpl.permissionCheck }
        verify(exactly = 0) { anyConstructed<TelecomCallController>().onAnswer(any()) }
    }

    @Test
    fun `cancelling the caller does not abort acceptAndJoin`() = runTest(testDispatcher) {
        val acceptGate = CompletableDeferred<Unit>()
        coEvery { mockClientImpl.accept(any(), any(), any()) } coAnswers {
            acceptGate.await()
            Result.Success(mockk<AcceptCallResponse>(relaxed = true))
        }
        val accepting = async { call.acceptAndJoin() }
        runCurrent()
        accepting.cancel()
        runCurrent()
        acceptGate.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 1) { mockClientImpl.accept("default", "test-call", any()) }
        verify(atLeast = 1) { mockClientImpl.permissionCheck }
        call.acceptAndJoin()
        advanceUntilIdle()
        coVerify(exactly = 1) { mockClientImpl.accept("default", "test-call", any()) }
    }

    @Test
    fun `acceptAndJoin after accept completes does not send a second accept`() = runTest(
        testDispatcher,
    ) {
        coEvery { mockClientImpl.accept(any(), any(), any()) } returns
            Result.Success(mockk<AcceptCallResponse>(relaxed = true))

        val first = call.acceptAndJoin()
        advanceUntilIdle()
        val second = call.acceptAndJoin()
        advanceUntilIdle()

        assertThat(first).isInstanceOf(Result.Failure::class.java)
        assertThat(second).isInstanceOf(Result.Failure::class.java)
        coVerify(exactly = 1) { mockClientImpl.accept("default", "test-call", any()) }
    }

    @Test
    fun `successful acceptAndJoin answers Telecom`() = runTest(testDispatcher) {
        coEvery { mockClientImpl.accept(any(), any(), any()) } returns
            Result.Success(mockk<AcceptCallResponse>(relaxed = true))
        val sessionManager = Call::class.java.getDeclaredField("sessionManager").apply {
            isAccessible = true
        }.get(call) as CallSessionManager
        sessionManager.setActiveSession(mockk<RtcSession>(relaxed = true))

        val result = call.acceptAndJoin()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Result.Success::class.java)
        verify(exactly = 1) { anyConstructed<TelecomCallController>().onAnswer(call) }

        val again = call.acceptAndJoin()
        advanceUntilIdle()
        assertThat(again).isInstanceOf(Result.Success::class.java)
        coVerify(exactly = 1) { mockClientImpl.accept("default", "test-call", any()) }
        verify(exactly = 1) { anyConstructed<TelecomCallController>().onAnswer(call) }
    }

    @Test
    fun `cleanup during accept returns failure to a still-active caller`() = runTest(
        testDispatcher,
    ) {
        val acceptGate = CompletableDeferred<Unit>()
        coEvery { mockClientImpl.accept(any(), any(), any()) } coAnswers {
            acceptGate.await()
            Result.Success(mockk<AcceptCallResponse>(relaxed = true))
        }

        val accepting = async { call.accept() }
        runCurrent()
        val supervisorJob = Call::class.java.getDeclaredField("supervisorJob").apply {
            isAccessible = true
        }.get(call) as Job
        supervisorJob.cancel()
        runCurrent()

        val result = accepting.await()
        assertThat(result).isInstanceOf(Result.Failure::class.java)
    }

    @Test
    fun `successful acceptAndJoin reports JoinInitiated once`() = runTest(testDispatcher) {
        coEvery { mockClientImpl.accept(any(), any(), any()) } returns
            Result.Success(mockk<AcceptCallResponse>(relaxed = true))
        val sessionManager = Call::class.java.getDeclaredField("sessionManager").apply {
            isAccessible = true
        }.get(call) as CallSessionManager
        sessionManager.setActiveSession(mockk<RtcSession>(relaxed = true))

        val result = call.acceptAndJoin()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Result.Success::class.java)
        verify(exactly = 1) {
            eventReporter.reportSdkMethodJoinInitiated(
                callId = "test-call",
                callType = "default",
                joinStageAttemptId = any(),
            )
        }
    }

    @Test
    fun `cancelling acceptAndJoin before join still reports JoinInitiated once`() =
        runTest(testDispatcher) {
            val acceptGate = CompletableDeferred<Unit>()
            coEvery { mockClientImpl.accept(any(), any(), any()) } coAnswers {
                acceptGate.await()
                Result.Success(mockk<AcceptCallResponse>(relaxed = true))
            }

            val accepting = async { call.acceptAndJoin() }
            runCurrent()
            accepting.cancel()
            runCurrent()
            acceptGate.complete(Unit)
            advanceUntilIdle()

            verify(exactly = 1) {
                eventReporter.reportSdkMethodJoinInitiated(
                    callId = "test-call",
                    callType = "default",
                    joinStageAttemptId = any(),
                )
            }
        }

    @Test
    fun `leave while accept flight is shared does not send a second accept`() = runTest(
        testDispatcher,
    ) {
        val acceptGate = CompletableDeferred<Unit>()
        coEvery { mockClientImpl.accept(any(), any(), any()) } coAnswers {
            acceptGate.await()
            Result.Success(mockk<AcceptCallResponse>(relaxed = true))
        }

        val first = async { call.accept() }
        runCurrent()
        val second = async { call.accept() }
        runCurrent()
        call.leave()
        acceptGate.complete(Unit)
        advanceUntilIdle()

        first.await()
        assertThat(second.await()).isInstanceOf(Result.Failure::class.java)
        coVerify(exactly = 1) { mockClientImpl.accept("default", "test-call", any()) }
    }

    @Test
    fun `leave before accept does not send the accept request`() = runTest(testDispatcher) {
        coEvery { mockClientImpl.accept(any(), any(), any()) } returns
            Result.Success(mockk<AcceptCallResponse>(relaxed = true))

        call.leave()
        val result = call.acceptAndJoin()
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Result.Failure::class.java)
        coVerify(exactly = 0) { mockClientImpl.accept("default", "test-call", any()) }
        verify(exactly = 0) { anyConstructed<TelecomCallController>().onAnswer(any()) }
    }

    @Test
    fun `leave during accept does not start join`() = runTest(testDispatcher) {
        val acceptGate = CompletableDeferred<Unit>()
        coEvery { mockClientImpl.accept(any(), any(), any()) } coAnswers {
            acceptGate.await()
            Result.Success(mockk<AcceptCallResponse>(relaxed = true))
        }

        val accepting = async { call.acceptAndJoin() }
        runCurrent()
        call.leave()
        acceptGate.complete(Unit)
        advanceUntilIdle()

        assertThat(accepting.await()).isInstanceOf(Result.Failure::class.java)
        verify(exactly = 0) { mockClientImpl.permissionCheck }
        verify(exactly = 0) { anyConstructed<TelecomCallController>().onAnswer(any()) }
    }

    @Test
    fun `retried acceptAndJoin after a failed join reports JoinInitiated again`() = runTest(
        testDispatcher,
    ) {
        coEvery { mockClientImpl.accept(any(), any(), any()) } returns
            Result.Success(mockk<AcceptCallResponse>(relaxed = true))

        val first = call.acceptAndJoin()
        advanceUntilIdle()
        val second = call.acceptAndJoin()
        advanceUntilIdle()

        assertThat(first).isInstanceOf(Result.Failure::class.java)
        assertThat(second).isInstanceOf(Result.Failure::class.java)
        verify(exactly = 2) {
            eventReporter.reportSdkMethodJoinInitiated(
                callId = "test-call",
                callType = "default",
                joinStageAttemptId = any(),
            )
        }
    }

    @Test
    fun `end clears the accept cache so a later accept sends a new request`() = runTest(
        testDispatcher,
    ) {
        coEvery { mockClientImpl.accept(any(), any(), any()) } returns
            Result.Success(mockk<AcceptCallResponse>(relaxed = true))

        call.accept()
        call.end()
        // A later join resets the leave guard; accept after leave is refused until then.
        val lifecycle = Call::class.java.getDeclaredField("lifecycle").apply {
            isAccessible = true
        }.get(call) as CallLifecycleManager
        lifecycle.resetLeaveGuard()
        call.accept()

        coVerify(exactly = 2) { mockClientImpl.accept("default", "test-call", any()) }
    }
}
