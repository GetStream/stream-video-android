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
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.ParcelUuid
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallEndpointCompat
import io.getstream.android.video.api.generated.models.AudioSettingsResponse
import io.getstream.android.video.api.generated.models.CallSettingsResponse
import io.getstream.android.video.api.generated.models.OwnCapability
import io.getstream.video.android.core.audio.AudioHandler
import io.getstream.video.android.core.audio.AudioSwitchDecorator
import io.getstream.video.android.core.audio.StreamAudioDevice
import io.getstream.video.android.core.audio.UsbAudioInputDevice
import io.getstream.video.android.core.call.RtcSession
import io.getstream.video.android.core.call.connection.StreamPeerConnectionFactory
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.JetpackTelecomRepository
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCall
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCallAction
import io.getstream.webrtc.AudioTrack
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkConstructor
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import stream.video.sfu.models.AudioBitrateProfile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.O_MR1])
class MicrophoneManagerTest {

    private val audioUsageProvider = { AudioAttributes.USAGE_VOICE_COMMUNICATION }

    @Test
    fun `Ensure setup is called prior to any action onto the microphone manager`() = runTest {
        // Given
        val mediaManager = mockk<MediaManagerImpl>(relaxed = true)
        val actual = MicrophoneManager(mediaManager, audioUsageProvider)
        val context = mockk<Context>(relaxed = true)
        every { mediaManager.context } returns context
        every { context.getSystemService(any()) } returns mockk<AudioManager>(relaxed = true)

        val speakerManager = mockk<SpeakerManager>(relaxed = true)
        val isEnabledStateFlow = MutableStateFlow(true)
        val speakerStatus = MutableStateFlow<DeviceStatus>(DeviceStatus.NotSelected)
        every { speakerManager.isEnabled } returns isEnabledStateFlow
        every { speakerManager._status } returns speakerStatus
        every { mediaManager.speaker } returns speakerManager

        val screenShareManager = mockk<ScreenShareManager>(relaxed = true)
        val audioEnabledStateFlow = MutableStateFlow(false)
        every { screenShareManager.audioEnabled } returns audioEnabledStateFlow
        every { mediaManager.screenShare } returns screenShareManager

        val microphoneManager = spyk(actual)
        val slot = slot<() -> Unit>()
        every { microphoneManager.setup(any(), capture(slot)) } answers { slot.captured.invoke() }
        every {
            microphoneManager["ifAudioHandlerInitialized"](
                any<(AudioHandler) -> Unit>(),
            )
        } answers { true }

        val mockCallState = mockk<CallState>(relaxed = true)
        every { mediaManager.call.state } returns mockCallState
        every { mockCallState.jetpackTelecomRepository } returns null
        every { mockCallState.ownCapabilities.value } returns listOf(OwnCapability.SendAudio)

        // When
        microphoneManager.enable() // 1
        microphoneManager.select(null) // does not call setup
        microphoneManager.resume() // 2 (no prior pause, so enable is not invoked internally)
        microphoneManager.disable() // 3
        microphoneManager.pause() // 4, 5 (pause calls disable internally)
        microphoneManager.setEnabled(true) // 6
        microphoneManager.setEnabled(false) // 7

        // Then
        verify(exactly = 7) {
            // Setup will be called exactly 7 times
            microphoneManager.setup(any(), any())
        }
    }

    @Test
    fun `Don't crash when accessing audioHandler prior to setup`() {
        // Given
        val mediaManager = mockk<MediaManagerImpl>(relaxed = true)
        val actual =
            MicrophoneManager(
                mediaManager,
                audioUsageProvider = { AudioAttributes.USAGE_VOICE_COMMUNICATION },
            )
        val context = mockk<Context>(relaxed = true)
        val microphoneManager = spyk(actual)
        every { mediaManager.context } returns context
        every { context.getSystemService(any()) } returns mockk<AudioManager>(relaxed = true)

        // When
        microphoneManager.cleanup()

        // Then
        verify(exactly = 0) {
            // Setup was not called, but still there is no exception
            microphoneManager.setup()
        }
    }

    @Test
    fun `resume calls setup again after cleanup`() {
        val mediaManager = mockk<MediaManagerImpl>(relaxed = true)
        val context = mockk<Context>(relaxed = true)
        val microphoneManager =
            spyk(MicrophoneManager(mediaManager, audioUsageProvider))

        every { mediaManager.context } returns context
        every { context.getSystemService(any()) } returns mockk<AudioManager>(relaxed = true)
        every { microphoneManager.setup(any(), any()) } answers {
            secondArg<(() -> Unit)?>()?.invoke()
        }

        microphoneManager.setup()
        microphoneManager.cleanup()
        microphoneManager.resume()

        verifyOrder {
            microphoneManager.setup()
            microphoneManager.cleanup()
            microphoneManager.resume()
            microphoneManager.setup(any(), any())
        }
    }

    @Test
    fun `Resume will call enable only if prior status was DeviceStatus#enabled`() {
        // Given
        val mediaManager = mockk<MediaManagerImpl>(relaxed = true)
        val microphoneManager = MicrophoneManager(mediaManager, audioUsageProvider)
        val spyMicrophoneManager = spyk(microphoneManager)
        val mockContext = mockk<Context>(relaxed = true)
        val mockCallState = mockk<CallState>(relaxed = true)

        every { mediaManager.context } returns mockContext
        every { mockContext.getSystemService(any()) } returns mockk<AudioManager>(relaxed = true)
        every { mediaManager.call.state } returns mockCallState
        every { mockCallState.ownCapabilities.value } returns listOf(OwnCapability.SendAudio)

        val slot = slot<() -> Unit>()
        every { spyMicrophoneManager.setup(any(), capture(slot)) } answers { slot.captured.invoke() }

        // When
        spyMicrophoneManager.priorStatus = DeviceStatus.Enabled
        spyMicrophoneManager.resume() // Calls setup internally

        // Then
        verify(exactly = 1) {
            // Setup was called twice
            spyMicrophoneManager.enable()
        }
    }

    @Test
    fun `enable should update status and enable audio track`() {
        val audioTrack = mockk<AudioTrack>(relaxed = true)
        val microphoneManager = microphoneManagerWithImmediateSetup(audioTrack = audioTrack)

        microphoneManager.enable(fromUser = true)

        assertEquals(DeviceStatus.Enabled, microphoneManager.status.value)
        verify(exactly = 1) { audioTrack.trySetEnabled(true) }
    }

    @Test
    fun `disable should update status and disable audio track`() {
        val audioTrack = mockk<AudioTrack>(relaxed = true)
        val microphoneManager = microphoneManagerWithImmediateSetup(audioTrack = audioTrack)

        microphoneManager.disable(fromUser = true)

        assertEquals(DeviceStatus.Disabled, microphoneManager.status.value)
        verify(exactly = 1) { audioTrack.trySetEnabled(false) }
    }

    @Test
    fun `disableWithoutSetup updates status and disables existing track without running setup`() {
        val mediaManager = mockMediaManager()
        val microphoneManager =
            spyk(MicrophoneManager(mediaManager, audioUsageProvider))

        microphoneManager.disableWithoutSetup(fromUser = true)

        assertEquals(DeviceStatus.Disabled, microphoneManager.status.value)
        verify(exactly = 1) { mediaManager.disableAudioTrackIfCreated() }
        verify(exactly = 0) { microphoneManager.setup(any(), any()) }
    }

    @Test
    fun `stopAudioRouting stops telecom wait and is idempotent`() = runTest {
        val bluetoothEndpoint = mockTelecomEndpoint(
            type = CallEndpointCompat.TYPE_BLUETOOTH,
            identifier = ParcelUuid.fromString("77777777-7777-7777-7777-777777777777"),
            name = "Bluetooth",
        )
        val telecomCall = registeredTelecomCall(
            currentEndpoint = null,
            availableEndpoints = emptyList(),
        )
        val currentCall = MutableStateFlow<TelecomCall>(telecomCall)
        val mediaManager = mockMediaManagerWithTelecom(currentCall, this)
        val microphoneManager = MicrophoneManager(mediaManager, audioUsageProvider)

        microphoneManager.select(
            StreamAudioDevice.BluetoothHeadset(audioDeviceInfo = mockk<AudioDeviceInfo>()),
        )
        runCurrent()

        microphoneManager.stopAudioRouting()
        // Calling a second time must be a safe no-op.
        microphoneManager.stopAudioRouting()

        currentCall.value = telecomCall.copy(availableCallEndpoints = listOf(bluetoothEndpoint))
        runCurrent()

        assertNull(telecomCall.actionSource.tryReceive().getOrNull())
    }

    @Test
    fun `cleanup with releaseAudioRouting false cancels telecom wait without throwing`() = runTest {
        val bluetoothEndpoint = mockTelecomEndpoint(
            type = CallEndpointCompat.TYPE_BLUETOOTH,
            identifier = ParcelUuid.fromString("88888888-8888-8888-8888-888888888888"),
            name = "Bluetooth",
        )
        val telecomCall = registeredTelecomCall(
            currentEndpoint = null,
            availableEndpoints = emptyList(),
        )
        val currentCall = MutableStateFlow<TelecomCall>(telecomCall)
        val mediaManager = mockMediaManagerWithTelecom(currentCall, this)
        val microphoneManager = MicrophoneManager(mediaManager, audioUsageProvider)

        microphoneManager.select(
            StreamAudioDevice.BluetoothHeadset(audioDeviceInfo = mockk<AudioDeviceInfo>()),
        )
        runCurrent()

        microphoneManager.cleanup(releaseAudioRouting = false)

        currentCall.value = telecomCall.copy(availableCallEndpoints = listOf(bluetoothEndpoint))
        runCurrent()

        assertNull(telecomCall.actionSource.tryReceive().getOrNull())
    }

    @Test
    fun `stopAudioRouting stops audio handler once and allows setup to start a new handler later`() {
        mockkConstructor(AudioSwitchDecorator::class)
        try {
            every { anyConstructed<AudioSwitchDecorator>().start() } returns Unit
            every { anyConstructed<AudioSwitchDecorator>().stop() } returns Unit

            val mediaManager = mockMediaManager()
            val context = mockk<Context>(relaxed = true)
            val audioManager = mockk<AudioManager>(relaxed = true)
            every { mediaManager.context } returns context
            every { context.getSystemService(any<String>()) } returns audioManager
            every { context.getSystemService(AudioManager::class.java) } returns audioManager
            every { context.getSystemServiceName(AudioManager::class.java) } returns
                Context.AUDIO_SERVICE

            val microphoneManager = MicrophoneManager(mediaManager, audioUsageProvider)

            microphoneManager.setup()
            verify(exactly = 1) { anyConstructed<AudioSwitchDecorator>().start() }

            microphoneManager.stopAudioRouting()
            microphoneManager.stopAudioRouting()
            verify(exactly = 1) { anyConstructed<AudioSwitchDecorator>().stop() }

            // Reusing the manager after stopAudioRouting must be able to start a fresh handler.
            microphoneManager.setup()
            verify(exactly = 2) { anyConstructed<AudioSwitchDecorator>().start() }
        } finally {
            unmockkConstructor(AudioSwitchDecorator::class)
        }
    }

    @Test
    fun `cleanup with releaseAudioRouting false does not stop audio handler`() {
        mockkConstructor(AudioSwitchDecorator::class)
        try {
            every { anyConstructed<AudioSwitchDecorator>().start() } returns Unit
            every { anyConstructed<AudioSwitchDecorator>().stop() } returns Unit
            every {
                anyConstructed<AudioSwitchDecorator>().stopAbandoningOwnFocusKeepingRoute()
            } returns Unit

            val mediaManager = mockMediaManager()
            val context = mockk<Context>(relaxed = true)
            val audioManager = mockk<AudioManager>(relaxed = true)
            every { mediaManager.context } returns context
            every { context.getSystemService(any<String>()) } returns audioManager
            every { context.getSystemService(AudioManager::class.java) } returns audioManager
            every { context.getSystemServiceName(AudioManager::class.java) } returns
                Context.AUDIO_SERVICE

            val microphoneManager = MicrophoneManager(mediaManager, audioUsageProvider)

            microphoneManager.setup()
            microphoneManager.cleanup(releaseAudioRouting = false)

            verify(exactly = 0) { anyConstructed<AudioSwitchDecorator>().stop() }
            verify(exactly = 1) {
                anyConstructed<AudioSwitchDecorator>().stopAbandoningOwnFocusKeepingRoute()
            }
        } finally {
            unmockkConstructor(AudioSwitchDecorator::class)
        }
    }

    @Test
    fun `enable should NOT override status when fromUser is false`() {
        val audioTrack = mockk<AudioTrack>(relaxed = true)
        val microphoneManager = microphoneManagerWithImmediateSetup(audioTrack = audioTrack)
        microphoneManager.disable(fromUser = true)
        clearMocks(audioTrack)

        microphoneManager.enable(fromUser = false)

        assertEquals(DeviceStatus.Disabled, microphoneManager.status.value)
        verify(exactly = 1) { audioTrack.trySetEnabled(true) }
    }

    @Test
    fun `pause should store prior status and disable`() {
        val audioTrack = mockk<AudioTrack>(relaxed = true)
        val microphoneManager = microphoneManagerWithImmediateSetup(audioTrack = audioTrack)
        microphoneManager.enable(fromUser = true)
        clearMocks(audioTrack)

        microphoneManager.pause(fromUser = true)

        assertEquals(DeviceStatus.Enabled, microphoneManager.priorStatus)
        assertEquals(DeviceStatus.Disabled, microphoneManager.status.value)
        verify(exactly = 1) { audioTrack.trySetEnabled(false) }
    }

    @Test
    fun `resume should restore enabled state if previously enabled`() {
        val audioTrack = mockk<AudioTrack>(relaxed = true)
        val microphoneManager = microphoneManagerWithImmediateSetup(audioTrack = audioTrack)
        microphoneManager.enable(fromUser = true)
        microphoneManager.pause(fromUser = true)
        clearMocks(audioTrack)

        microphoneManager.resume(fromUser = true)

        assertEquals(DeviceStatus.Enabled, microphoneManager.status.value)
        verify(exactly = 1) { audioTrack.trySetEnabled(true) }
    }

    @Test
    fun `resume should NOT enable if prior status was not enabled`() {
        val audioTrack = mockk<AudioTrack>(relaxed = true)
        val microphoneManager = microphoneManagerWithImmediateSetup(audioTrack = audioTrack)
        microphoneManager.disable(fromUser = true)
        microphoneManager.pause(fromUser = true)
        clearMocks(audioTrack)

        microphoneManager.resume(fromUser = true)

        assertEquals(DeviceStatus.Disabled, microphoneManager.status.value)
        verify(exactly = 0) { audioTrack.trySetEnabled(true) }
    }

    @Test
    fun `setEnabled true should call enable`() {
        val microphoneManager = microphoneManagerWithImmediateSetup()

        microphoneManager.setEnabled(true)

        verify(exactly = 1) { microphoneManager.enable(true) }
    }

    @Test
    fun `setEnabled false should call disable`() {
        val microphoneManager = microphoneManagerWithImmediateSetup()

        microphoneManager.setEnabled(false)

        verify(exactly = 1) { microphoneManager.disable(true) }
    }

    @Test
    fun `select should update selected device`() {
        val mediaManager = mockMediaManager()
        val speakerManager = mockSpeakerManager(isEnabled = false)
        every { mediaManager.speaker } returns speakerManager
        val microphoneManager = MicrophoneManager(mediaManager, audioUsageProvider)
        val selectedDevice = StreamAudioDevice.Earpiece(audioDeviceInfo = mockk<AudioDeviceInfo>())

        microphoneManager.select(selectedDevice)

        assertEquals(selectedDevice, microphoneManager.selectedDevice.value)
    }

    @Test
    fun `select speaker should enable speaker status`() {
        val mediaManager = mockMediaManager()
        val speakerStatus = MutableStateFlow<DeviceStatus>(DeviceStatus.NotSelected)
        val speakerManager = mockSpeakerManager(isEnabled = false, status = speakerStatus)
        every { mediaManager.speaker } returns speakerManager
        val microphoneManager = MicrophoneManager(mediaManager, audioUsageProvider)

        microphoneManager.select(
            StreamAudioDevice.Speakerphone(audioDeviceInfo = mockk<AudioDeviceInfo>()),
        )

        assertEquals(DeviceStatus.Enabled, speakerStatus.value)
    }

    @Test
    fun `select non headset should update fallback device`() {
        val mediaManager = mockMediaManager()
        val speakerManager = mockSpeakerManager(isEnabled = false)
        every { mediaManager.speaker } returns speakerManager
        val microphoneManager = MicrophoneManager(mediaManager, audioUsageProvider)
        val earpiece = StreamAudioDevice.Earpiece(audioDeviceInfo = mockk<AudioDeviceInfo>())

        microphoneManager.select(earpiece)

        assertEquals(earpiece, microphoneManager.nonHeadsetFallbackDevice)
    }

    @Test
    fun `select should switch telecom endpoint when matching endpoint exists`() {
        val endpointId = ParcelUuid.fromString("11111111-1111-1111-1111-111111111111")
        val speakerEndpoint = mockTelecomEndpoint(
            type = CallEndpointCompat.TYPE_SPEAKER,
            identifier = endpointId,
            name = "Speaker",
        )
        val telecomCall =
            spyk(
                registeredTelecomCall(
                    currentEndpoint = null,
                    availableEndpoints = listOf(speakerEndpoint),
                ),
            )
        val mediaManager = mockMediaManagerWithTelecom(telecomCall)
        val microphoneManager = MicrophoneManager(mediaManager, audioUsageProvider)

        microphoneManager.select(
            StreamAudioDevice.Speakerphone(audioDeviceInfo = mockk<AudioDeviceInfo>()),
        )

        verify(exactly = 1) {
            telecomCall.processAction(TelecomCallAction.SwitchAudioEndpoint(endpointId))
        }
    }

    @Test
    fun `select should not switch telecom endpoint when endpoint already selected`() {
        val endpointId = ParcelUuid.fromString("22222222-2222-2222-2222-222222222222")
        val earpieceEndpoint = mockTelecomEndpoint(
            type = CallEndpointCompat.TYPE_EARPIECE,
            identifier = endpointId,
            name = "Earpiece",
        )
        val telecomCall = registeredTelecomCall(
            currentEndpoint = earpieceEndpoint,
            availableEndpoints = listOf(earpieceEndpoint),
        )
        val mediaManager = mockMediaManagerWithTelecom(telecomCall)
        val microphoneManager = MicrophoneManager(mediaManager, audioUsageProvider)

        microphoneManager.select(
            StreamAudioDevice.Earpiece(audioDeviceInfo = mockk<AudioDeviceInfo>()),
        )

        assertNull(telecomCall.actionSource.tryReceive().getOrNull())
    }

    @Test
    fun `select should switch telecom endpoint when it appears before two second timeout`() = runTest {
        val bluetoothEndpoint = mockTelecomEndpoint(
            type = CallEndpointCompat.TYPE_BLUETOOTH,
            identifier = ParcelUuid.fromString("33333333-3333-3333-3333-333333333333"),
            name = "Bluetooth",
        )
        val telecomCall = registeredTelecomCall(
            currentEndpoint = null,
            availableEndpoints = emptyList(),
        )
        val currentCall = MutableStateFlow<TelecomCall>(telecomCall)
        val mediaManager = mockMediaManagerWithTelecom(currentCall, this)
        val microphoneManager = MicrophoneManager(mediaManager, audioUsageProvider)
        val bluetoothHeadset =
            StreamAudioDevice.BluetoothHeadset(audioDeviceInfo = mockk<AudioDeviceInfo>())

        microphoneManager.select(bluetoothHeadset)

        assertNull(telecomCall.actionSource.tryReceive().getOrNull())

        runCurrent()
        advanceTimeBy(1_999)
        currentCall.value = telecomCall.copy(availableCallEndpoints = listOf(bluetoothEndpoint))
        runCurrent()

        assertEquals(
            TelecomCallAction.SwitchAudioEndpoint(bluetoothEndpoint.identifier),
            telecomCall.actionSource.tryReceive().getOrNull(),
        )
    }

    @Test
    fun `select should stop waiting after two second timeout`() = runTest {
        val wiredEndpoint = mockTelecomEndpoint(
            type = CallEndpointCompat.TYPE_WIRED_HEADSET,
            identifier = ParcelUuid.fromString("44444444-4444-4444-4444-444444444444"),
            name = "Wired headset",
        )
        val telecomCall = registeredTelecomCall(
            currentEndpoint = null,
            availableEndpoints = emptyList(),
        )
        val currentCall = MutableStateFlow<TelecomCall>(telecomCall)
        val mediaManager = mockMediaManagerWithTelecom(currentCall, this)
        val microphoneManager = MicrophoneManager(mediaManager, audioUsageProvider)

        microphoneManager.select(
            StreamAudioDevice.WiredHeadset(audioDeviceInfo = mockk<AudioDeviceInfo>()),
        )
        runCurrent()
        advanceTimeBy(2_000)
        runCurrent()

        currentCall.value = telecomCall.copy(availableCallEndpoints = listOf(wiredEndpoint))
        runCurrent()

        assertNull(telecomCall.actionSource.tryReceive().getOrNull())
    }

    @Test
    fun `select should discard older pending endpoint switch when a new device is selected`() = runTest {
        val bluetoothEndpoint = mockTelecomEndpoint(
            type = CallEndpointCompat.TYPE_BLUETOOTH,
            identifier = ParcelUuid.fromString("55555555-5555-5555-5555-555555555555"),
            name = "Bluetooth",
        )
        val speakerEndpoint = mockTelecomEndpoint(
            type = CallEndpointCompat.TYPE_SPEAKER,
            identifier = ParcelUuid.fromString("66666666-6666-6666-6666-666666666666"),
            name = "Speaker",
        )
        val telecomCall = registeredTelecomCall(
            currentEndpoint = null,
            availableEndpoints = emptyList(),
        )
        val currentCall = MutableStateFlow<TelecomCall>(telecomCall)
        val mediaManager = mockMediaManagerWithTelecom(currentCall, this)
        val microphoneManager = MicrophoneManager(mediaManager, audioUsageProvider)

        microphoneManager.select(
            StreamAudioDevice.BluetoothHeadset(audioDeviceInfo = mockk<AudioDeviceInfo>()),
        )
        runCurrent()

        microphoneManager.select(
            StreamAudioDevice.Speakerphone(audioDeviceInfo = mockk<AudioDeviceInfo>()),
        )
        runCurrent()

        currentCall.value = telecomCall.copy(
            availableCallEndpoints = listOf(bluetoothEndpoint, speakerEndpoint),
        )
        runCurrent()

        assertEquals(
            TelecomCallAction.SwitchAudioEndpoint(speakerEndpoint.identifier),
            telecomCall.actionSource.tryReceive().getOrNull(),
        )
        assertNull(telecomCall.actionSource.tryReceive().getOrNull())
    }

    @Test
    fun `select should execute only the latest endpoint switch after Bluetooth Speaker Bluetooth selections`() = runTest {
        val bluetoothEndpoint = mockTelecomEndpoint(
            type = CallEndpointCompat.TYPE_BLUETOOTH,
            identifier = ParcelUuid.fromString("55555555-5555-5555-5555-555555555555"),
            name = "Bluetooth",
        )
        val speakerEndpoint = mockTelecomEndpoint(
            type = CallEndpointCompat.TYPE_SPEAKER,
            identifier = ParcelUuid.fromString("66666666-6666-6666-6666-666666666666"),
            name = "Speaker",
        )
        val telecomCall = registeredTelecomCall(
            currentEndpoint = null,
            availableEndpoints = emptyList(),
        )
        val currentCall = MutableStateFlow<TelecomCall>(telecomCall)
        val mediaManager = mockMediaManagerWithTelecom(currentCall, this)
        val microphoneManager = MicrophoneManager(mediaManager, audioUsageProvider)
        val bluetoothHeadset = StreamAudioDevice.BluetoothHeadset(
            audioDeviceInfo = mockk<AudioDeviceInfo>(),
        )
        val speakerphone = StreamAudioDevice.Speakerphone(
            audioDeviceInfo = mockk<AudioDeviceInfo>(),
        )

        microphoneManager.select(bluetoothHeadset)
        runCurrent()
        microphoneManager.select(speakerphone)
        runCurrent()
        microphoneManager.select(bluetoothHeadset)
        runCurrent()

        currentCall.value = telecomCall.copy(
            availableCallEndpoints = listOf(bluetoothEndpoint, speakerEndpoint),
        )
        runCurrent()

        assertEquals(
            TelecomCallAction.SwitchAudioEndpoint(bluetoothEndpoint.identifier),
            telecomCall.actionSource.tryReceive().getOrNull(),
        )
        assertNull(telecomCall.actionSource.tryReceive().getOrNull())
    }

    @Test
    fun `selectUsbDevice success should update state`() {
        val mediaManager = mockMediaManager()
        val call = mockk<Call>(relaxed = true)
        val peerConnectionFactory = mockk<StreamPeerConnectionFactory>()
        val deviceInfo = mockk<AudioDeviceInfo>(relaxed = true)
        val usbDevice = UsbAudioInputDevice(deviceInfo)
        every { mediaManager.call } returns call
        every { call.peerConnectionFactory } returns peerConnectionFactory
        every { peerConnectionFactory.setPreferredAudioInputDevice(deviceInfo) } returns true

        val microphoneManager = MicrophoneManager(mediaManager, audioUsageProvider)

        val result = microphoneManager.selectUsbDevice(usbDevice)

        assertTrue(result)
        assertEquals(usbDevice, microphoneManager.selectedUsbDevice.value)
    }

    @Test
    fun `selectUsbDevice failure should NOT update state`() {
        val mediaManager = mockMediaManager()
        val call = mockk<Call>(relaxed = true)
        val peerConnectionFactory = mockk<StreamPeerConnectionFactory>()
        val deviceInfo = mockk<AudioDeviceInfo>(relaxed = true)
        val usbDevice = UsbAudioInputDevice(deviceInfo)
        every { mediaManager.call } returns call
        every { call.peerConnectionFactory } returns peerConnectionFactory
        every { peerConnectionFactory.setPreferredAudioInputDevice(deviceInfo) } returns false

        val microphoneManager = MicrophoneManager(mediaManager, audioUsageProvider)

        val result = microphoneManager.selectUsbDevice(usbDevice)

        assertFalse(result)
        assertNull(microphoneManager.selectedUsbDevice.value)
    }

    @Test
    fun `setAudioBitrateProfile should fail if hifi disabled`() = runTest {
        val mediaManager = mockMediaManager(
            connection = MutableStateFlow(RealtimeConnection.PreJoin),
            settings = MutableStateFlow(mockCallSettings(hifiAudioEnabled = false)),
        )
        val microphoneManager = MicrophoneManager(mediaManager, audioUsageProvider)

        val result = microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        )

        assertTrue(result.isFailure)
        assertEquals(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
            microphoneManager.audioBitrateProfile.value,
        )
    }

    @Test
    fun `setAudioBitrateProfile should fail if hifi disabled after joining too`() = runTest {
        val call = mockAudioStagesCall()
        val mediaManager = mockMediaManager(
            connection = MutableStateFlow(joined()),
            settings = MutableStateFlow(mockCallSettings(hifiAudioEnabled = false)),
            call = call,
        )
        val microphoneManager = MicrophoneManager(mediaManager, audioUsageProvider)

        // The profiles mean the same thing whenever they are set, so they answer to the same
        // dashboard setting; joining is not a way around it.
        val result = microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        )

        assertTrue(result.isFailure)
        verify(exactly = 0) { call.setAudioProcessingEnabled(any()) }
        verify(exactly = 0) { call.rebuildAudioCapturePipeline() }
        verify(exactly = 0) { call.setAudioMaxBitrate(any()) }
        verify(exactly = 0) { call.setCaptureAudioSource(any()) }
        verify(exactly = 0) { call.setHardwareAcousticEchoCancelerEnabled(any()) }
    }

    @Test
    fun `setAudioBitrateProfile before joining moves no stage`() = runTest {
        val call = mockAudioStagesCall()
        val mediaManager = mockMediaManager(
            connection = MutableStateFlow(RealtimeConnection.PreJoin),
            settings = MutableStateFlow(mockCallSettings(hifiAudioEnabled = true)),
            call = call,
        )
        val microphoneManager = MicrophoneManager(mediaManager, audioUsageProvider)

        val result = microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        )

        // Nothing is capturing or publishing, so there is nothing to move: the pipeline is built
        // from the profile at join and the SFU picks the bitrate.
        assertTrue(result.isSuccess)
        assertEquals(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
            microphoneManager.audioBitrateProfile.value,
        )
        verify(exactly = 0) { call.rebuildAudioCapturePipeline() }
        verify(exactly = 0) { call.setAudioMaxBitrate(any()) }
        // Samsung binds the VoIP capture chain at AudioRecord open from the audio mode.
        // The request has to land before join so setup applies MODE_NORMAL before activate().
        assertFalse(microphoneManager.communicationAudioModeEnabled.value)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun `leaving music puts the noise-cancellation processor back on when it was on`() = runTest {
        val call = mockAudioStagesCall(audioProcessingInitiallyEnabled = true)
        val microphoneManager = joinedMicrophoneManager(call)

        microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        ).getOrThrow()
        microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
        ).getOrThrow()

        // A creator who finishes their song expects their noise cancellation back.
        assertTrue(call.isAudioProcessingEnabled())
    }

    @Test
    fun `leaving music leaves the noise-cancellation processor off when it was off`() = runTest {
        val call = mockAudioStagesCall(audioProcessingInitiallyEnabled = false)
        val microphoneManager = joinedMicrophoneManager(call)

        microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        ).getOrThrow()
        microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
        ).getOrThrow()

        // Deriving "voice means on" would switch the processor on for someone who had turned it
        // off through the already-released Call.setAudioProcessingEnabled.
        assertFalse(call.isAudioProcessingEnabled())
        verify(exactly = 0) { call.setAudioProcessingEnabled(true) }
    }

    @Test
    fun `a repeated music request does not forget what preceded the first one`() = runTest {
        val call = mockAudioStagesCall(audioProcessingInitiallyEnabled = true)
        val microphoneManager = joinedMicrophoneManager(call)

        repeat(2) {
            microphoneManager.setAudioBitrateProfile(
                AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
            ).getOrThrow()
        }
        microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
        ).getOrThrow()

        // The second music request must not remember the false the first one wrote.
        assertTrue(call.isAudioProcessingEnabled())
    }

    @Test
    fun `a voice profile on a call that never played music leaves the processor alone`() = runTest {
        val call = mockAudioStagesCall(audioProcessingInitiallyEnabled = false)
        val microphoneManager = joinedMicrophoneManager(call)

        microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
        ).getOrThrow()

        // Nothing was remembered, so there is nothing to put back and no business writing at all.
        verify(exactly = 0) { call.setAudioProcessingEnabled(any()) }
    }

    @Test
    fun `a partly applied switch does not switch the processor on`() = runTest {
        val call = mockAudioStagesCall(
            audioProcessingInitiallyEnabled = false,
            audioMaxBitrateAccepted = false,
        )
        val microphoneManager = joinedMicrophoneManager(call)

        val result = microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        )

        // The bitrate stage refused, so the state reverts — to what was there, not to "voice
        // means on".
        assertTrue(result.isFailure)
        assertFalse(call.isAudioProcessingEnabled())
        verify(exactly = 0) { call.setAudioProcessingEnabled(true) }
    }

    @Test
    fun `setAudioBitrateProfile moves every reachable stage after joining`() = runTest {
        val call = mockAudioStagesCall(negotiatedAudioBitrate = 64_000)
        val microphoneManager = joinedMicrophoneManager(call)

        // The whole point of the change: before, this returned a failure once joined.
        val result = microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        )

        assertTrue(result.isSuccess)
        assertEquals(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
            microphoneManager.audioBitrateProfile.value,
        )
        // The noise-cancellation processor is the stage no other control on the class reaches.
        verify { call.setAudioProcessingEnabled(false) }
        verify { call.setHardwareNoiseSuppressorEnabled(false) }
        verify { call.setHardwareAcousticEchoCancelerEnabled(false) }
        verify { call.setCaptureAudioSource(MediaRecorder.AudioSource.MIC) }
        verify { call.rebuildAudioCapturePipeline() }
        verify { call.setAudioMaxBitrate(128_000) }
        assertFalse(microphoneManager.communicationAudioModeEnabled.value)
    }

    @Test
    fun `setAudioBitrateProfile restores the negotiated bitrate when leaving music`() = runTest {
        val call = mockAudioStagesCall(negotiatedAudioBitrate = 96_000)
        val microphoneManager = joinedMicrophoneManager(call)

        microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        )
        val result = microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
        )

        // What the SFU asked for at join, not a guess at what a voice profile is worth.
        assertTrue(result.isSuccess)
        verify { call.setAudioMaxBitrate(96_000) }
        verify { call.setCaptureAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION) }
        assertTrue(microphoneManager.communicationAudioModeEnabled.value)
    }

    @Test
    fun `setAudioBitrateProfile falls back to the voice bitrate with no negotiated value`() =
        runTest {
            val call = mockAudioStagesCall(negotiatedAudioBitrate = null)
            val microphoneManager = joinedMicrophoneManager(call)

            val result = microphoneManager.setAudioBitrateProfile(
                AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_HIGH_QUALITY,
            )

            assertTrue(result.isSuccess)
            verify { call.setAudioMaxBitrate(64_000) }
        }

    @Test
    fun `setAudioBitrateProfile does not rebuild the pipeline when nothing changes`() = runTest {
        val call = mockAudioStagesCall()
        val microphoneManager = joinedMicrophoneManager(call)

        // Already the default profile's value — rebuilding would drop audio for no reason.
        val result = microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_HIGH_QUALITY,
        )

        assertTrue(result.isSuccess)
        verify(exactly = 0) { call.rebuildAudioCapturePipeline() }
    }

    @Test
    fun `setAudioBitrateProfile counts an absent noise cancellation processor as applied`() =
        runTest {
            val call = mockAudioStagesCall(audioProcessingReachable = false)
            // Nothing is attached, so nothing is processing: the profile is satisfied. Reporting a
            // failed stage would send every customer without a processor chasing a non-problem.
            every { call.isAudioProcessingEnabled() } returns false
            val microphoneManager = joinedMicrophoneManager(call)

            val result = microphoneManager.setAudioBitrateProfile(
                AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
            )

            assertTrue(result.isSuccess)
        }

    @Test
    fun `setAudioBitrateProfile reports a noise cancellation processor that refused`() = runTest {
        // The refusal only matters where the stage has work to do, which is on the way out of
        // music: the processor was on before it, so leaving music has to put it back.
        val call = mockAudioStagesCall(
            audioProcessingReachable = true,
            audioProcessingInitiallyEnabled = true,
        )
        val microphoneManager = joinedMicrophoneManager(call)
        microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        ).getOrThrow()
        // Attached but no longer allowed on this call — setAudioProcessingEnabled(true) is
        // refused, so the processor cannot be put back.
        every { call.isAudioProcessingEnabled() } returns false

        val result = microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
        )

        assertTrue(result.isFailure)
        assertTrue(
            result.exceptionOrNull()?.message.orEmpty().contains("noise cancellation"),
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun `setAudioBitrateProfile names each stage that did not move`() = runTest {
        val call = mockAudioStagesCall()
        every { call.setHardwareNoiseSuppressorEnabled(any()) } returns false
        every { call.rebuildAudioCapturePipeline() } returns false
        every { call.setAudioMaxBitrate(any()) } returns false
        val microphoneManager = joinedMicrophoneManager(call)

        val result = microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        )

        assertTrue(result.isFailure)
        val message = result.exceptionOrNull()?.message.orEmpty()
        assertTrue(message.contains("hardware noise suppressor"))
        assertTrue(message.contains("software audio processing"))
        assertTrue(message.contains("max bitrate"))
        // The stages that did move are not named as refused.
        assertFalse(message.contains("noise cancellation,"))
        assertFalse(message.contains("capture audio source"))
        // The profile did not take, so the flow a toggle binds to snaps back.
        assertEquals(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
            microphoneManager.audioBitrateProfile.value,
        )
    }

    @Test
    fun `communication audio mode should be on by default`() {
        val microphoneManager =
            MicrophoneManager(mockMediaManager(), audioUsageProvider)

        assertTrue(microphoneManager.communicationAudioModeEnabled.value)
    }

    @Test
    fun `setCommunicationAudioModeEnabled should report the requested state when refused`() {
        val microphoneManager =
            MicrophoneManager(mockMediaManager(), audioUsageProvider)

        // No audio handler: this call does not manage routing, so the mode is left alone.
        assertFalse(microphoneManager.setCommunicationAudioModeEnabled(false))
        // Still reported, so the next handler to start picks the choice up.
        assertFalse(microphoneManager.communicationAudioModeEnabled.value)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun `a refused switch puts the profile-derived state back`() = runTest {
        // The processor was running before the switch, so putting the state back means putting it
        // back on. The case where it was off is covered by
        // `a partly applied switch does not switch the processor on`.
        val call = mockAudioStagesCall(audioProcessingInitiallyEnabled = true)
        every { call.setAudioMaxBitrate(any()) } returns false
        val microphoneManager = joinedMicrophoneManager(call)

        microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        )

        // The suppressor is asked for music (off), then put back to the voice value — otherwise
        // the value it remembers resurrects music when capture restarts, on a call whose profile
        // flow says voice.
        verifyOrder {
            call.setHardwareNoiseSuppressorEnabled(false)
            call.setHardwareNoiseSuppressorEnabled(true)
        }
        verifyOrder {
            call.setHardwareAcousticEchoCancelerEnabled(false)
            call.setHardwareAcousticEchoCancelerEnabled(true)
        }
        // And the noise-cancellation processor goes back on with it.
        verifyOrder {
            call.setAudioProcessingEnabled(false)
            call.setAudioProcessingEnabled(true)
        }
        // Mode and source follow the published profile, not the attempt that did not complete.
        // They have to revert together: MODE_NORMAL against VOICE_COMMUNICATION is silent.
        verifyOrder {
            call.setCaptureAudioSource(MediaRecorder.AudioSource.MIC)
            call.setCaptureAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
        }
        assertTrue(microphoneManager.communicationAudioModeEnabled.value)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun `a refused switch does not swap the live track at all`() = runTest {
        val call = mockAudioStagesCall()
        every { call.setAudioMaxBitrate(any()) } returns false
        val microphoneManager = joinedMicrophoneManager(call)

        val result = microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        )

        // The goog* constraints have no setter, so a swap in either direction is an
        // RtpSender.setTrack on a live connection: a gap in captured audio and the publisher's
        // disposed-track path. The rebuild runs after every stage that can refuse and is skipped
        // when one did, so a failed switch costs no swap going in and needs none coming back.
        assertTrue(result.isFailure)
        verify(exactly = 0) { call.rebuildAudioCapturePipeline() }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun `a missing audio sender is not a refused stage`() = runTest {
        val call = mockAudioStagesCall()
        // Joined muted: the live setters have nowhere to go, exactly as they return before join.
        every { call.setHardwareNoiseSuppressorEnabled(any()) } returns false
        every { call.setHardwareAcousticEchoCancelerEnabled(any()) } returns false
        every { call.rebuildAudioCapturePipeline() } returns false
        every { call.setAudioMaxBitrate(any()) } returns false
        every { call.hasLiveAudioSender() } returns false
        val microphoneManager = joinedMicrophoneManager(call)

        val result = microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        )

        // Nothing was ever published, so there is no session to move. The requests are remembered
        // and applied when the transceiver is created — same as before joining.
        assertTrue(result.isSuccess)
        assertEquals(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
            microphoneManager.audioBitrateProfile.value,
        )
    }

    @Test
    fun `the switch uses the bitrate the SFU offers for the profile`() = runTest {
        val call = mockAudioStagesCall(negotiatedAudioBitrate = 64_000)
        // The server names a bitrate per profile; there is no need to guess at one.
        every {
            call.audioBitrateFor(AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY)
        } returns 160_000
        val microphoneManager = joinedMicrophoneManager(call)

        val result = microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        )

        assertTrue(result.isSuccess)
        verify { call.setAudioMaxBitrate(160_000) }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun `the profile flow does not move when a stage refused`() = runTest {
        val call = mockAudioStagesCall()
        every { call.setAudioMaxBitrate(any()) } returns false
        val microphoneManager = joinedMicrophoneManager(call)

        val result = microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        )

        assertTrue(result.isFailure)
        // A toggle bound to this flow snaps back, rather than claiming a switch the audio did not
        // make — reporting MUSIC here is exactly the "looks like it worked" failure to avoid.
        assertEquals(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
            microphoneManager.audioBitrateProfile.value,
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun `the profile flow moves when every reachable stage took the change`() = runTest {
        val call = mockAudioStagesCall()
        val microphoneManager = joinedMicrophoneManager(call)

        val result = microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        )

        assertTrue(result.isSuccess)
        assertEquals(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
            microphoneManager.audioBitrateProfile.value,
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun `setAudioBitrateProfile reports a capture source that refused`() = runTest {
        val call = mockAudioStagesCall()
        every { call.setCaptureAudioSource(any()) } returns false
        val microphoneManager = joinedMicrophoneManager(call)

        val result = microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        )

        assertTrue(result.isFailure)
        assertTrue(
            result.exceptionOrNull()?.message.orEmpty().contains("capture audio source"),
        )
        assertEquals(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
            microphoneManager.audioBitrateProfile.value,
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun `a device with no platform noise suppressor is not a refused stage`() = runTest {
        val call = mockAudioStagesCall(hardwareNoiseSuppressorSupported = false)
        // The setter returns false on such a device, exactly as it does when a suppressor refuses.
        every { call.setHardwareNoiseSuppressorEnabled(any()) } returns false
        val microphoneManager = joinedMicrophoneManager(call)

        val result = microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        )

        // Nothing is suppressing, so the profile is satisfied and the switch is not held back.
        assertTrue(result.isSuccess)
        assertEquals(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
            microphoneManager.audioBitrateProfile.value,
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun `a device with no platform acoustic echo canceller is not a refused stage`() = runTest {
        val call = mockAudioStagesCall(hardwareAcousticEchoCancelerSupported = false)
        every { call.setHardwareAcousticEchoCancelerEnabled(any()) } returns false
        val microphoneManager = joinedMicrophoneManager(call)

        val result = microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        )

        assertTrue(result.isSuccess)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun `setAudioBitrateProfile reports an acoustic echo canceller that refused`() = runTest {
        val call = mockAudioStagesCall()
        every { call.setHardwareAcousticEchoCancelerEnabled(any()) } returns false
        val microphoneManager = joinedMicrophoneManager(call)

        val result = microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        )

        assertTrue(result.isFailure)
        assertTrue(
            result.exceptionOrNull()?.message.orEmpty().contains("hardware echo canceller"),
        )
    }

    private fun joined() = RealtimeConnection.Joined(mockk<RtcSession>(relaxed = true))

    /** A joined call with HiFi enabled — where a mid-call profile switch actually does something. */
    private fun joinedMicrophoneManager(call: Call): MicrophoneManager = MicrophoneManager(
        mockMediaManager(
            connection = MutableStateFlow(joined()),
            settings = MutableStateFlow(mockCallSettings(hifiAudioEnabled = true)),
            call = call,
        ),
        audioUsageProvider,
    )

    /** A [Call] with every audio stage present and accepting changes. */
    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun `a refused rebuild puts the bitrate back`() = runTest {
        // The bitrate is applied before the rebuild, so it is the stage that can already have
        // moved when the rebuild refuses. It has a live setter, so the revert undoes it.
        val call = mockAudioStagesCall(negotiatedAudioBitrate = 96_000)
        every { call.rebuildAudioCapturePipeline() } returns false
        val microphoneManager = joinedMicrophoneManager(call)

        val result = microphoneManager.setAudioBitrateProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        )

        assertTrue(result.isFailure)
        verify { call.setAudioMaxBitrate(128_000) }
        verify { call.setAudioMaxBitrate(96_000) }
        assertEquals(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
            microphoneManager.audioBitrateProfile.value,
        )
    }

    private fun mockAudioStagesCall(
        audioProcessingReachable: Boolean = true,
        negotiatedAudioBitrate: Int? = 64_000,
        hardwareNoiseSuppressorSupported: Boolean = true,
        hardwareAcousticEchoCancelerSupported: Boolean = true,
        audioProcessingInitiallyEnabled: Boolean = false,
        audioMaxBitrateAccepted: Boolean = true,
    ): Call {
        // Mirrors what was asked for, so a stage that accepts the change reports applied.
        var audioProcessingEnabled = audioProcessingInitiallyEnabled
        return mockk<Call>(relaxed = true) {
            every { isAudioProcessingReachable() } returns audioProcessingReachable
            every { isHardwareNoiseSuppressorSupported() } returns hardwareNoiseSuppressorSupported
            every { isHardwareAcousticEchoCancelerSupported() } returns
                hardwareAcousticEchoCancelerSupported
            every { setAudioProcessingEnabled(any()) } answers {
                audioProcessingEnabled = firstArg()
            }
            every { isAudioProcessingEnabled() } answers { audioProcessingEnabled }
            every { setHardwareNoiseSuppressorEnabled(any()) } returns true
            every { setHardwareAcousticEchoCancelerEnabled(any()) } returns true
            every { setCaptureAudioSource(any()) } returns true
            every { rebuildAudioCapturePipeline() } returns true
            every { setAudioMaxBitrate(any()) } returns audioMaxBitrateAccepted
            every { hasLiveAudioSender() } returns true
            every { negotiatedAudioBitrate() } returns negotiatedAudioBitrate
            every { audioBitrateFor(any()) } returns null
        }
    }

    private fun microphoneManagerWithImmediateSetup(
        mediaManager: MediaManagerImpl = mockMediaManager(),
        audioTrack: AudioTrack = mockk(relaxed = true),
    ): MicrophoneManager {
        every { mediaManager.audioTrack } returns audioTrack
        // enable()/disable() route through runOnAudioTrackIfAvailable; invoke the block with the
        // mock track so the trySetEnabled verifications still apply.
        every { mediaManager.runOnAudioTrackIfAvailable(any()) } answers {
            firstArg<(AudioTrack) -> Unit>().invoke(audioTrack)
        }
        every { mediaManager.speaker } returns mockSpeakerManager(isEnabled = false)

        val microphoneManager =
            spyk(MicrophoneManager(mediaManager, audioUsageProvider))
        every { microphoneManager.setup(any(), any()) } answers {
            secondArg<(() -> Unit)?>()?.invoke()
        }
        return microphoneManager
    }

    private fun mockMediaManager(
        connection: MutableStateFlow<RealtimeConnection> =
            MutableStateFlow(RealtimeConnection.PreJoin),
        settings: MutableStateFlow<CallSettingsResponse?> =
            MutableStateFlow(mockCallSettings(true)),
        call: Call = mockk(relaxed = true),
        callState: CallState = mockk(relaxed = true),
    ): MediaManagerImpl {
        val mediaManager = mockk<MediaManagerImpl>(relaxed = true)
        every { mediaManager.call } returns call
        every { call.state } returns callState
        every { callState.connection } returns connection
        every { callState.settings } returns settings
        every { callState.jetpackTelecomRepository } returns null
        return mediaManager
    }

    private fun mockMediaManagerWithTelecom(telecomCall: TelecomCall.Registered): MediaManagerImpl {
        return mockMediaManagerWithTelecom(MutableStateFlow(telecomCall))
    }

    private fun mockMediaManagerWithTelecom(
        currentCall: MutableStateFlow<TelecomCall>,
        scope: CoroutineScope? = null,
    ): MediaManagerImpl {
        val callState = mockk<CallState>(relaxed = true)
        val telecomRepository = mockk<JetpackTelecomRepository>(relaxed = true)
        every { telecomRepository.currentCall } returns currentCall
        return mockMediaManager(callState = callState).also {
            every { callState.jetpackTelecomRepository } returns telecomRepository
            every { it.speaker } returns mockSpeakerManager(isEnabled = false)
            if (scope != null) every { it.scope } returns scope
        }
    }

    private fun mockSpeakerManager(
        isEnabled: Boolean,
        status: MutableStateFlow<DeviceStatus> = MutableStateFlow(DeviceStatus.NotSelected),
    ): SpeakerManager {
        val speakerManager = mockk<SpeakerManager>(relaxed = true)
        every { speakerManager.isEnabled } returns MutableStateFlow(isEnabled)
        every { speakerManager._status } returns status
        return speakerManager
    }

    private fun mockCallSettings(hifiAudioEnabled: Boolean): CallSettingsResponse {
        val audioSettings = mockk<AudioSettingsResponse>(relaxed = true)
        every { audioSettings.hifiAudioEnabled } returns hifiAudioEnabled

        return mockk(relaxed = true) {
            every { audio } returns audioSettings
        }
    }

    private fun registeredTelecomCall(
        currentEndpoint: CallEndpointCompat?,
        availableEndpoints: List<CallEndpointCompat>,
    ): TelecomCall.Registered {
        return TelecomCall.Registered(
            id = ParcelUuid.fromString("00000000-0000-0000-0000-000000000001"),
            callAttributes = CallAttributesCompat(
                displayName = "Test",
                address = Uri.parse("tel:123456789"),
                direction = CallAttributesCompat.DIRECTION_OUTGOING,
                callType = CallAttributesCompat.CALL_TYPE_AUDIO_CALL,
                callCapabilities = 0,
            ),
            isActive = true,
            isOnHold = false,
            isMuted = false,
            errorCode = null,
            currentCallEndpoint = currentEndpoint,
            availableCallEndpoints = availableEndpoints,
            actionSource = Channel(Channel.UNLIMITED),
        )
    }

    private fun mockTelecomEndpoint(
        type: Int,
        identifier: ParcelUuid,
        name: String,
    ): CallEndpointCompat {
        return CallEndpointCompat(name, type, identifier)
    }
}
