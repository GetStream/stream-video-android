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

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.ParcelUuid
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallEndpointCompat
import io.getstream.android.video.generated.models.VideoEvent
import io.getstream.video.android.core.audio.AudioSwitchDecorator
import io.getstream.video.android.core.notifications.internal.service.CallServiceConfig
import io.getstream.video.android.core.notifications.internal.service.CallServiceConfigRegistry
import io.getstream.video.android.core.notifications.internal.telecom.TelecomCallController
import io.getstream.video.android.core.notifications.internal.telecom.TelecomHelper
import io.getstream.video.android.core.notifications.internal.telecom.TelecomPermissions
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.JetpackTelecomRepository
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCall
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCallAction
import io.getstream.video.android.model.User
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
internal class OutgoingTelecomRegistrationTest {

    private val user = User(id = "caller")

    private val clientState = mockk<ClientState>(relaxed = true) {
        every { activeCall } returns MutableStateFlow(null)
        every { ringingCall } returns MutableStateFlow(null)
    }

    private val client = mockk<StreamVideoClient>(relaxed = true) {
        every { userId } returns this@OutgoingTelecomRegistrationTest.user.id
        every { state } returns clientState
    }

    private val call = mockk<Call>(relaxed = true) {
        every { type } returns "default"
        every { id } returns "outgoing-telecom-test"
        every { cid } returns "default:outgoing-telecom-test"
        every { events } returns MutableSharedFlow<VideoEvent>()
    }

    @Test
    fun `awaitOutgoingTelecomRegistration returns immediately without delay when no registration is pending`() =
        runTest {
            val callState = CallState(client, call, user, backgroundScope)

            val registered = callState.awaitOutgoingTelecomRegistration()

            assertFalse(registered)
            assertEquals(0L, currentTime)
        }

    @Test
    fun `awaitOutgoingTelecomRegistration waits for in-flight registration to succeed`() = runTest {
        val callState = CallState(client, call, user, backgroundScope)
        val pending = CompletableDeferred<Boolean>()
        callState.outgoingTelecomRegistration = pending

        val waiter = async { callState.awaitOutgoingTelecomRegistration(timeoutMs = 1_500L) }
        runCurrent()
        assertFalse(waiter.isCompleted)

        launch {
            delay(250L)
            pending.complete(true)
        }

        val registered = waiter.await()

        assertTrue(registered)
        assertEquals(250L, currentTime)
    }

    @Test
    fun `awaitOutgoingTelecomRegistration returns false promptly on registration failure`() =
        runTest {
            val callState = CallState(client, call, user, backgroundScope)
            val pending = CompletableDeferred<Boolean>()
            callState.outgoingTelecomRegistration = pending

            val waiter = async { callState.awaitOutgoingTelecomRegistration(timeoutMs = 1_500L) }
            runCurrent()
            pending.complete(false)

            val registered = waiter.await()

            assertFalse(registered)
            assertEquals(0L, currentTime)
        }

    @Test
    fun `awaitOutgoingTelecomRegistration bounds stalled registration by timeout and completes deferred`() =
        runTest {
            val callState = CallState(client, call, user, backgroundScope)
            val pending = CompletableDeferred<Boolean>()
            callState.outgoingTelecomRegistration = pending

            val firstResult = callState.awaitOutgoingTelecomRegistration(timeoutMs = 1_500L)

            assertFalse(firstResult)
            assertEquals(1_500L, currentTime)
            assertTrue(pending.isCompleted)
            assertFalse(pending.getCompleted())

            // A subsequent caller (e.g. join() after create(ring = true)) returns immediately.
            val secondResult = callState.awaitOutgoingTelecomRegistration(timeoutMs = 1_500L)

            assertFalse(secondResult)
            assertEquals(1_500L, currentTime)
        }

    @Test
    fun `cleanup completes pending outgoing Telecom registration with false and clears it`() =
        runTest {
            val callState = CallState(client, call, user, backgroundScope)
            val pending = CompletableDeferred<Boolean>()
            callState.outgoingTelecomRegistration = pending

            val waiter = async { callState.awaitOutgoingTelecomRegistration(timeoutMs = 1_500L) }
            runCurrent()

            callState.cleanup()

            assertFalse(waiter.await())
            assertTrue(pending.isCompleted)
            assertFalse(pending.getCompleted())
            assertNull(callState.outgoingTelecomRegistration)
        }

    @Test
    fun `TelecomCallController leaveCall cancels pending registration when call is not yet Registered`() {
        mockkConstructor(TelecomPermissions::class)
        mockkConstructor(TelecomHelper::class)
        try {
            val context = mockk<Context>(relaxed = true)
            every { anyConstructed<TelecomPermissions>().canUseTelecom(any(), context) } returns true
            every { anyConstructed<TelecomHelper>().canUseJetpackTelecom() } returns true

            val repository = mockk<JetpackTelecomRepository>(relaxed = true) {
                every { currentCall } returns MutableStateFlow<TelecomCall>(TelecomCall.None)
            }
            val configRegistry = mockk<CallServiceConfigRegistry>(relaxed = true)
            every { configRegistry.get(any()) } returns CallServiceConfig(enableTelecom = true)
            val mockClient = mockk<StreamVideoClient>(relaxed = true) {
                every { callServiceConfigRegistry } returns configRegistry
            }
            val callState = mockk<CallState>(relaxed = true) {
                every { jetpackTelecomRepository } returns repository
            }
            val mockCall = mockk<Call>(relaxed = true) {
                every { client } returns mockClient
                every { state } returns callState
                every { cid } returns "default:outgoing-pending"
            }

            TelecomCallController(context).leaveCall(mockCall)

            verify(exactly = 1) { repository.cancelPendingRegistration() }
        } finally {
            unmockkConstructor(TelecomPermissions::class)
            unmockkConstructor(TelecomHelper::class)
        }
    }

    @Test
    fun `outgoing Telecom settling before MicrophoneManager setup skips AudioSwitch completely`() =
        runTest {
            mockkConstructor(AudioSwitchDecorator::class)
            try {
                val callState = CallState(client, call, user, backgroundScope)
                val currentCall = MutableStateFlow<TelecomCall>(TelecomCall.None)
                val repository = mockk<JetpackTelecomRepository>(relaxed = true) {
                    every { this@mockk.currentCall } returns currentCall
                }
                callState.jetpackTelecomRepository = repository
                val pending = CompletableDeferred<Boolean>()
                callState.outgoingTelecomRegistration = pending

                val speaker = CallEndpointCompat(
                    "Speaker",
                    CallEndpointCompat.TYPE_SPEAKER,
                    ParcelUuid(UUID.fromString("22222222-2222-2222-2222-222222222222")),
                )
                val earpiece = CallEndpointCompat(
                    "Earpiece",
                    CallEndpointCompat.TYPE_EARPIECE,
                    ParcelUuid(UUID.fromString("33333333-3333-3333-3333-333333333333")),
                )
                val registered = TelecomCall.Registered(
                    id = ParcelUuid(UUID.randomUUID()),
                    callAttributes = CallAttributesCompat(
                        displayName = "Caller",
                        address = Uri.parse("stream:outgoing-telecom-test"),
                        direction = CallAttributesCompat.DIRECTION_OUTGOING,
                    ),
                    isActive = false,
                    isOnHold = false,
                    isMuted = false,
                    errorCode = null,
                    currentCallEndpoint = earpiece,
                    availableCallEndpoints = listOf(earpiece, speaker),
                    actionSource = Channel<TelecomCallAction>(Channel.UNLIMITED),
                )

                launch {
                    delay(100L)
                    currentCall.value = registered
                    pending.complete(true)
                }

                // Wait for outgoing Telecom registration, then run MicrophoneManager.setup().
                assertTrue(callState.awaitOutgoingTelecomRegistration(timeoutMs = 1_500L))

                val microphone = createMicrophone(scope = backgroundScope, callState = callState)
                microphone.setup()
                runCurrent()

                verify(exactly = 0) { anyConstructed<AudioSwitchDecorator>().start() }
                assertEquals("Earpiece", microphone.selectedDevice.value?.name)
                microphone.cleanup()
            } finally {
                unmockkConstructor(AudioSwitchDecorator::class)
            }
        }

    @Test
    fun `outgoing Telecom timeout falls back cleanly to AudioSwitch in MicrophoneManager setup`() =
        runTest {
            mockkConstructor(AudioSwitchDecorator::class)
            try {
                every { anyConstructed<AudioSwitchDecorator>().start() } returns Unit
                val callState = CallState(client, call, user, backgroundScope)
                val currentCall = MutableStateFlow<TelecomCall>(TelecomCall.None)
                val repository = mockk<JetpackTelecomRepository>(relaxed = true) {
                    every { this@mockk.currentCall } returns currentCall
                }
                callState.jetpackTelecomRepository = repository
                callState.outgoingTelecomRegistration = CompletableDeferred()

                assertFalse(callState.awaitOutgoingTelecomRegistration(timeoutMs = 1_500L))

                val microphone = createMicrophone(scope = backgroundScope, callState = callState)
                microphone.setup()
                runCurrent()

                verify(exactly = 1) { anyConstructed<AudioSwitchDecorator>().start() }
                microphone.cleanup()
            } finally {
                unmockkConstructor(AudioSwitchDecorator::class)
            }
        }

    @Test
    fun `failing telecomRepositoryListener does not skip later listeners or throw from setter`() =
        runTest {
            val callState = CallState(client, call, user, backgroundScope)
            val receivedBySecond = mutableListOf<JetpackTelecomRepository?>()
            callState.addTelecomRepositoryListener {
                throw IllegalStateException("listener failed")
            }
            callState.addTelecomRepositoryListener { repo ->
                receivedBySecond += repo
            }

            val repository = mockk<JetpackTelecomRepository>(relaxed = true) {
                every { currentCall } returns MutableStateFlow<TelecomCall>(TelecomCall.None)
            }

            callState.jetpackTelecomRepository = repository

            assertEquals(listOf<JetpackTelecomRepository?>(repository), receivedBySecond)
        }

    private fun createMicrophone(
        scope: CoroutineScope,
        callState: CallState,
    ): MicrophoneManager {
        val context = mockk<Context>(relaxed = true)
        val audioManager = mockk<AudioManager>(relaxed = true)
        every { context.getSystemService(any<String>()) } returns audioManager
        every { context.getSystemService(AudioManager::class.java) } returns audioManager
        every { context.getSystemServiceName(AudioManager::class.java) } returns Context.AUDIO_SERVICE

        val mockCall = mockk<Call>(relaxed = true) {
            every { state } returns callState
        }
        val speakerStatus = MutableStateFlow<DeviceStatus>(DeviceStatus.NotSelected)
        val speaker = mockk<SpeakerManager>(relaxed = true) {
            every { _status } returns speakerStatus
            every { isEnabled } answers {
                MutableStateFlow(speakerStatus.value is DeviceStatus.Enabled)
            }
        }
        val mediaManager = mockk<MediaManagerImpl>(relaxed = true) {
            every { this@mockk.context } returns context
            every { call } returns mockCall
            every { this@mockk.scope } returns scope
            every { this@mockk.speaker } returns speaker
        }

        return MicrophoneManager(
            mediaManager = mediaManager,
            audioUsage = AudioAttributes.USAGE_VOICE_COMMUNICATION,
            audioUsageProvider = { AudioAttributes.USAGE_VOICE_COMMUNICATION },
        )
    }
}
