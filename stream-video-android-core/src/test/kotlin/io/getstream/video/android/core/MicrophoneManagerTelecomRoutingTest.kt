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
import io.getstream.video.android.core.audio.AudioSwitchDecorator
import io.getstream.video.android.core.audio.StreamAudioDevice
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.JetpackTelecomRepository
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCall
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCallAction
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
internal class MicrophoneManagerTelecomRoutingTest {

    private val audioUsageProvider = { AudioAttributes.USAGE_VOICE_COMMUNICATION }

    @Test
    fun `setup skips AudioSwitch and populates devices from Telecom when already registered`() = runTest {
        mockkConstructor(AudioSwitchDecorator::class)
        try {
            val bt =
                endpoint(
                    CallEndpointCompat.TYPE_BLUETOOTH,
                    "Headset Pro",
                    "11111111-1111-1111-1111-111111111111",
                )
            val speaker =
                endpoint(
                    CallEndpointCompat.TYPE_SPEAKER,
                    "Speaker",
                    "22222222-2222-2222-2222-222222222222",
                )
            val earpiece =
                endpoint(
                    CallEndpointCompat.TYPE_EARPIECE,
                    "Earpiece",
                    "33333333-3333-3333-3333-333333333333",
                )
            val registered = registeredCall(
                currentEndpoint = bt,
                availableEndpoints = listOf(speaker, earpiece, bt),
            )
            val currentCall = MutableStateFlow<TelecomCall>(registered)
            val fixture = createFixture(scope = this, currentCall = currentCall)

            var callbackInvocations = 0
            fixture.microphone.setup(onAudioDevicesUpdate = { callbackInvocations++ })
            runCurrent()

            verify(exactly = 0) { anyConstructed<AudioSwitchDecorator>().start() }
            // This call never started AudioSwitch, so it must not clear a communication device
            // another call in the same process may own.
            verify(exactly = 0) { fixture.audioManager.clearCommunicationDevice() }
            assertEquals(1, callbackInvocations)
            assertEquals(
                listOf(
                    StreamAudioDevice.BluetoothHeadset::class.java,
                    StreamAudioDevice.Earpiece::class.java,
                    StreamAudioDevice.Speakerphone::class.java,
                ),
                fixture.microphone.devices.value.map { it::class.java },
            )
            assertEquals("Headset Pro", fixture.microphone.selectedDevice.value?.name)
            assertTrue(
                fixture.microphone.selectedDevice.value is StreamAudioDevice.BluetoothHeadset,
            )

            // Selecting Speaker routes through Telecom only, never AudioSwitch.
            val speakerDevice = fixture.microphone.devices.value.first { it is StreamAudioDevice.Speakerphone }
            fixture.microphone.select(speakerDevice)
            runCurrent()

            verify(exactly = 0) { anyConstructed<AudioSwitchDecorator>().selectDevice(any()) }
            assertEquals(
                TelecomCallAction.SwitchAudioEndpoint(speaker.identifier),
                registered.actionSource.tryReceive().getOrNull(),
            )

            fixture.microphone.cleanup()
        } finally {
            unmockkConstructor(AudioSwitchDecorator::class)
        }
    }

    @Test
    fun `setup waits for first non-empty Telecom endpoints before invoking callback`() = runTest {
        mockkConstructor(AudioSwitchDecorator::class)
        try {
            val bt =
                endpoint(
                    CallEndpointCompat.TYPE_BLUETOOTH,
                    "Headset",
                    "11111111-1111-1111-1111-111111111111",
                )
            val registered =
                registeredCall(currentEndpoint = null, availableEndpoints = emptyList())
            val currentCall = MutableStateFlow<TelecomCall>(registered)
            val fixture = createFixture(scope = this, currentCall = currentCall)

            var callbackInvocations = 0
            fixture.microphone.setup(onAudioDevicesUpdate = { callbackInvocations++ })
            runCurrent()
            assertEquals(0, callbackInvocations)

            currentCall.value = registered.copy(
                currentCallEndpoint = bt,
                availableCallEndpoints = listOf(bt),
            )
            runCurrent()

            assertEquals(1, callbackInvocations)
            assertEquals(1, fixture.microphone.devices.value.size)
            assertEquals("Headset", fixture.microphone.selectedDevice.value?.name)

            fixture.microphone.cleanup()
        } finally {
            unmockkConstructor(AudioSwitchDecorator::class)
        }
    }

    @Test
    fun `empty Telecom registration keeps the AudioSwitch device list until endpoints arrive`() = runTest {
        mockkConstructor(AudioSwitchDecorator::class)
        try {
            every { anyConstructed<AudioSwitchDecorator>().start() } returns Unit
            stubAudioSwitchStop()

            val currentCall = MutableStateFlow<TelecomCall>(TelecomCall.None)
            val fixture =
                createFixture(scope = this, currentCall = currentCall, attachRepoInitially = false)
            fixture.microphone.setup()
            runCurrent()

            val audioSwitchDevices = listOf(
                StreamAudioDevice.BluetoothHeadset("Headset"),
                StreamAudioDevice.Earpiece(),
            )
            val devicesField = MicrophoneManager::class.java.getDeclaredField("_devices")
            devicesField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            (devicesField.get(fixture.microphone) as MutableStateFlow<List<StreamAudioDevice>>).value =
                audioSwitchDevices

            val registered =
                registeredCall(currentEndpoint = null, availableEndpoints = emptyList())
            currentCall.value = registered
            fixture.notifyRepoAttached()
            runCurrent()

            assertEquals(audioSwitchDevices, fixture.microphone.devices.value)

            val bt = endpoint(
                CallEndpointCompat.TYPE_BLUETOOTH,
                "Headset",
                "11111111-1111-1111-1111-111111111111",
            )
            currentCall.value = registered.copy(
                currentCallEndpoint = bt,
                availableCallEndpoints = listOf(bt),
            )
            runCurrent()

            assertEquals("Headset", fixture.microphone.selectedDevice.value?.name)
            fixture.microphone.cleanup()
        } finally {
            unmockkConstructor(AudioSwitchDecorator::class)
        }
    }

    @Test
    fun `late Telecom registration stops AudioSwitch without releasing active routing and releases on leave`() = runTest {
        mockkConstructor(AudioSwitchDecorator::class)
        try {
            every { anyConstructed<AudioSwitchDecorator>().start() } returns Unit
            every { anyConstructed<AudioSwitchDecorator>().stop() } returns Unit
            stubAudioSwitchStop()

            val currentCall = MutableStateFlow<TelecomCall>(TelecomCall.None)
            val fixture =
                createFixture(scope = this, currentCall = currentCall, attachRepoInitially = false)

            fixture.microphone.setup()
            runCurrent()
            verify(exactly = 1) { anyConstructed<AudioSwitchDecorator>().start() }
            assertFalse(fixture.microphone.isTelecomOwnedRouting())

            // Outgoing call registers with Telecom after setup() already ran (e.g. joinAndRing).
            val bt =
                endpoint(
                    CallEndpointCompat.TYPE_BLUETOOTH,
                    "Headset",
                    "11111111-1111-1111-1111-111111111111",
                )
            val speaker =
                endpoint(
                    CallEndpointCompat.TYPE_SPEAKER,
                    "Speaker",
                    "22222222-2222-2222-2222-222222222222",
                )
            currentCall.value = registeredCall(currentEndpoint = bt, availableEndpoints = listOf(bt, speaker))
            fixture.notifyRepoAttached()
            runCurrent()

            verify(exactly = 1) {
                anyConstructed<AudioSwitchDecorator>().stop(
                    releaseActiveAudioRouting = false,
                    afterStop = any(),
                )
            }
            verify(exactly = 0) { anyConstructed<AudioSwitchDecorator>().stop() }
            assertTrue(fixture.microphone.isTelecomOwnedRouting())
            assertEquals("Headset", fixture.microphone.selectedDevice.value?.name)
            assertEquals(2, fixture.microphone.devices.value.size)
            verify(exactly = 1) { fixture.audioManager.clearCommunicationDevice() }
            verify(exactly = 0) { fixture.audioManager.abandonAudioFocusRequest(any()) }
            verify(exactly = 0) { fixture.audioManager.mode = AudioManager.MODE_NORMAL }

            // On leave, stopAudioRouting() releases the handed-off AudioSwitch's deferred audio
            // focus, audio mode, and communication device exactly once. It must not clear the
            // communication device again itself.
            fixture.microphone.stopAudioRouting()
            verify(exactly = 1) { anyConstructed<AudioSwitchDecorator>().stop() }
            verify(exactly = 1) { fixture.audioManager.clearCommunicationDevice() }

            // Subsequent cleanup() after stopAudioRouting() must not double-release.
            fixture.microphone.cleanup()
            verify(exactly = 1) { anyConstructed<AudioSwitchDecorator>().stop() }
        } finally {
            unmockkConstructor(AudioSwitchDecorator::class)
        }
    }

    @Test
    fun `late Telecom registration then cleanup without releasing audio routing drops handed-off handler`() = runTest {
        mockkConstructor(AudioSwitchDecorator::class)
        try {
            every { anyConstructed<AudioSwitchDecorator>().start() } returns Unit
            every { anyConstructed<AudioSwitchDecorator>().stop() } returns Unit
            stubAudioSwitchStop()

            val currentCall = MutableStateFlow<TelecomCall>(TelecomCall.None)
            val fixture =
                createFixture(scope = this, currentCall = currentCall, attachRepoInitially = false)

            fixture.microphone.setup()
            runCurrent()

            val bt =
                endpoint(
                    CallEndpointCompat.TYPE_BLUETOOTH,
                    "Headset",
                    "11111111-1111-1111-1111-111111111111",
                )
            currentCall.value = registeredCall(currentEndpoint = bt, availableEndpoints = listOf(bt))
            fixture.notifyRepoAttached()
            runCurrent()

            verify(exactly = 1) {
                anyConstructed<AudioSwitchDecorator>().stop(
                    releaseActiveAudioRouting = false,
                    afterStop = any(),
                )
            }
            verify(exactly = 1) { fixture.audioManager.clearCommunicationDevice() }

            // When another call owns process-wide audio routing, cleanup(releaseAudioRouting = false)
            // must abandon the handed-off AudioSwitch's own focus without releasing active routing
            // and must not clear the communication device. That API is per uid, so a second clear
            // would steal the call that now owns routing.
            fixture.microphone.cleanup(releaseAudioRouting = false)
            verify(exactly = 0) { anyConstructed<AudioSwitchDecorator>().stop() }
            verify(exactly = 1) {
                anyConstructed<AudioSwitchDecorator>().stopAbandoningOwnFocusKeepingRoute()
            }
            verify(exactly = 1) { fixture.audioManager.clearCommunicationDevice() }

            // A later full cleanup must also stay a no-op since the handle was discarded.
            fixture.microphone.cleanup(releaseAudioRouting = true)
            verify(exactly = 0) { anyConstructed<AudioSwitchDecorator>().stop() }
            verify(exactly = 1) {
                anyConstructed<AudioSwitchDecorator>().stopAbandoningOwnFocusKeepingRoute()
            }
        } finally {
            unmockkConstructor(AudioSwitchDecorator::class)
        }
    }

    @Test
    fun `AudioSwitchController releases real AudioSwitch audio focus mode and communication device on leave after handoff`() {
        val context = mockk<Context>(relaxed = true)
        val audioManager = mockk<AudioManager>(relaxed = true)
        val speakerInfo = mockk<android.media.AudioDeviceInfo>(relaxed = true) {
            every { type } returns android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            every { id } returns 42
        }
        var currentMode = AudioManager.MODE_NORMAL
        every { audioManager.mode } answers { currentMode }
        every { audioManager.mode = any() } answers { currentMode = firstArg() }
        every { audioManager.availableCommunicationDevices } returns listOf(speakerInfo)
        every { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) } returns arrayOf(speakerInfo)
        every { audioManager.setCommunicationDevice(speakerInfo) } returns true
        every { audioManager.requestAudioFocus(any<android.media.AudioFocusRequest>()) } returns
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        every { context.applicationContext } returns context
        every { context.getSystemService(Context.AUDIO_SERVICE) } returns audioManager
        every { context.getSystemService(AudioManager::class.java) } returns audioManager
        every { context.getSystemServiceName(AudioManager::class.java) } returns Context.AUDIO_SERVICE
        every { context.packageManager.hasSystemFeature(any()) } returns true

        val controller = io.getstream.video.android.core.audio.AudioSwitchController(
            context = context,
            preferredDeviceList = listOf(StreamAudioDevice.Speakerphone::class.java),
            audioDeviceChangeListener = { _, _ -> },
        )

        // Simulate joinAndRing: AudioSwitch starts and activates before Telecom registers.
        controller.start()
        controller.selectDevice(StreamAudioDevice.Speakerphone())
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, currentMode)
        verify(
            exactly = 1,
        ) { audioManager.requestAudioFocus(any<android.media.AudioFocusRequest>()) }
        verify(exactly = 1) { audioManager.setCommunicationDevice(speakerInfo) }

        // Telecom handoff stops listeners without tearing down active routing mid-call.
        controller.stop(releaseActiveAudioRouting = false)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, currentMode)
        verify(exactly = 0) { audioManager.clearCommunicationDevice() }
        verify(exactly = 0) { audioManager.abandonAudioFocusRequest(any()) }

        // Call leave releases deferred AudioSwitch audio focus, mode, and communication device.
        controller.stop()
        assertEquals(AudioManager.MODE_NORMAL, currentMode)
        verify(exactly = 1) { audioManager.clearCommunicationDevice() }
        verify(exactly = 1) { audioManager.abandonAudioFocusRequest(any()) }
    }

    @Test
    fun `non-owning cleanup abandons deferred AudioSwitch focus without restoring mode or route`() {
        val context = mockk<Context>(relaxed = true)
        val audioManager = mockk<AudioManager>(relaxed = true)
        val speakerInfo = mockk<android.media.AudioDeviceInfo>(relaxed = true) {
            every { type } returns android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            every { id } returns 42
        }
        var currentMode = AudioManager.MODE_NORMAL
        every { audioManager.mode } answers { currentMode }
        every { audioManager.mode = any() } answers { currentMode = firstArg() }
        every { audioManager.availableCommunicationDevices } returns listOf(speakerInfo)
        every { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) } returns arrayOf(speakerInfo)
        every { audioManager.setCommunicationDevice(speakerInfo) } returns true
        every { audioManager.requestAudioFocus(any<android.media.AudioFocusRequest>()) } returns
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        every { context.applicationContext } returns context
        every { context.getSystemService(Context.AUDIO_SERVICE) } returns audioManager
        every { context.getSystemService(AudioManager::class.java) } returns audioManager
        every { context.getSystemServiceName(AudioManager::class.java) } returns Context.AUDIO_SERVICE
        every { context.packageManager.hasSystemFeature(any()) } returns true

        val controller = io.getstream.video.android.core.audio.AudioSwitchController(
            context = context,
            preferredDeviceList = listOf(StreamAudioDevice.Speakerphone::class.java),
            audioDeviceChangeListener = { _, _ -> },
        )

        controller.start()
        controller.selectDevice(StreamAudioDevice.Speakerphone())
        controller.stop(releaseActiveAudioRouting = false)
        verify(exactly = 0) { audioManager.abandonAudioFocusRequest(any()) }

        // The non-owning call is discarded after this, so a later full stop will not run.
        controller.stopAbandoningOwnFocusKeepingRoute()

        assertEquals(AudioManager.MODE_IN_COMMUNICATION, currentMode)
        verify(exactly = 0) { audioManager.clearCommunicationDevice() }
        verify(exactly = 1) { audioManager.abandonAudioFocusRequest(any()) }

        controller.stop()
        verify(exactly = 1) { audioManager.abandonAudioFocusRequest(any()) }
        verify(exactly = 0) { audioManager.mode = AudioManager.MODE_NORMAL }
    }

    @Test
    fun `deferred AudioSwitch release still restores focus and mode after the communication device was cleared`() {
        val context = mockk<Context>(relaxed = true)
        val audioManager = mockk<AudioManager>(relaxed = true)
        val speakerInfo = mockk<android.media.AudioDeviceInfo>(relaxed = true) {
            every { type } returns android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            every { id } returns 42
        }
        var currentMode = AudioManager.MODE_NORMAL
        every { audioManager.mode } answers { currentMode }
        every { audioManager.mode = any() } answers { currentMode = firstArg() }
        every { audioManager.availableCommunicationDevices } returns listOf(speakerInfo)
        every { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) } returns arrayOf(speakerInfo)
        every { audioManager.setCommunicationDevice(speakerInfo) } returns true
        every { audioManager.requestAudioFocus(any<android.media.AudioFocusRequest>()) } returns
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        every { context.applicationContext } returns context
        every { context.getSystemService(Context.AUDIO_SERVICE) } returns audioManager
        every { context.getSystemService(AudioManager::class.java) } returns audioManager
        every { context.getSystemServiceName(AudioManager::class.java) } returns Context.AUDIO_SERVICE
        every { context.packageManager.hasSystemFeature(any()) } returns true

        val controller = io.getstream.video.android.core.audio.AudioSwitchController(
            context = context,
            preferredDeviceList = listOf(StreamAudioDevice.Speakerphone::class.java),
            audioDeviceChangeListener = { _, _ -> },
        )

        controller.start()
        controller.selectDevice(StreamAudioDevice.Speakerphone())
        verify(exactly = 1) { audioManager.setCommunicationDevice(speakerInfo) }

        controller.stop(releaseActiveAudioRouting = false)
        verify(exactly = 0) { audioManager.clearCommunicationDevice() }
        verify(exactly = 0) { audioManager.abandonAudioFocusRequest(any()) }
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, currentMode)

        // Same call the Telecom handoff makes. A later full release must still restore.
        audioManager.clearCommunicationDevice()
        controller.stop()

        assertEquals(AudioManager.MODE_NORMAL, currentMode)
        verify(exactly = 2) { audioManager.clearCommunicationDevice() }
        verify(exactly = 1) { audioManager.abandonAudioFocusRequest(any()) }
    }

    @Test
    fun `Telecom handoff after AudioSwitch sets a communication device clears it once without releasing focus or mode`() =
        runTest {
            mockkConstructor(AudioSwitchDecorator::class)
            try {
                every { anyConstructed<AudioSwitchDecorator>().start() } returns Unit
                every { anyConstructed<AudioSwitchDecorator>().stop() } returns Unit
                stubAudioSwitchStop()

                val currentCall = MutableStateFlow<TelecomCall>(TelecomCall.None)
                val fixture = createFixture(
                    scope = this,
                    currentCall = currentCall,
                    attachRepoInitially = false,
                )
                val audioManager = fixture.audioManager
                val speakerInfo = mockk<android.media.AudioDeviceInfo>(relaxed = true) {
                    every { type } returns android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    every { id } returns 42
                }
                var currentMode = AudioManager.MODE_NORMAL
                every { audioManager.mode } answers { currentMode }
                every { audioManager.mode = any() } answers { currentMode = firstArg() }
                every { audioManager.availableCommunicationDevices } returns listOf(speakerInfo)
                every { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) } returns arrayOf(
                    speakerInfo,
                )
                every { audioManager.setCommunicationDevice(speakerInfo) } returns true
                every { audioManager.requestAudioFocus(any<android.media.AudioFocusRequest>()) } returns
                    AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                every { fixture.context.applicationContext } returns fixture.context
                every { fixture.context.packageManager.hasSystemFeature(any()) } returns true

                val controller = io.getstream.video.android.core.audio.AudioSwitchController(
                    context = fixture.context,
                    preferredDeviceList = listOf(StreamAudioDevice.Speakerphone::class.java),
                    audioDeviceChangeListener = { _, _ -> },
                )
                controller.start()
                controller.selectDevice(StreamAudioDevice.Speakerphone())
                assertEquals(AudioManager.MODE_IN_COMMUNICATION, currentMode)
                verify(exactly = 1) { audioManager.setCommunicationDevice(speakerInfo) }
                verify(exactly = 0) { audioManager.clearCommunicationDevice() }

                fixture.microphone.setup()
                runCurrent()

                val speaker = endpoint(
                    CallEndpointCompat.TYPE_SPEAKER,
                    "Speaker",
                    "22222222-2222-2222-2222-222222222222",
                )
                currentCall.value = registeredCall(
                    currentEndpoint = speaker,
                    availableEndpoints = listOf(speaker),
                )
                fixture.notifyRepoAttached()
                runCurrent()

                verify(exactly = 1) {
                    anyConstructed<AudioSwitchDecorator>().stop(
                        releaseActiveAudioRouting = false,
                        afterStop = any(),
                    )
                }
                verify(exactly = 0) { anyConstructed<AudioSwitchDecorator>().stop() }
                verify(exactly = 1) { audioManager.clearCommunicationDevice() }
                verify(exactly = 0) { audioManager.abandonAudioFocusRequest(any()) }
                verify(exactly = 0) { audioManager.mode = AudioManager.MODE_NORMAL }
                assertEquals(AudioManager.MODE_IN_COMMUNICATION, currentMode)
                assertTrue(fixture.microphone.isTelecomOwnedRouting())
                assertEquals("Speaker", fixture.microphone.selectedDevice.value?.name)

                controller.stop()
                assertEquals(AudioManager.MODE_NORMAL, currentMode)
                verify(exactly = 2) { audioManager.clearCommunicationDevice() }
                verify(exactly = 1) { audioManager.abandonAudioFocusRequest(any()) }

                fixture.microphone.stopAudioRouting()
                verify(exactly = 1) { anyConstructed<AudioSwitchDecorator>().stop() }
                verify(exactly = 2) { audioManager.clearCommunicationDevice() }
            } finally {
                unmockkConstructor(AudioSwitchDecorator::class)
            }
        }

    @Test
    fun `a no-op clearCommunicationDevice does not fail the Telecom handoff`() = runTest {
        mockkConstructor(AudioSwitchDecorator::class)
        try {
            every { anyConstructed<AudioSwitchDecorator>().start() } returns Unit
            stubAudioSwitchStop()
            val currentCall = MutableStateFlow<TelecomCall>(TelecomCall.None)
            val fixture = createFixture(
                scope = this,
                currentCall = currentCall,
                attachRepoInitially = false,
            )
            every { fixture.audioManager.clearCommunicationDevice() } answers { }

            fixture.microphone.setup()
            runCurrent()

            val speaker = endpoint(
                CallEndpointCompat.TYPE_SPEAKER,
                "Speaker",
                "22222222-2222-2222-2222-222222222222",
            )
            currentCall.value = registeredCall(
                currentEndpoint = speaker,
                availableEndpoints = listOf(speaker),
            )
            fixture.notifyRepoAttached()
            runCurrent()

            verify(exactly = 1) { fixture.audioManager.clearCommunicationDevice() }
            verify(exactly = 1) {
                anyConstructed<AudioSwitchDecorator>().stop(
                    releaseActiveAudioRouting = false,
                    afterStop = any(),
                )
            }
            assertTrue(fixture.microphone.isTelecomOwnedRouting())
            assertEquals("Speaker", fixture.microphone.selectedDevice.value?.name)
            verify(exactly = 0) { fixture.audioManager.abandonAudioFocusRequest(any()) }
            verify(exactly = 0) { fixture.audioManager.mode = AudioManager.MODE_NORMAL }
            fixture.microphone.cleanup()
        } finally {
            unmockkConstructor(AudioSwitchDecorator::class)
        }
    }

    @Test
    fun `a thrown clearCommunicationDevice still detaches AudioSwitch and keeps the handed-off handle`() =
        runTest {
            mockkConstructor(AudioSwitchDecorator::class)
            try {
                every { anyConstructed<AudioSwitchDecorator>().start() } returns Unit
                every { anyConstructed<AudioSwitchDecorator>().stop() } returns Unit
                stubAudioSwitchStop()
                val currentCall = MutableStateFlow<TelecomCall>(TelecomCall.None)
                val fixture = createFixture(
                    scope = this,
                    currentCall = currentCall,
                    attachRepoInitially = false,
                )
                every { fixture.audioManager.clearCommunicationDevice() } throws
                    IllegalStateException("clear failed")

                fixture.microphone.setup()
                runCurrent()

                val speaker = endpoint(
                    CallEndpointCompat.TYPE_SPEAKER,
                    "Speaker",
                    "22222222-2222-2222-2222-222222222222",
                )
                currentCall.value = registeredCall(
                    currentEndpoint = speaker,
                    availableEndpoints = listOf(speaker),
                )
                fixture.notifyRepoAttached()
                runCurrent()

                verify(exactly = 1) {
                    anyConstructed<AudioSwitchDecorator>().stop(
                        releaseActiveAudioRouting = false,
                        afterStop = any(),
                    )
                }
                assertEquals("Speaker", fixture.microphone.selectedDevice.value?.name)
                assertTrue(fixture.microphone.isTelecomOwnedRouting())

                fixture.microphone.stopAudioRouting()
                verify(exactly = 1) { anyConstructed<AudioSwitchDecorator>().stop() }
            } finally {
                unmockkConstructor(AudioSwitchDecorator::class)
            }
        }

    @Test
    fun `cleanup without releasing audio routing does not clear the communication device`() = runTest {
        mockkConstructor(AudioSwitchDecorator::class)
        try {
            every { anyConstructed<AudioSwitchDecorator>().start() } returns Unit
            every { anyConstructed<AudioSwitchDecorator>().stop() } returns Unit
            stubAudioSwitchStop()
            val currentCall = MutableStateFlow<TelecomCall>(TelecomCall.None)
            val fixture = createFixture(
                scope = this,
                currentCall = currentCall,
                attachRepoInitially = false,
            )

            fixture.microphone.setup()
            runCurrent()
            fixture.microphone.cleanup(releaseAudioRouting = false)

            verify(exactly = 1) {
                anyConstructed<AudioSwitchDecorator>().stopAbandoningOwnFocusKeepingRoute()
            }
            verify(exactly = 0) {
                anyConstructed<AudioSwitchDecorator>().stop(releaseActiveAudioRouting = false)
            }
            verify(exactly = 0) { anyConstructed<AudioSwitchDecorator>().stop() }
            verify(exactly = 0) { fixture.audioManager.clearCommunicationDevice() }
        } finally {
            unmockkConstructor(AudioSwitchDecorator::class)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.R])
    fun `Telecom handoff below API 31 does not clear the communication device`() = runTest {
        mockkConstructor(AudioSwitchDecorator::class)
        try {
            every { anyConstructed<AudioSwitchDecorator>().start() } returns Unit
            stubAudioSwitchStop()
            val currentCall = MutableStateFlow<TelecomCall>(TelecomCall.None)
            val fixture = createFixture(
                scope = this,
                currentCall = currentCall,
                attachRepoInitially = false,
            )

            fixture.microphone.setup()
            runCurrent()
            val speaker = endpoint(
                CallEndpointCompat.TYPE_SPEAKER,
                "Speaker",
                "22222222-2222-2222-2222-222222222222",
            )
            currentCall.value = registeredCall(
                currentEndpoint = speaker,
                availableEndpoints = listOf(speaker),
            )
            fixture.notifyRepoAttached()
            runCurrent()

            verify(exactly = 1) {
                anyConstructed<AudioSwitchDecorator>().stop(
                    releaseActiveAudioRouting = false,
                    afterStop = any(),
                )
            }
            // This SDK has no clearCommunicationDevice(). Invoking it would throw out of the
            // handoff; completing with the endpoint applied is the assertion that we did not.
            assertTrue(fixture.microphone.isTelecomOwnedRouting())
            assertEquals("Speaker", fixture.microphone.selectedDevice.value?.name)
            fixture.microphone.cleanup()
        } finally {
            unmockkConstructor(AudioSwitchDecorator::class)
        }
    }

    @Test
    fun `re-registering Telecom without an active AudioSwitch does not clear the communication device again`() =
        runTest {
            mockkConstructor(AudioSwitchDecorator::class)
            try {
                every { anyConstructed<AudioSwitchDecorator>().start() } returns Unit
                every { anyConstructed<AudioSwitchDecorator>().stop() } returns Unit
                stubAudioSwitchStop()
                val currentCall = MutableStateFlow<TelecomCall>(TelecomCall.None)
                val fixture = createFixture(
                    scope = this,
                    currentCall = currentCall,
                    attachRepoInitially = false,
                )

                fixture.microphone.setup()
                runCurrent()
                val speaker = endpoint(
                    CallEndpointCompat.TYPE_SPEAKER,
                    "Speaker",
                    "22222222-2222-2222-2222-222222222222",
                )
                val firstRegistered = registeredCall(
                    currentEndpoint = speaker,
                    availableEndpoints = listOf(speaker),
                )
                currentCall.value = firstRegistered
                fixture.notifyRepoAttached()
                runCurrent()
                verify(exactly = 1) { fixture.audioManager.clearCommunicationDevice() }

                currentCall.value = TelecomCall.Unregistered(
                    id = firstRegistered.id,
                    callAttributes = firstRegistered.callAttributes,
                    disconnectCause = android.telecom.DisconnectCause(
                        android.telecom.DisconnectCause.LOCAL,
                    ),
                )
                runCurrent()

                currentCall.value = registeredCall(
                    currentEndpoint = speaker,
                    availableEndpoints = listOf(speaker),
                )
                runCurrent()
                verify(exactly = 1) { fixture.audioManager.clearCommunicationDevice() }
                fixture.microphone.cleanup()
            } finally {
                unmockkConstructor(AudioSwitchDecorator::class)
            }
        }

    @Test
    fun `external Telecom endpoint change updates selectedDevice and speaker status`() = runTest {
        mockkConstructor(AudioSwitchDecorator::class)
        try {
            val bt =
                endpoint(
                    CallEndpointCompat.TYPE_BLUETOOTH,
                    "Headset",
                    "11111111-1111-1111-1111-111111111111",
                )
            val speaker =
                endpoint(
                    CallEndpointCompat.TYPE_SPEAKER,
                    "Speaker",
                    "22222222-2222-2222-2222-222222222222",
                )
            val registered =
                registeredCall(currentEndpoint = bt, availableEndpoints = listOf(bt, speaker))
            val currentCall = MutableStateFlow<TelecomCall>(registered)
            val fixture = createFixture(scope = this, currentCall = currentCall)

            fixture.microphone.setup()
            runCurrent()
            assertEquals(DeviceStatus.NotSelected, fixture.speakerStatus.value)

            // OS switches call audio to Speaker.
            currentCall.value = registered.copy(currentCallEndpoint = speaker)
            runCurrent()
            assertTrue(fixture.microphone.selectedDevice.value is StreamAudioDevice.Speakerphone)
            assertEquals(DeviceStatus.Enabled, fixture.speakerStatus.value)

            // OS switches back to Bluetooth.
            currentCall.value = registered.copy(currentCallEndpoint = bt)
            runCurrent()
            assertTrue(
                fixture.microphone.selectedDevice.value is StreamAudioDevice.BluetoothHeadset,
            )
            assertEquals(DeviceStatus.Disabled, fixture.speakerStatus.value)

            fixture.microphone.cleanup()
        } finally {
            unmockkConstructor(AudioSwitchDecorator::class)
        }
    }

    @Test
    fun `selecting one of multiple bluetooth endpoints targets the matching endpoint id`() = runTest {
        val watch =
            endpoint(
                CallEndpointCompat.TYPE_BLUETOOTH,
                "Watch",
                "11111111-1111-1111-1111-111111111111",
            )
        val earbuds =
            endpoint(
                CallEndpointCompat.TYPE_BLUETOOTH,
                "Earbuds",
                "22222222-2222-2222-2222-222222222222",
            )
        val registered =
            registeredCall(currentEndpoint = watch, availableEndpoints = listOf(watch, earbuds))
        val currentCall = MutableStateFlow<TelecomCall>(registered)
        val fixture = createFixture(scope = this, currentCall = currentCall)

        fixture.microphone.select(
            StreamAudioDevice.BluetoothHeadset(
                name = "Earbuds",
            ),
        )
        runCurrent()

        assertEquals(
            TelecomCallAction.SwitchAudioEndpoint(earbuds.identifier),
            registered.actionSource.tryReceive().getOrNull(),
        )
    }

    @Test
    fun `cleanup cancels telecom observer and drops pending callback when unregistered early`() = runTest {
        mockkConstructor(AudioSwitchDecorator::class)
        try {
            val registered =
                registeredCall(currentEndpoint = null, availableEndpoints = emptyList())
            val currentCall = MutableStateFlow<TelecomCall>(registered)
            val fixture = createFixture(scope = this, currentCall = currentCall)

            var callbackInvocations = 0
            fixture.microphone.setup(onAudioDevicesUpdate = { callbackInvocations++ })
            runCurrent()
            assertEquals(0, callbackInvocations)

            // Early unregister before endpoints arrive must clear pending callback cleanly.
            assertTrue(fixture.microphone.isTelecomOwnedRouting())
            currentCall.value = TelecomCall.Unregistered(
                id = registered.id,
                callAttributes = registered.callAttributes,
                disconnectCause = android.telecom.DisconnectCause(android.telecom.DisconnectCause.LOCAL),
            )
            runCurrent()
            assertEquals(0, callbackInvocations)
            assertFalse(fixture.microphone.isTelecomOwnedRouting())

            fixture.microphone.cleanup()
            assertFalse(fixture.hasActiveRepoListeners())

            // Late updates after cleanup must not mutate microphone state.
            val bt =
                endpoint(
                    CallEndpointCompat.TYPE_BLUETOOTH,
                    "Late Headset",
                    "11111111-1111-1111-1111-111111111111",
                )
            currentCall.value = registered.copy(currentCallEndpoint = bt, availableCallEndpoints = listOf(bt))
            runCurrent()

            assertNull(fixture.microphone.selectedDevice.value)
            assertEquals(0, callbackInvocations)
        } finally {
            unmockkConstructor(AudioSwitchDecorator::class)
        }
    }

    @Test
    fun `stopAudioRouting stops both active and handed-off handlers without throwing when stops fail`() =
        runTest {
            mockkConstructor(AudioSwitchDecorator::class)
            try {
                every { anyConstructed<AudioSwitchDecorator>().start() } returns Unit
                stubAudioSwitchStop()
                var stopCount = 0
                every { anyConstructed<AudioSwitchDecorator>().stop() } answers {
                    stopCount += 1
                    throw IllegalStateException("stop #$stopCount failed")
                }

                val currentCall = MutableStateFlow<TelecomCall>(TelecomCall.None)
                val fixture = createFixture(
                    scope = this,
                    currentCall = currentCall,
                    attachRepoInitially = false,
                )

                // First setup starts an AudioSwitchDecorator that is handed off when Telecom
                // registers with an empty endpoint list (leaving setupCompleted == false).
                fixture.microphone.setup()
                runCurrent()
                val emptyRegistered = registeredCall(
                    currentEndpoint = null,
                    availableEndpoints = emptyList(),
                )
                currentCall.value = emptyRegistered
                fixture.notifyRepoAttached()
                runCurrent()

                // Telecom unregisters before endpoints arrive; a second setup starts a new active
                // AudioSwitchDecorator while the first remains in handedOffAudioHandlers.
                currentCall.value = TelecomCall.Unregistered(
                    id = emptyRegistered.id,
                    callAttributes = emptyRegistered.callAttributes,
                    disconnectCause = android.telecom.DisconnectCause(
                        android.telecom.DisconnectCause.LOCAL,
                    ),
                )
                runCurrent()

                fixture.microphone.setup()
                runCurrent()

                // Both active and handed-off handlers throw; stopAudioRouting must invoke both and
                // return without rethrowing.
                fixture.microphone.stopAudioRouting()

                assertEquals(2, stopCount)
            } finally {
                unmockkConstructor(AudioSwitchDecorator::class)
            }
        }

    @Test
    fun `cleanup without releasing audio routing catches stop failure without throwing`() = runTest {
        mockkConstructor(AudioSwitchDecorator::class)
        try {
            every { anyConstructed<AudioSwitchDecorator>().start() } returns Unit
            every {
                anyConstructed<AudioSwitchDecorator>().stopAbandoningOwnFocusKeepingRoute()
            } throws IllegalStateException("stop failed")

            val currentCall = MutableStateFlow<TelecomCall>(TelecomCall.None)
            val fixture = createFixture(
                scope = this,
                currentCall = currentCall,
                attachRepoInitially = false,
            )

            fixture.microphone.setup()
            runCurrent()

            fixture.microphone.cleanup(releaseAudioRouting = false)

            verify(exactly = 1) {
                anyConstructed<AudioSwitchDecorator>().stopAbandoningOwnFocusKeepingRoute()
            }
        } finally {
            unmockkConstructor(AudioSwitchDecorator::class)
        }
    }

    @Test
    fun `failing pending Telecom setup callback does not skip later callbacks or kill observer`() =
        runTest {
            mockkConstructor(AudioSwitchDecorator::class)
            try {
                val registered =
                    registeredCall(currentEndpoint = null, availableEndpoints = emptyList())
                val currentCall = MutableStateFlow<TelecomCall>(registered)
                val fixture = createFixture(scope = this, currentCall = currentCall)

                var secondCallbackRan = false
                fixture.microphone.setup(onAudioDevicesUpdate = {
                    throw IllegalStateException("first callback failed")
                })
                fixture.microphone.setup(onAudioDevicesUpdate = {
                    secondCallbackRan = true
                })
                runCurrent()

                val earpiece = endpoint(
                    CallEndpointCompat.TYPE_EARPIECE,
                    "Earpiece",
                    "11111111-1111-1111-1111-111111111111",
                )
                val speaker = endpoint(
                    CallEndpointCompat.TYPE_SPEAKER,
                    "Speaker",
                    "22222222-2222-2222-2222-222222222222",
                )
                currentCall.value = registered.copy(
                    currentCallEndpoint = earpiece,
                    availableCallEndpoints = listOf(earpiece, speaker),
                )
                runCurrent()

                assertTrue(secondCallbackRan)
                assertEquals("Earpiece", fixture.microphone.selectedDevice.value?.name)

                // Observer must still be alive for subsequent Telecom endpoint changes.
                currentCall.value = registered.copy(
                    currentCallEndpoint = speaker,
                    availableCallEndpoints = listOf(earpiece, speaker),
                )
                runCurrent()

                assertEquals("Speaker", fixture.microphone.selectedDevice.value?.name)
                fixture.microphone.cleanup()
            } finally {
                unmockkConstructor(AudioSwitchDecorator::class)
            }
        }

    private data class Fixture(
        val microphone: MicrophoneManager,
        val speakerStatus: MutableStateFlow<DeviceStatus>,
        val context: Context,
        val audioManager: AudioManager,
        val notifyRepoAttached: () -> Unit,
        val hasActiveRepoListeners: () -> Boolean,
    )

    /**
     * Runs the block AudioSwitchDecorator.stop passes through after listener detach.
     * Also accepts the single-argument form, which carries no follow-up work.
     */
    private fun stubAudioSwitchStop() {
        every { anyConstructed<AudioSwitchDecorator>().stop(any()) } returns Unit
        every { anyConstructed<AudioSwitchDecorator>().stop(any(), any()) } answers {
            @Suppress("UNCHECKED_CAST")
            (invocation.args.getOrNull(1) as? (() -> Unit))?.invoke()
        }
        every {
            anyConstructed<AudioSwitchDecorator>().stopAbandoningOwnFocusKeepingRoute()
        } returns Unit
    }

    private fun createFixture(
        scope: CoroutineScope,
        currentCall: MutableStateFlow<TelecomCall>,
        attachRepoInitially: Boolean = true,
    ): Fixture {
        val context = mockk<Context>(relaxed = true)
        val audioManager = mockk<AudioManager>(relaxed = true)
        every { context.getSystemService(any<String>()) } returns audioManager
        every { context.getSystemService(AudioManager::class.java) } returns audioManager
        every { context.getSystemServiceName(AudioManager::class.java) } returns Context.AUDIO_SERVICE

        val repo = mockk<JetpackTelecomRepository>(relaxed = true)
        every { repo.currentCall } returns currentCall

        val listeners = mutableListOf<(JetpackTelecomRepository?) -> Unit>()
        var currentRepo: JetpackTelecomRepository? = if (attachRepoInitially) repo else null

        val callState = mockk<CallState>(relaxed = true)
        every { callState.jetpackTelecomRepository } answers { currentRepo }
        every { callState.addTelecomRepositoryListener(any()) } answers {
            listeners.add(firstArg())
            Unit
        }
        every { callState.removeTelecomRepositoryListener(any()) } answers {
            listeners.remove(firstArg())
            Unit
        }

        val call = mockk<Call>(relaxed = true)
        every { call.state } returns callState

        val speakerStatus = MutableStateFlow<DeviceStatus>(DeviceStatus.NotSelected)
        val speaker = mockk<SpeakerManager>(relaxed = true)
        every { speaker._status } returns speakerStatus
        every { speaker.isEnabled } answers {
            MutableStateFlow(speakerStatus.value is DeviceStatus.Enabled)
        }

        val mediaManager = mockk<MediaManagerImpl>(relaxed = true)
        every { mediaManager.context } returns context
        every { mediaManager.call } returns call
        every { mediaManager.scope } returns scope
        every { mediaManager.speaker } returns speaker

        val microphone = MicrophoneManager(mediaManager, audioUsageProvider)
        return Fixture(
            microphone = microphone,
            speakerStatus = speakerStatus,
            context = context,
            audioManager = audioManager,
            notifyRepoAttached = {
                currentRepo = repo
                listeners.toList().forEach { it(repo) }
            },
            hasActiveRepoListeners = { listeners.isNotEmpty() },
        )
    }

    private fun registeredCall(
        currentEndpoint: CallEndpointCompat?,
        availableEndpoints: List<CallEndpointCompat>,
    ): TelecomCall.Registered = TelecomCall.Registered(
        id = ParcelUuid.fromString("99999999-9999-9999-9999-999999999999"),
        isActive = true,
        isOnHold = false,
        callAttributes = CallAttributesCompat(
            displayName = "Test",
            address = Uri.parse("stream:test"),
            direction = CallAttributesCompat.DIRECTION_INCOMING,
            callType = CallAttributesCompat.CALL_TYPE_AUDIO_CALL,
            callCapabilities = CallAttributesCompat.SUPPORTS_SET_INACTIVE,
        ),
        isMuted = false,
        errorCode = null,
        currentCallEndpoint = currentEndpoint,
        availableCallEndpoints = availableEndpoints,
        actionSource = Channel(Channel.UNLIMITED),
    )

    private fun endpoint(type: Int, name: String, uuid: String): CallEndpointCompat =
        mockk<CallEndpointCompat>(relaxed = true).also {
            every { it.type } returns type
            every { it.name } returns name
            every { it.identifier } returns ParcelUuid.fromString(uuid)
        }
}
