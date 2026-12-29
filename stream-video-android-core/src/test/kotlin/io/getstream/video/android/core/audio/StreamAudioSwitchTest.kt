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

package io.getstream.video.android.core.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StreamAudioSwitchTest {

    private val audioManager = mockk<AudioManager>(relaxed = true)
    private val context = mockk<Context>(relaxed = true)
    private lateinit var switch: StreamAudioSwitch

    @Before
    fun setUp() {
        every { context.getSystemService(Context.AUDIO_SERVICE) } returns audioManager
        every { audioManager.mode } returns AudioManager.MODE_NORMAL
        mockkObject(StreamAudioManager)
        every { StreamAudioManager.getAvailableCommunicationDevices(audioManager) } returns emptyList()
        every { StreamAudioManager.getCommunicationDevice(audioManager) } returns null
        switch = StreamAudioSwitch(context)
    }

    @After
    fun tearDown() {
        unmockkObject(StreamAudioManager)
    }

    @Test
    fun `stopKeepingAudioRouting releases tracking but leaves the mode focus and route`() {
        switch.start()

        switch.stopKeepingAudioRouting()

        verify(
            exactly = 1,
        ) { StreamAudioManager.unregisterAudioDeviceCallback(audioManager, any()) }
        // Only start() set the mode: nothing restores MODE_NORMAL over the active call's mode.
        verify(exactly = 0) { audioManager.mode = AudioManager.MODE_NORMAL }
        verify(exactly = 0) { audioManager.abandonAudioFocusRequest(any<AudioFocusRequest>()) }
        verify(exactly = 0) { StreamAudioManager.clearCommunicationDevice(audioManager) }
        assertThat(switch.availableDevices.value).isEmpty()
        assertThat(switch.getSelectedDevice()).isNull()
        assertThat(switch.hasDeferredRouting()).isTrue()
    }

    @Test
    fun `stop after stopKeepingAudioRouting releases the deferred mode focus and route once`() {
        switch.start()
        switch.stopKeepingAudioRouting()

        switch.stop()
        switch.stop()

        verify(exactly = 1) { audioManager.mode = AudioManager.MODE_NORMAL }
        verify(exactly = 1) { audioManager.abandonAudioFocusRequest(any<AudioFocusRequest>()) }
        verify(exactly = 1) { StreamAudioManager.clearCommunicationDevice(audioManager) }
        verify(
            exactly = 1,
        ) { StreamAudioManager.unregisterAudioDeviceCallback(audioManager, any()) }
        assertThat(switch.hasDeferredRouting()).isFalse()
    }

    @Test
    fun `deferred release restores the mode after the communication device was cleared elsewhere`() {
        switch.start()
        switch.stopKeepingAudioRouting()
        // Another component, such as a Telecom handoff, already dropped this app's request.
        StreamAudioManager.clearCommunicationDevice(audioManager)

        switch.stop()

        verify(exactly = 2) { StreamAudioManager.clearCommunicationDevice(audioManager) }
        verify(exactly = 1) { audioManager.mode = AudioManager.MODE_NORMAL }
        verify(exactly = 1) { audioManager.abandonAudioFocusRequest(any<AudioFocusRequest>()) }
    }

    @Test
    fun `stopAbandoningOwnFocusKeepingRoute abandons focus without restoring mode or route`() {
        switch.start()

        switch.stopAbandoningOwnFocusKeepingRoute()

        verify(exactly = 1) { audioManager.abandonAudioFocusRequest(any<AudioFocusRequest>()) }
        verify(exactly = 0) { audioManager.mode = AudioManager.MODE_NORMAL }
        verify(exactly = 0) { StreamAudioManager.clearCommunicationDevice(audioManager) }
        assertThat(switch.hasDeferredRouting()).isFalse()

        switch.stop()

        verify(exactly = 1) { audioManager.abandonAudioFocusRequest(any<AudioFocusRequest>()) }
        verify(exactly = 0) { audioManager.mode = AudioManager.MODE_NORMAL }
        verify(exactly = 0) { StreamAudioManager.clearCommunicationDevice(audioManager) }
    }

    @Test
    fun `abandoning own focus after stopKeepingAudioRouting drops deferred focus once`() {
        switch.start()
        switch.stopKeepingAudioRouting()

        switch.stopAbandoningOwnFocusKeepingRoute()
        switch.stop()

        verify(exactly = 1) { audioManager.abandonAudioFocusRequest(any<AudioFocusRequest>()) }
        verify(exactly = 0) { audioManager.mode = AudioManager.MODE_NORMAL }
        verify(exactly = 0) { StreamAudioManager.clearCommunicationDevice(audioManager) }
        assertThat(switch.hasDeferredRouting()).isFalse()
    }

    @Test
    fun `starting again releases what stopKeepingAudioRouting left held`() {
        switch.start()
        switch.stopKeepingAudioRouting()

        switch.start()

        verify(exactly = 1) { audioManager.mode = AudioManager.MODE_NORMAL }
        verify(exactly = 1) { audioManager.abandonAudioFocusRequest(any<AudioFocusRequest>()) }
        assertThat(switch.hasDeferredRouting()).isFalse()
    }

    @Test
    fun `stop restores the mode and clears the route`() {
        switch.start()

        switch.stop()

        verify(exactly = 1) { audioManager.mode = AudioManager.MODE_NORMAL }
        verify(exactly = 1) { StreamAudioManager.clearCommunicationDevice(audioManager) }
    }

    @Test
    fun `stop clears the route before restoring the mode and abandoning focus`() {
        switch.start()

        switch.stop()

        verifyOrder {
            StreamAudioManager.clearCommunicationDevice(audioManager)
            audioManager.mode = AudioManager.MODE_NORMAL
            audioManager.abandonAudioFocusRequest(any<AudioFocusRequest>())
        }
    }

    @Test
    fun `stop never restores a call or ringtone mode seen at start`() {
        listOf(
            AudioManager.MODE_IN_COMMUNICATION,
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_RINGTONE,
        ).forEach { transientMode ->
            val am = mockk<AudioManager>(relaxed = true)
            every { context.getSystemService(Context.AUDIO_SERVICE) } returns am
            every { am.mode } returns transientMode
            every { StreamAudioManager.getAvailableCommunicationDevices(am) } returns emptyList()
            every { StreamAudioManager.getCommunicationDevice(am) } returns null
            val sw = StreamAudioSwitch(context)
            sw.start()

            sw.stop()

            verify(exactly = 1) { am.mode = AudioManager.MODE_NORMAL }
        }
    }

    @Test
    fun `a failed start rolls back the mode and focus so a later start begins clean`() {
        var failures = 1
        every {
            StreamAudioManager.registerAudioDeviceCallback(audioManager, any(), any())
        } answers {
            if (failures-- > 0) throw IllegalStateException("boom") else true
        }

        assertFailsWith<IllegalStateException> { switch.start() }

        verify(exactly = 1) { audioManager.mode = AudioManager.MODE_NORMAL }
        verify(exactly = 1) { audioManager.abandonAudioFocusRequest(any<AudioFocusRequest>()) }
        assertThat(switch.hasDeferredRouting()).isFalse()

        switch.start()
        switch.stop()

        verify(exactly = 2) { audioManager.mode = AudioManager.MODE_NORMAL }
    }

    @Test
    fun `the listener is only notified when the devices or the selection changed`() {
        val callback = slot<AudioDeviceCallback>()
        every {
            StreamAudioManager.registerAudioDeviceCallback(audioManager, capture(callback), any())
        } returns true
        val notifications = mutableListOf<Pair<List<StreamAudioDevice>, StreamAudioDevice?>>()
        every { StreamAudioManager.getAvailableCommunicationDevices(audioManager) } returns
            listOf(info(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))

        switch.start { devices, selected -> notifications.add(devices to selected) }
        callback.captured.onAudioDevicesAdded(emptyArray())
        callback.captured.onAudioDevicesAdded(emptyArray())

        assertThat(notifications).hasSize(1)

        every { StreamAudioManager.getAvailableCommunicationDevices(audioManager) } returns
            listOf(info(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER), info(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))
        callback.captured.onAudioDevicesAdded(emptyArray())

        assertThat(notifications).hasSize(2)
    }

    @Test
    fun `the listener runs without the switch lock held`() {
        every { StreamAudioManager.getAvailableCommunicationDevices(audioManager) } returns
            listOf(info(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        var otherThreadFinished = false

        switch.start { _, _ ->
            // A synchronized call from another thread blocks for as long as the lock is held.
            val other = Thread { switch.hasDeferredRouting() }
            other.start()
            other.join(2_000)
            otherThreadFinished = !other.isAlive
        }

        assertThat(otherThreadFinished).isTrue()
    }

    @Test
    fun `a Bluetooth route is kept when the platform pauses it and reports the earpiece`() {
        val callback = slot<AudioDeviceCallback>()
        every {
            StreamAudioManager.registerAudioDeviceCallback(audioManager, capture(callback), any())
        } returns true
        val bluetooth = info(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, id = 1)
        val earpiece = info(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, id = 2)
        val speaker = info(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, id = 3)
        every { StreamAudioManager.getAvailableCommunicationDevices(audioManager) } returns
            listOf(bluetooth, earpiece, speaker)
        every { StreamAudioManager.setCommunicationDevice(audioManager, bluetooth) } returns true
        every { StreamAudioManager.getCommunicationDevice(audioManager) } returns bluetooth
        switch.start()
        switch.selectStreamAudioDevice(StreamAudioDevice.fromAudioDeviceInfo(bluetooth))
        assertThat(
            switch.getSelectedDevice(),
        ).isInstanceOf(StreamAudioDevice.BluetoothHeadset::class.java)

        every { StreamAudioManager.getCommunicationDevice(audioManager) } returns earpiece
        callback.captured.onAudioDevicesAdded(emptyArray())

        assertThat(
            switch.getSelectedDevice(),
        ).isInstanceOf(StreamAudioDevice.BluetoothHeadset::class.java)
    }

    @Test
    fun `a rejected Bluetooth headset falls back to the next device`() {
        val bluetooth = info(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, id = 1)
        val speaker = info(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, id = 3)
        every { StreamAudioManager.getAvailableCommunicationDevices(audioManager) } returns
            listOf(bluetooth, speaker)
        every { StreamAudioManager.setCommunicationDevice(audioManager, bluetooth) } returns false
        every { StreamAudioManager.setCommunicationDevice(audioManager, speaker) } returns true
        switch.start()

        switch.selectStreamAudioDevice(StreamAudioDevice.fromAudioDeviceInfo(bluetooth))

        assertThat(
            switch.getSelectedDevice(),
        ).isInstanceOf(StreamAudioDevice.Speakerphone::class.java)
    }

    @Test
    fun `two rejected devices do not hand the request back and forth`() {
        val bluetooth = info(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, id = 1)
        val speaker = info(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, id = 3)
        every { StreamAudioManager.getAvailableCommunicationDevices(audioManager) } returns
            listOf(bluetooth, speaker)
        every { StreamAudioManager.setCommunicationDevice(audioManager, any()) } returns false
        switch.start()

        switch.selectStreamAudioDevice(StreamAudioDevice.fromAudioDeviceInfo(bluetooth))

        verify(exactly = 2) { StreamAudioManager.setCommunicationDevice(audioManager, any()) }
    }

    private fun info(
        type: Int,
        id: Int = type,
    ): AudioDeviceInfo = mockk<AudioDeviceInfo>(relaxed = true).also {
        every { it.type } returns type
        every { it.id } returns id
        every { it.productName } returns "device-$id"
    }
}
