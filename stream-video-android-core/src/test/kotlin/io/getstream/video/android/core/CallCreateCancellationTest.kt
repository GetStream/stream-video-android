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
import io.getstream.android.video.api.generated.models.GetOrCreateCallResponse
import io.getstream.result.Result
import io.getstream.video.android.core.base.toResponse
import io.getstream.video.android.core.internal.module.CoordinatorConnectionModule
import io.getstream.video.android.core.internal.network.NetworkStateProvider
import io.getstream.video.android.core.utils.toResponse
import io.getstream.video.android.model.User
import io.mockk.MockKAnnotations
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.impl.annotations.RelaxedMockK
import io.mockk.mockk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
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
class CallCreateCancellationTest {

    private val testDispatcher = StandardTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    @RelaxedMockK
    private lateinit var mockClientImpl: StreamVideoClient

    private lateinit var mockStreamVideo: StreamVideo
    private lateinit var call: Call
    private lateinit var ringingCall: MutableStateFlow<Call?>
    private lateinit var clientState: ClientState

    @Before
    fun setup() {
        MockKAnnotations.init(this, relaxUnitFun = true)
        mockStreamVideo = mockk(relaxed = true)
        StreamVideo.install(mockStreamVideo)

        val mockNetworkStateProvider = mockk<NetworkStateProvider>(relaxed = true)
        every { mockNetworkStateProvider.isConnected() } returns true
        val mockCoordinatorModule = mockk<CoordinatorConnectionModule>(relaxed = true)
        every { mockCoordinatorModule.networkStateProvider } returns mockNetworkStateProvider
        every { mockClientImpl.coordinatorConnectionModule } returns mockCoordinatorModule
        every { mockClientImpl.scope } returns testScope as CoroutineScope
        every { mockClientImpl.leaveAfterDisconnectSeconds } returns 120L
        every { mockClientImpl.apiKey } returns "test-api-key"
        // A relaxed mock returns a polling config with zero delays, so an outgoing ring would
        // poll in a busy loop on a real dispatcher and outlive the test.
        every { mockClientImpl.ringStatePolling } returns null
        ringingCall = MutableStateFlow(null)
        val activeCall = MutableStateFlow<Call?>(null)
        clientState = mockk(relaxed = true)
        every { clientState._ringingCall } returns ringingCall
        every { clientState.ringingCall } returns ringingCall
        every { clientState.activeCall } returns activeCall
        every { clientState.addRingingCall(any(), any()) } answers {
            ringingCall.value = firstArg()
        }
        every { mockClientImpl.state } returns clientState
        every { mockClientImpl.userId } returns "test-user"

        call = Call(
            client = mockClientImpl,
            type = "default",
            id = "test-call",
            user = User(id = "test-user", role = "user"),
        )
    }

    private fun createResponse() = GetOrCreateCallResponse(
        created = false,
        duration = "1ms",
        members = emptyList(),
        ownCapabilities = emptyList(),
        call = call.toResponse(call.user.toResponse()),
        ringId = "ring-1",
    )

    @After
    fun tearDown() {
        StreamVideo.removeClient()
        unmockkAll()
    }

    @Test
    fun `create with ring updates state and registers outgoing ring`() = runTest(testDispatcher) {
        coEvery {
            mockClientImpl.getOrCreateCall(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        } returns Result.Success(createResponse())

        val result = call.create(ring = true)
        advanceUntilIdle()

        assertThat(result).isInstanceOf(Result.Success::class.java)
        assertThat(call.state.ringId()).isEqualTo("ring-1")
        assertThat(ringingCall.value).isSameInstanceAs(call)
        verify { clientState.addRingingCall(call, any()) }
    }

    @Test
    fun `cancelling the caller does not abort create`() = runTest(testDispatcher) {
        val createGate = CompletableDeferred<Unit>()
        coEvery {
            mockClientImpl.getOrCreateCall(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        } coAnswers {
            createGate.await()
            Result.Success(createResponse())
        }

        val creating = async { call.create(ring = true) }
        runCurrent()
        creating.cancel()
        runCurrent()
        createGate.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            mockClientImpl.getOrCreateCall(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        }
        // Pre-fix create aborted at the gate, so these post-response side effects never ran.
        assertThat(call.state.ringId()).isEqualTo("ring-1")
        assertThat(ringingCall.value).isSameInstanceAs(call)
        verify { clientState.addRingingCall(call, any()) }
    }

    @Test
    fun `cleanup during create returns failure to a still-active caller`() = runTest(
        testDispatcher,
    ) {
        val createGate = CompletableDeferred<Unit>()
        coEvery {
            mockClientImpl.getOrCreateCall(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        } coAnswers {
            createGate.await()
            Result.Success(createResponse())
        }

        val creating = async { call.create(ring = true) }
        runCurrent()
        val supervisorJob = Call::class.java.getDeclaredField("supervisorJob").apply {
            isAccessible = true
        }.get(call) as Job
        supervisorJob.cancel()
        runCurrent()

        val result = creating.await()
        assertThat(result).isInstanceOf(Result.Failure::class.java)
        createGate.complete(Unit)
        advanceUntilIdle()
        assertThat(call.state.ringId()).isNull()
        assertThat(ringingCall.value).isNull()
        verify(exactly = 0) { clientState.addRingingCall(any(), any()) }
    }

    @Test
    fun `leave during create does not restore ring id or re-register the ring`() = runTest(
        testDispatcher,
    ) {
        val createGate = CompletableDeferred<Unit>()
        coEvery {
            mockClientImpl.getOrCreateCall(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        } coAnswers {
            createGate.await()
            // Leave from the response path so cleanup cannot cancel the call job before the
            // create handler runs. leave() marks hasLeaveStarted immediately and queues cleanup.
            this@CallCreateCancellationTest.call.leave()
            Result.Success(createResponse())
        }

        val creating = async { call.create(ring = true) }
        runCurrent()
        createGate.complete(Unit)
        advanceUntilIdle()

        assertThat(creating.await()).isInstanceOf(Result.Failure::class.java)
        assertThat(call.state.ringId()).isNull()
        assertThat(ringingCall.value).isNull()
        verify(exactly = 0) { clientState.addRingingCall(any(), any()) }
    }
}
