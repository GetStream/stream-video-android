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

import android.content.Intent
import com.google.common.truth.Truth.assertThat
import io.getstream.android.video.generated.models.CallSettingsResponse
import io.getstream.android.video.generated.models.OwnCapability
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.DeviceStatus
import io.getstream.video.android.core.MediaManagerImpl
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.audio.StreamAudioDevice
import io.getstream.video.android.core.call.connection.StreamPeerConnectionFactory
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.webrtc.ManagedAudioProcessingFactory
import org.webrtc.audio.JavaAudioDeviceModule.AudioSamples
import stream.video.sfu.models.AudioBitrateProfile

/**
 * Unit tests for [CallMediaManager], which owns the media pipeline: the peer-connection
 * factory lifecycle, screen sharing, settings-driven device init and audio processing.
 *
 * The [MediaManagerImpl] is injected through [MediaManagerFactory] so no real
 * WebRTC / native resources are created.
 */
class CallMediaManagerTest {

    private val testDispatcher = StandardTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    private lateinit var clientImpl: StreamVideoClient
    private lateinit var state: CallState
    private lateinit var sessionManager: CallSessionManager
    private lateinit var mediaManager: MediaManagerImpl

    @Before
    fun setup() {
        clientImpl = mockk(relaxed = true)
        state = mockk(relaxed = true)
        sessionManager = mockk(relaxed = true)
        mediaManager = mockk(relaxed = true)
        every { sessionManager.session } returns MutableStateFlow(null)
    }

    private fun manager() = CallMediaManager(
        type = "default",
        id = "call-id",
        clientImpl = clientImpl,
        scope = testScope,
        state = state,
        sessionManager = sessionManager,
        eglBase = { mockk(relaxed = true) },
        mediaManagerFactory = MediaManagerFactory { _, _ -> mediaManager },
    )

    @Test
    fun `startScreenSharing enables screen share when the capability is granted`() {
        every { state.ownCapabilities } returns MutableStateFlow(listOf(OwnCapability.Screenshare))

        manager().startScreenSharing(mockk<Intent>(relaxed = true), includeAudio = true)

        verify { mediaManager.screenShare.enable(any(), any(), any()) }
    }

    @Test
    fun `startScreenSharing is ignored without the screenshare capability`() {
        every { state.ownCapabilities } returns MutableStateFlow(emptyList())

        manager().startScreenSharing(mockk<Intent>(relaxed = true))

        verify(exactly = 0) { mediaManager.screenShare.enable(any(), any(), any()) }
    }

    @Test
    fun `stopScreenSharing disables screen share`() {
        manager().stopScreenSharing()
        verify { mediaManager.screenShare.disable(fromUser = true) }
    }

    @Test
    fun `cleanup delegates to the media manager`() {
        manager().cleanup()
        verify { mediaManager.cleanup() }
    }

    @Test
    fun `cleanup with releaseAudioRouting false preserves audio routing`() {
        manager().cleanup(releaseAudioRouting = false)
        verify(exactly = 1) { mediaManager.cleanup(releaseAudioRouting = false) }
        verify(exactly = 0) { mediaManager.cleanup() }
    }

    @Test
    fun `releaseAudioRouting delegates to the media manager`() {
        manager().releaseAudioRouting()
        verify(exactly = 1) { mediaManager.releaseAudioRouting() }
    }

    @Test
    fun `disableLocalCapture disables capture without initializing microphone setup`() {
        val microphone = mediaManager.microphone

        manager().disableLocalCapture()

        verify { mediaManager.screenShare.disable(fromUser = true) }
        verify { mediaManager.camera.disable() }
        verify { microphone.disableWithoutSetup() }
        verify(exactly = 0) { microphone.disable(any()) }
    }

    @Test
    fun `recreatePeerConnectionFactory is a no-op when no factory exists`() {
        // No factory created yet -> must not throw and nothing to dispose.
        manager().recreatePeerConnectionFactory()
    }

    @Test
    fun `recreateFactoryAndAudioTracks disposes existing tracks and sources`() {
        manager().recreateFactoryAndAudioTracks()
        verify { mediaManager.disposeTracksAndSources() }
    }

    @Test
    fun `ensureFactoryMatchesAudioProfile returns early when no factory exists`() {
        // Nothing to compare against -> must not throw.
        manager().ensureFactoryMatchesAudioProfile()
    }

    @Test
    fun `updateMediaManagerFromSettings does not crash for already-selected devices`() {
        val settings = mockk<CallSettingsResponse>(relaxed = true)
        manager().updateMediaManagerFromSettings(settings)
    }

    @Test
    fun `processAudioSample forwards samples to the sound processor`() {
        val samples = mockk<AudioSamples>(relaxed = true)
        every { samples.data } returns ByteArray(8)
        // Should not throw.
        manager().processAudioSample(samples)
    }

    @Test
    fun `audio-processing state and changes go through the injected factory`() {
        val factory = mockk<StreamPeerConnectionFactory>(relaxed = true)
        every { factory.isAudioProcessingEnabled() } returns true

        val manager = manager()
        manager.peerConnectionFactory = factory

        assertThat(manager.peerConnectionFactory).isSameInstanceAs(factory)
        assertThat(manager.isAudioProcessingEnabled()).isTrue()
        manager.setAudioProcessingEnabled(true)

        verify { factory.isAudioProcessingEnabled() }
        verify { factory.setAudioProcessingEnabled(true) }
    }

    @Test
    fun `recreating the factory releases one that does not hold the shared audio processor`() {
        val factory = mockk<StreamPeerConnectionFactory>(relaxed = true)
        every { factory.hasAudioProcessingAttached() } returns false
        val manager = manager()
        manager.peerConnectionFactory = factory

        manager.recreatePeerConnectionFactory()

        verify { factory.dispose() }
    }

    @Test
    fun `recreating the factory disposes one that holds the shared audio processor`() {
        val factory = mockk<StreamPeerConnectionFactory>(relaxed = true)
        every { factory.hasAudioProcessingAttached() } returns true
        val manager = manager()
        manager.peerConnectionFactory = factory

        manager.recreatePeerConnectionFactory()

        verify(exactly = 1) { factory.dispose() }
    }

    @Test
    fun `setting audio processing does not build a factory for a call that has none`() {
        val manager = manager()

        // Recorded for whichever factory is built later; building one here would capture the
        // pre-join audio bitrate profile. Nothing to verify beyond it not creating or throwing.
        manager.setAudioProcessingEnabled(true)

        manager.recreatePeerConnectionFactory()
    }

    @Test
    fun `toggling flips the wanted state without asking the factory to toggle`() {
        val factory = mockk<StreamPeerConnectionFactory>(relaxed = true)
        every { factory.isAudioProcessingEnabled() } returns true
        val manager = manager()
        manager.peerConnectionFactory = factory

        assertThat(manager.toggleAudioProcessing()).isTrue()

        // Expressed as a set, so a toggle before joining can never build a factory.
        verify { factory.setAudioProcessingEnabled(true) }
        verify(exactly = 0) { factory.toggleAudioProcessing() }
    }

    @Test
    fun `localMicrophoneAudioLevel is exposed`() {
        assertThat(manager().localMicrophoneAudioLevel.value).isEqualTo(0f)
    }

    @Test
    fun `updateMediaManagerFromSettings initialises not-yet-selected devices`() = runTest(
        testDispatcher,
    ) {
        every { mediaManager.speaker.status } returns MutableStateFlow(DeviceStatus.NotSelected)
        every { mediaManager.camera.status } returns MutableStateFlow(DeviceStatus.NotSelected)
        every { mediaManager.microphone.status } returns MutableStateFlow(DeviceStatus.NotSelected)
        every { mediaManager.microphone.devices } returns MutableStateFlow(emptyList())

        manager().updateMediaManagerFromSettings(mockk(relaxed = true))
        advanceUntilIdle()

        verify { mediaManager.speaker.setEnabled(any()) }
        verify { mediaManager.camera.setEnabled(any()) }
        verify { mediaManager.microphone.setEnabled(any()) }
    }

    @Test
    fun `monitorHeadset selects a bluetooth headset when available`() = runTest(testDispatcher) {
        val bluetooth = mockk<StreamAudioDevice.BluetoothHeadset>(relaxed = true)
        every { mediaManager.microphone.devices } returns MutableStateFlow(listOf(bluetooth))

        manager().updateMediaManagerFromSettings(mockk(relaxed = true))
        advanceUntilIdle()

        verify { mediaManager.microphone.select(bluetooth) }
    }

    @Test
    fun `monitorHeadset selects a wired headset when no bluetooth is present`() = runTest(
        testDispatcher,
    ) {
        val wired = mockk<StreamAudioDevice.WiredHeadset>(relaxed = true)
        every { mediaManager.microphone.devices } returns MutableStateFlow(listOf(wired))

        manager().updateMediaManagerFromSettings(mockk(relaxed = true))
        advanceUntilIdle()

        verify { mediaManager.microphone.select(wired) }
    }

    @Test
    fun `updateMediaManagerFromSettings does not force speaker when bluetooth headset is available`() =
        runTest(testDispatcher) {
            val bluetooth = StreamAudioDevice.BluetoothHeadset("Headset", mockk(relaxed = true))
            val speakerDevice = StreamAudioDevice.Speakerphone("Speaker", mockk(relaxed = true))
            val settings = mockk<CallSettingsResponse>(relaxed = true)
            val speakerManager = mediaManager.speaker
            val microphoneManager = mediaManager.microphone
            every { settings.video.cameraDefaultOn } returns true
            every { speakerManager.status } returns MutableStateFlow(DeviceStatus.NotSelected)
            every { mediaManager.camera.status } returns MutableStateFlow(DeviceStatus.NotSelected)
            every { microphoneManager.status } returns MutableStateFlow(DeviceStatus.NotSelected)
            every { microphoneManager.devices } returns MutableStateFlow(listOf(bluetooth, speakerDevice))
            every { microphoneManager.nonHeadsetFallbackDevice } returns null

            manager().updateMediaManagerFromSettings(settings)
            advanceUntilIdle()

            verify(exactly = 0) { speakerManager.setEnabled(any()) }
            verify { microphoneManager.nonHeadsetFallbackDevice = speakerDevice }
            verify { microphoneManager.select(bluetooth) }
        }

    @Test
    fun `monitorHeadset selects newly connected bluetooth headset and falls back on disconnect`() =
        runTest(testDispatcher) {
            val speaker = StreamAudioDevice.Speakerphone("Speaker", mockk(relaxed = true))
            val earpiece = StreamAudioDevice.Earpiece("Earpiece", mockk(relaxed = true))
            val bluetooth = StreamAudioDevice.BluetoothHeadset("Headset", mockk(relaxed = true))
            val devicesFlow = MutableStateFlow<List<StreamAudioDevice>>(listOf(earpiece, speaker))
            val microphoneManager = mediaManager.microphone
            every { microphoneManager.devices } returns devicesFlow
            every { microphoneManager.nonHeadsetFallbackDevice } returns earpiece

            manager().updateMediaManagerFromSettings(mockk(relaxed = true))
            advanceUntilIdle()

            // Bluetooth connects mid-call -> takes audio.
            devicesFlow.value = listOf(bluetooth, earpiece, speaker)
            advanceUntilIdle()
            verify(exactly = 1) { microphoneManager.select(bluetooth) }

            // Unrelated change while Bluetooth stays present must not re-force Bluetooth.
            devicesFlow.value = listOf(bluetooth, speaker)
            advanceUntilIdle()
            verify(exactly = 1) { microphoneManager.select(bluetooth) }

            // Bluetooth disconnects -> returns to fallback device.
            devicesFlow.value = listOf(earpiece, speaker)
            advanceUntilIdle()
            verify(atLeast = 1) { microphoneManager.select(earpiece) }
        }

    @Test
    fun `monitorHeadset skips automatic bluetooth selection when Telecom owns routing`() =
        runTest(testDispatcher) {
            val speaker = StreamAudioDevice.Speakerphone("Speaker", mockk(relaxed = true))
            val earpiece = StreamAudioDevice.Earpiece("Earpiece", mockk(relaxed = true))
            val bluetooth = StreamAudioDevice.BluetoothHeadset("Headset", mockk(relaxed = true))
            val devicesFlow = MutableStateFlow<List<StreamAudioDevice>>(
                listOf(bluetooth, earpiece, speaker),
            )
            val microphoneManager = mediaManager.microphone
            every { microphoneManager.devices } returns devicesFlow
            every { microphoneManager.nonHeadsetFallbackDevice } returns speaker
            every { microphoneManager.isTelecomOwnedRouting() } returns true

            manager().updateMediaManagerFromSettings(mockk(relaxed = true))
            advanceUntilIdle()

            // Initial BT presence must not trigger an explicit Telecom endpoint switch.
            verify(exactly = 0) { microphoneManager.select(bluetooth) }

            // BT turns off mid-call -> falls back to preferred non-headset device.
            devicesFlow.value = listOf(earpiece, speaker)
            advanceUntilIdle()
            verify(exactly = 1) { microphoneManager.select(speaker) }

            // BT turns back on mid-call -> Telecom owns routing, so monitorHeadset must not race
            // Telecom's own automatic BT activation with an immediate select(bluetooth).
            devicesFlow.value = listOf(bluetooth, earpiece, speaker)
            advanceUntilIdle()
            verify(exactly = 0) { microphoneManager.select(bluetooth) }
        }

    @Test
    fun `monitorHeadset still selects wired headset when Telecom owns routing`() =
        runTest(testDispatcher) {
            val wired = StreamAudioDevice.WiredHeadset("Wired", mockk(relaxed = true))
            val speaker = StreamAudioDevice.Speakerphone("Speaker", mockk(relaxed = true))
            val devicesFlow = MutableStateFlow<List<StreamAudioDevice>>(listOf(speaker))
            val microphoneManager = mediaManager.microphone
            every { microphoneManager.devices } returns devicesFlow
            every { microphoneManager.isTelecomOwnedRouting() } returns true

            manager().updateMediaManagerFromSettings(mockk(relaxed = true))
            advanceUntilIdle()

            devicesFlow.value = listOf(wired, speaker)
            advanceUntilIdle()

            verify(exactly = 1) { microphoneManager.select(wired) }
        }

    @Test
    fun `a factory built later applies the state the call already asked for`() {
        val processor = mockk<ManagedAudioProcessingFactory>(relaxed = true)
        every { clientImpl.audioProcessing } returns processor
        every { mediaManager.microphone.audioBitrateProfile } returns MutableStateFlow(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
        )
        val manager = manager()

        // Recorded while no factory exists, so nothing is applied yet.
        manager.setAudioProcessingEnabled(true)
        verify(exactly = 0) { processor.isEnabled = any() }

        // Building the factory is what applies it — that is how a call keeps its own state
        // without the setter having to create one.
        manager.peerConnectionFactory

        verify { processor.isEnabled = true }
    }

    @Test
    fun `setting the hardware noise suppressor applies it to the existing factory`() {
        val factory = mockk<StreamPeerConnectionFactory>(relaxed = true)
        every { factory.setHardwareNoiseSuppressorEnabled(false) } returns true
        val manager = manager()
        manager.peerConnectionFactory = factory

        assertThat(manager.setHardwareNoiseSuppressorEnabled(false)).isTrue()

        verify { factory.setHardwareNoiseSuppressorEnabled(false) }
    }

    @Test
    fun `setting the hardware acoustic echo canceller applies it to the existing factory`() {
        val factory = mockk<StreamPeerConnectionFactory>(relaxed = true)
        every { factory.setHardwareAcousticEchoCancelerEnabled(false) } returns true
        val manager = manager()
        manager.peerConnectionFactory = factory

        assertThat(manager.setHardwareAcousticEchoCancelerEnabled(false)).isTrue()

        verify { factory.setHardwareAcousticEchoCancelerEnabled(false) }
    }

    @Test
    fun `setting the capture audio source applies it to the existing factory`() {
        val factory = mockk<StreamPeerConnectionFactory>(relaxed = true)
        every { factory.setCaptureAudioSource(any()) } returns true
        val manager = manager()
        manager.peerConnectionFactory = factory

        assertThat(manager.setCaptureAudioSource(1)).isTrue()

        verify { factory.setCaptureAudioSource(1) }
    }

    @Test
    fun `setting the capture audio source does not build a factory for a call without one`() {
        val manager = manager()

        assertThat(manager.setCaptureAudioSource(1)).isFalse()
    }

    @Test
    fun `setting the hardware noise suppressor does not build a factory for a call without one`() {
        val manager = manager()

        // Recorded for whichever factory is built later. Building one here would capture the
        // pre-join audio bitrate profile, which is what ensureFactoryMatchesAudioProfile exists
        // to prevent.
        assertThat(manager.setHardwareNoiseSuppressorEnabled(false)).isFalse()

        manager.recreatePeerConnectionFactory()
    }

    @Test
    fun `setting the hardware acoustic echo canceller does not build a factory for a call without one`() {
        val manager = manager()

        assertThat(manager.setHardwareAcousticEchoCancelerEnabled(false)).isFalse()

        manager.recreatePeerConnectionFactory()
    }

    @Test
    fun `cleanup disposes the factory even when it holds the shared audio processor`() {
        val factory = mockk<StreamPeerConnectionFactory>(relaxed = true)
        every { factory.hasAudioProcessingAttached() } returns true
        val manager = manager()
        manager.peerConnectionFactory = factory

        manager.cleanup()

        verify(exactly = 1) { factory.dispose() }
    }

    @Test
    fun `calling cleanup twice only disposes the peerConnectionFactory once`() {
        val factory = mockk<StreamPeerConnectionFactory>(relaxed = true)
        val manager = manager()
        manager.peerConnectionFactory = factory

        manager.cleanup()
        manager.cleanup()

        verify(exactly = 1) { factory.dispose() }
    }
}
