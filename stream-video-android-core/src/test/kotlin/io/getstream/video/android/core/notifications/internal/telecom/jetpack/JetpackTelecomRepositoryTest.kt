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

package io.getstream.video.android.core.notifications.internal.telecom.jetpack

import android.net.Uri
import android.os.Build
import android.os.ParcelUuid
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallsManager
import io.getstream.video.android.core.notifications.internal.telecom.IncomingCallTelecomAction
import io.getstream.video.android.model.StreamCallId
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class JetpackTelecomRepositoryTest {

    private lateinit var callsManager: CallsManager
    private lateinit var repository: JetpackTelecomRepository

    @Before
    fun setup() {
        callsManager = mockk()
        repository = JetpackTelecomRepository(
            callsManager = callsManager,
            callId = StreamCallId("default", "call-id"),
            incomingCallTelecomAction = mockk<IncomingCallTelecomAction>(relaxed = true),
        )
    }

    @Test
    fun `registerCall invokes callback after Telecom enters call scope`() = runTest {
        val attributes = slot<CallAttributesCompat>()
        val callControlScope = mockk<CallControlScope>(relaxed = true) {
            every { coroutineContext } returns EmptyCoroutineContext
            every { getCallId() } returns ParcelUuid(UUID.randomUUID())
            every { currentCallEndpoint } returns emptyFlow()
            every { availableEndpoints } returns emptyFlow()
            every { isMuted } returns emptyFlow()
        }
        coEvery {
            callsManager.addCall(
                capture(attributes),
                any(),
                any(),
                any(),
                any(),
                any(),
            )
        } coAnswers {
            arg<CallControlScope.() -> Unit>(5).invoke(callControlScope)
        }
        var registeredStateSeen = false

        repository.registerCall(
            displayName = "Caller",
            address = Uri.parse("stream:call-id"),
            isIncoming = true,
            isVideoCall = true,
            onRegistered = {
                registeredStateSeen = repository.currentCall.value is TelecomCall.Registered
            },
            onException = { throw AssertionError("Unexpected registration failure", it) },
        )

        assertTrue(registeredStateSeen)
        assertEquals(CallAttributesCompat.DIRECTION_INCOMING, attributes.captured.direction)
        assertEquals(CallAttributesCompat.CALL_TYPE_VIDEO_CALL, attributes.captured.callType)
        assertTrue(repository.currentCall.value is TelecomCall.None)
    }

    @Test
    fun `registerCall buffers actions until collector starts`() = runTest {
        val callControlScope = mockk<CallControlScope>(relaxed = true) {
            every { coroutineContext } returns
                backgroundScope.coroutineContext + StandardTestDispatcher(testScheduler)
            every { getCallId() } returns ParcelUuid(UUID.randomUUID())
            every { currentCallEndpoint } returns emptyFlow()
            every { availableEndpoints } returns emptyFlow()
            every { isMuted } returns emptyFlow()
        }
        coEvery {
            callsManager.addCall(any(), any(), any(), any(), any(), any())
        } coAnswers {
            arg<CallControlScope.() -> Unit>(5).invoke(callControlScope)
        }
        val sendResults = mutableListOf<Boolean>()

        repository.registerCall(
            displayName = "Caller",
            address = Uri.parse("stream:call-id"),
            isIncoming = true,
            isVideoCall = false,
            onRegistered = {
                val registeredCall = repository.currentCall.value as TelecomCall.Registered
                sendResults += registeredCall.processAction(TelecomCallAction.ToggleMute(true))
                sendResults += registeredCall.processAction(TelecomCallAction.ToggleMute(false))
            },
            onException = { throw AssertionError("Unexpected registration failure", it) },
        )

        assertEquals(listOf(true, true), sendResults)
    }

    @Test
    fun `registerCall reports non-cancellation failures`() = runTest {
        val failure = IllegalStateException("Telecom rejected call")
        coEvery {
            callsManager.addCall(any(), any(), any(), any(), any(), any())
        } throws failure
        val onException = mockk<(Exception) -> Unit>(relaxed = true)

        repository.registerCall(
            "Caller",
            Uri.parse("stream:call-id"),
            true,
            false,
            onRegistered = { error("Registration must not succeed") },
            onException = onException,
        )

        verify { onException(failure) }
        assertTrue(repository.currentCall.value is TelecomCall.None)
    }

    @Test
    fun `registerCall rethrows coroutine cancellation without reporting failure`() = runTest {
        val cancellation = CancellationException("test cancelled")
        coEvery {
            callsManager.addCall(any(), any(), any(), any(), any(), any())
        } throws cancellation
        val onException = mockk<(Exception) -> Unit>(relaxed = true)

        assertFailsWith<CancellationException> {
            repository.registerCall(
                "Caller",
                Uri.parse("stream:call-id"),
                true,
                false,
                onRegistered = {},
                onException = onException,
            )
        }

        verify(exactly = 0) { onException(any()) }
    }

    @Test
    fun `cancelPendingRegistration before registerCall skips addCall and resets for next call`() =
        runTest {
            repository.beginPendingRegistration()
            repository.cancelPendingRegistration()
            var firstRegistered = false

            repository.registerCall(
                displayName = "Caller",
                address = Uri.parse("stream:call-id"),
                isIncoming = false,
                isVideoCall = true,
                onRegistered = { firstRegistered = true },
                onException = { throw AssertionError("Unexpected failure", it) },
            )

            assertFalse(firstRegistered)
            assertFalse(repository.isRegistered())
            coVerify(exactly = 0) {
                callsManager.addCall(any(), any(), any(), any(), any(), any())
            }

            // A subsequent registration on the same repository must not stay blocked.
            val scopeJob = Job()
            val callControlScope = mockk<CallControlScope>(relaxed = true) {
                every { coroutineContext } returns scopeJob + UnconfinedTestDispatcher(testScheduler)
                every { getCallId() } returns ParcelUuid(UUID.randomUUID())
                every { currentCallEndpoint } returns emptyFlow()
                every { availableEndpoints } returns emptyFlow()
                every { isMuted } returns emptyFlow()
            }
            coEvery {
                callsManager.addCall(any(), any(), any(), any(), any(), any())
            } coAnswers {
                arg<CallControlScope.() -> Unit>(5).invoke(callControlScope)
            }
            var secondRegistered = false

            repository.registerCall(
                displayName = "Caller",
                address = Uri.parse("stream:call-id"),
                isIncoming = true,
                isVideoCall = false,
                onRegistered = { secondRegistered = true },
                onException = { throw AssertionError("Unexpected failure", it) },
            )
            scopeJob.cancel()

            assertTrue(secondRegistered)
            coVerify(exactly = 1) {
                callsManager.addCall(any(), any(), any(), any(), any(), any())
            }
        }

    @Test
    fun `cancelPendingRegistration while idle does not block a subsequent registerCall`() =
        runTest {
            // Simulates leaveCall() on a reused, already-disconnected repository before a new ring.
            repository.cancelPendingRegistration()

            val scopeJob = Job()
            val callControlScope = mockk<CallControlScope>(relaxed = true) {
                every { coroutineContext } returns scopeJob + UnconfinedTestDispatcher(testScheduler)
                every { getCallId() } returns ParcelUuid(UUID.randomUUID())
                every { currentCallEndpoint } returns emptyFlow()
                every { availableEndpoints } returns emptyFlow()
                every { isMuted } returns emptyFlow()
            }
            coEvery {
                callsManager.addCall(any(), any(), any(), any(), any(), any())
            } coAnswers {
                arg<CallControlScope.() -> Unit>(5).invoke(callControlScope)
            }
            var registered = false

            repository.registerCall(
                displayName = "Caller",
                address = Uri.parse("stream:call-id"),
                isIncoming = true,
                isVideoCall = true,
                onRegistered = { registered = true },
                onException = { throw AssertionError("Unexpected failure", it) },
            )
            scopeJob.cancel()

            assertTrue(registered)
            coVerify(exactly = 1) {
                callsManager.addCall(any(), any(), any(), any(), any(), any())
            }
        }

    @Test
    fun `cancelPendingRegistration while addCall is in flight disconnects without publishing Registered`() =
        runTest {
            val scopeJob = Job()
            val callControlScope = mockk<CallControlScope>(relaxed = true) {
                every { coroutineContext } returns scopeJob + UnconfinedTestDispatcher(testScheduler)
                every { getCallId() } returns ParcelUuid(UUID.randomUUID())
                every { currentCallEndpoint } returns emptyFlow()
                every { availableEndpoints } returns emptyFlow()
                every { isMuted } returns emptyFlow()
            }
            coEvery {
                callsManager.addCall(any(), any(), any(), any(), any(), any())
            } coAnswers {
                // Leave happens after addCall started, before CallControlScope enters.
                repository.cancelPendingRegistration()
                arg<CallControlScope.() -> Unit>(5).invoke(callControlScope)
            }
            var registered = false

            repository.registerCall(
                displayName = "Caller",
                address = Uri.parse("stream:call-id"),
                isIncoming = false,
                isVideoCall = true,
                onRegistered = { registered = true },
                onException = { throw AssertionError("Unexpected failure", it) },
            )
            scopeJob.cancel()

            assertFalse(registered)
            assertFalse(repository.isRegistered())
            coVerify(exactly = 1) { callControlScope.disconnect(any()) }

            // Next registration on the same repository succeeds once the cancelled call cleaned up.
            val nextScopeJob = Job()
            val nextControlScope = mockk<CallControlScope>(relaxed = true) {
                every { coroutineContext } returns nextScopeJob + UnconfinedTestDispatcher(testScheduler)
                every { getCallId() } returns ParcelUuid(UUID.randomUUID())
                every { currentCallEndpoint } returns emptyFlow()
                every { availableEndpoints } returns emptyFlow()
                every { isMuted } returns emptyFlow()
            }
            coEvery {
                callsManager.addCall(any(), any(), any(), any(), any(), any())
            } coAnswers {
                arg<CallControlScope.() -> Unit>(5).invoke(nextControlScope)
            }
            var nextRegistered = false

            repository.registerCall(
                displayName = "Caller",
                address = Uri.parse("stream:call-id"),
                isIncoming = true,
                isVideoCall = true,
                onRegistered = { nextRegistered = true },
                onException = { throw AssertionError("Unexpected failure", it) },
            )
            nextScopeJob.cancel()

            assertTrue(nextRegistered)
        }

    @Test
    fun `cancelPendingRegistration after registration dispatches Disconnect`() = runTest {
        val scopeJob = Job()
        val callControlScope = mockk<CallControlScope>(relaxed = true) {
            every { coroutineContext } returns scopeJob + UnconfinedTestDispatcher(testScheduler)
            every { getCallId() } returns ParcelUuid(UUID.randomUUID())
            every { currentCallEndpoint } returns emptyFlow()
            every { availableEndpoints } returns emptyFlow()
            every { isMuted } returns emptyFlow()
        }
        coEvery {
            callsManager.addCall(any(), any(), any(), any(), any(), any())
        } coAnswers {
            arg<CallControlScope.() -> Unit>(5).invoke(callControlScope)
        }

        repository.registerCall(
            displayName = "Caller",
            address = Uri.parse("stream:call-id"),
            isIncoming = false,
            isVideoCall = false,
            onRegistered = {
                assertTrue(repository.isRegistered())
                repository.cancelPendingRegistration()
            },
            onException = { throw AssertionError("Unexpected failure", it) },
        )
        scopeJob.cancel()

        coVerify(exactly = 1) { callControlScope.disconnect(any()) }
    }

    @Test
    fun `registerCall resets pending registration state on failure so a subsequent registration succeeds`() =
        runTest {
            repository.beginPendingRegistration()
            assertTrue(repository.isRegistrationInFlight())

            val failure = IllegalStateException("Telecom rejected call")
            coEvery {
                callsManager.addCall(any(), any(), any(), any(), any(), any())
            } throws failure
            val capturedErrors = mutableListOf<Exception>()

            repository.registerCall(
                displayName = "Caller",
                address = Uri.parse("stream:call-id"),
                isIncoming = false,
                isVideoCall = true,
                onRegistered = { error("Registration must not succeed") },
                onException = { capturedErrors += it },
            )

            assertEquals(listOf<Exception>(failure), capturedErrors)
            assertFalse(repository.isRegistrationInFlight())
            assertTrue(repository.currentCall.value is TelecomCall.None)

            val scopeJob = Job()
            val callControlScope = mockk<CallControlScope>(relaxed = true) {
                every { coroutineContext } returns scopeJob + UnconfinedTestDispatcher(testScheduler)
                every { getCallId() } returns ParcelUuid(UUID.randomUUID())
                every { currentCallEndpoint } returns emptyFlow()
                every { availableEndpoints } returns emptyFlow()
                every { isMuted } returns emptyFlow()
            }
            coEvery {
                callsManager.addCall(any(), any(), any(), any(), any(), any())
            } coAnswers {
                arg<CallControlScope.() -> Unit>(5).invoke(callControlScope)
            }
            var secondRegistered = false

            repository.registerCall(
                displayName = "Caller",
                address = Uri.parse("stream:call-id"),
                isIncoming = false,
                isVideoCall = true,
                onRegistered = { secondRegistered = true },
                onException = { throw AssertionError("Unexpected failure", it) },
            )
            scopeJob.cancel()

            assertTrue(secondRegistered)
            assertFalse(repository.isRegistrationInFlight())
        }

    @Test
    fun `processCallActions catches action failure without aborting call or subsequent actions`() =
        runTest {
            val speakerId = ParcelUuid(UUID.fromString("22222222-2222-2222-2222-222222222222"))
            val speaker = CallEndpointCompat("Speaker", CallEndpointCompat.TYPE_SPEAKER, speakerId)
            val holdOpen = CompletableDeferred<Unit>()
            val scopeJob = Job()
            val callControlScope = mockk<CallControlScope>(relaxed = true) {
                every { coroutineContext } returns scopeJob + UnconfinedTestDispatcher(testScheduler)
                every { getCallId() } returns ParcelUuid(UUID.randomUUID())
                every { currentCallEndpoint } returns emptyFlow()
                every { availableEndpoints } returns flowOf(listOf(speaker))
                every { isMuted } returns emptyFlow()
            }
            coEvery { callControlScope.requestEndpointChange(speaker) } throws
                IllegalStateException("endpoint switch failed")

            var onExceptionCalled = false
            coEvery {
                callsManager.addCall(any(), any(), any(), any(), any(), any())
            } coAnswers {
                arg<CallControlScope.() -> Unit>(5).invoke(callControlScope)
                holdOpen.await()
            }

            val registrationJob = launch {
                repository.registerCall(
                    displayName = "Caller",
                    address = Uri.parse("stream:call-id"),
                    isIncoming = false,
                    isVideoCall = false,
                    onRegistered = {},
                    onException = { onExceptionCalled = true },
                )
            }
            testScheduler.runCurrent()

            val registered = repository.currentCall.value as TelecomCall.Registered
            registered.processAction(TelecomCallAction.SwitchAudioEndpoint(speakerId))
            testScheduler.runCurrent()

            // A failing endpoint switch must not abort the Telecom call or its action collector.
            assertFalse(onExceptionCalled)
            assertTrue(repository.isRegistered())
            assertFalse((repository.currentCall.value as TelecomCall.Registered).isMuted)

            // Subsequent actions on the same call still process normally.
            (repository.currentCall.value as TelecomCall.Registered)
                .processAction(TelecomCallAction.ToggleMute(true))
            testScheduler.runCurrent()

            assertTrue((repository.currentCall.value as TelecomCall.Registered).isMuted)

            holdOpen.complete(Unit)
            scopeJob.cancel()
            registrationJob.join()
        }
}
