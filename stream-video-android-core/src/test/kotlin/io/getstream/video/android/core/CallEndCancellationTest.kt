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
import io.getstream.result.Error
import io.getstream.result.Result
import io.getstream.video.android.core.internal.module.CoordinatorConnectionModule
import io.getstream.video.android.core.internal.network.NetworkStateProvider
import io.getstream.video.android.model.User
import io.mockk.MockKAnnotations
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.impl.annotations.RelaxedMockK
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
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
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
class CallEndCancellationTest {

    private val testDispatcher = StandardTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    @RelaxedMockK
    private lateinit var mockClientImpl: StreamVideoClient

    private lateinit var call: Call

    @Before
    fun setup() {
        MockKAnnotations.init(this, relaxUnitFun = true)
        StreamVideo.install(mockk(relaxed = true))

        val mockNetworkStateProvider = mockk<NetworkStateProvider>(relaxed = true)
        every { mockNetworkStateProvider.isConnected() } returns true
        val mockCoordinatorModule = mockk<CoordinatorConnectionModule>(relaxed = true)
        every { mockCoordinatorModule.networkStateProvider } returns mockNetworkStateProvider
        every { mockClientImpl.coordinatorConnectionModule } returns mockCoordinatorModule
        every { mockClientImpl.scope } returns testScope as CoroutineScope
        every { mockClientImpl.leaveAfterDisconnectSeconds } returns 120L
        every { mockClientImpl.apiKey } returns "test-api-key"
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
    fun `end still runs after the client scope is cancelled`() = runTest(testDispatcher) {
        val cancelledScope = CoroutineScope(SupervisorJob() + testDispatcher)
        cancelledScope.cancel()
        every { mockClientImpl.scope } returns cancelledScope

        call.end()

        coVerify(exactly = 1) { mockClientImpl.endCall("default", "test-call") }
    }

    @Test
    fun `cancelling the caller while endCall is suspended still ends and leaves`() =
        runTest(testDispatcher) {
            val endGate = CompletableDeferred<Unit>()
            coEvery { mockClientImpl.endCall(any(), any()) } coAnswers {
                endGate.await()
                Result.Success(Unit)
            }

            val ending = async { call.end() }
            runCurrent()
            ending.cancel()
            runCurrent()
            val cancelled = runCatching { ending.await() }.exceptionOrNull()
            assertThat(cancelled).isInstanceOf(CancellationException::class.java)
            endGate.complete(Unit)
            advanceUntilIdle()

            coVerify(exactly = 1) { mockClientImpl.endCall("default", "test-call") }
            assertThat(call.state.connection.value)
                .isEqualTo(RealtimeConnection.Disconnected)
        }

    @Test
    fun `client and caller cleanup while endCall is suspended still finishes end and leave`() =
        runTest(testDispatcher) {
            val clientDispatcher = PausedDispatcher()
            val clientJob = SupervisorJob()
            val clientScope = CoroutineScope(clientJob + clientDispatcher)
            every { mockClientImpl.scope } returns clientScope

            val firstEndGate = CompletableDeferred<Unit>()
            val retryEndGate = CompletableDeferred<Unit>()
            var endCalls = 0
            coEvery { mockClientImpl.endCall(any(), any()) } coAnswers {
                endCalls += 1
                when (endCalls) {
                    1 -> firstEndGate.await()
                    else -> retryEndGate.await()
                }
                Result.Success(Unit)
            }

            val ending = async { call.end() }
            runCurrent()
            clientJob.cancel()
            ending.cancel()
            clientDispatcher.runAll()
            retryEndGate.complete(Unit)
            clientDispatcher.runAll()
            advanceUntilIdle()

            assertThat(runCatching { ending.await() }.exceptionOrNull())
                .isInstanceOf(CancellationException::class.java)
            coVerify(exactly = 2) { mockClientImpl.endCall("default", "test-call") }
            assertThat(call.state.connection.value)
                .isEqualTo(RealtimeConnection.Disconnected)
        }

    @Test
    fun `client cleanup after caller cancel still ends the call`() = runTest(testDispatcher) {
        val endGate = CompletableDeferred<Unit>()
        var endCalls = 0
        coEvery { mockClientImpl.endCall(any(), any()) } coAnswers {
            endCalls += 1
            if (endCalls == 1) {
                try {
                    endGate.await()
                } catch (ce: CancellationException) {
                    // Model a cancellation-shaped failure; apiCall rethrows CancellationException.
                    return@coAnswers Result.Failure(Error.GenericError("end cancelled"))
                }
            }
            Result.Success(Unit)
        }

        val ending = async { call.end() }
        runCurrent()
        ending.cancel()
        runCurrent()
        testScope.cancel()
        runCurrent()
        endGate.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 2) { mockClientImpl.endCall("default", "test-call") }
        assertThat(call.state.connection.value)
            .isEqualTo(RealtimeConnection.Disconnected)
    }

    @Test
    fun `client cleanup while endCall is suspended leaves once and retries the end request`() =
        runTest(testDispatcher) {
            val clientJob = SupervisorJob()
            val clientScope = CoroutineScope(clientJob + testDispatcher)
            every { mockClientImpl.scope } returns clientScope

            val firstEndGate = CompletableDeferred<Unit>()
            val retryEndGate = CompletableDeferred<Unit>()
            var endCalls = 0
            coEvery { mockClientImpl.endCall(any(), any()) } coAnswers {
                endCalls += 1
                when (endCalls) {
                    1 -> {
                        try {
                            firstEndGate.await()
                        } catch (ce: CancellationException) {
                            return@coAnswers Result.Failure(Error.GenericError("end cancelled"))
                        }
                    }
                    else -> retryEndGate.await()
                }
                Result.Success(Unit)
            }

            val ending = async { call.end() }
            runCurrent()
            clientJob.cancel()
            runCurrent()
            retryEndGate.complete(Unit)
            advanceUntilIdle()

            val result = ending.await()
            coVerify(exactly = 2) { mockClientImpl.endCall("default", "test-call") }
            assertThat(result).isInstanceOf(Result.Success::class.java)
            assertThat(call.state.connection.value)
                .isEqualTo(RealtimeConnection.Disconnected)
        }

    private class PausedDispatcher : CoroutineDispatcher() {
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
