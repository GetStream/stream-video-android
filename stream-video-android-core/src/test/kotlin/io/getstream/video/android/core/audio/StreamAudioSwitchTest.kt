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
import android.media.AudioFocusRequest
import android.media.AudioManager
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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
    fun `stopKeepingAudioRouting releases tracking and focus but leaves the mode and route`() {
        switch.start()

        switch.stopKeepingAudioRouting()

        verify(
            exactly = 1,
        ) { StreamAudioManager.unregisterAudioDeviceCallback(audioManager, any()) }
        verify(exactly = 1) { audioManager.abandonAudioFocusRequest(any<AudioFocusRequest>()) }
        // Only start() set the mode: nothing restores MODE_NORMAL over the active call's mode.
        verify(exactly = 0) { audioManager.mode = AudioManager.MODE_NORMAL }
        verify(exactly = 0) { StreamAudioManager.clearCommunicationDevice(audioManager) }
        assertThat(switch.availableDevices.value).isEmpty()
        assertThat(switch.getSelectedDevice()).isNull()
    }

    @Test
    fun `stop after stopKeepingAudioRouting does nothing`() {
        switch.start()
        switch.stopKeepingAudioRouting()

        switch.stop()

        verify(exactly = 0) { audioManager.mode = AudioManager.MODE_NORMAL }
        verify(
            exactly = 1,
        ) { StreamAudioManager.unregisterAudioDeviceCallback(audioManager, any()) }
    }

    @Test
    fun `stop restores the mode and clears the route`() {
        switch.start()

        switch.stop()

        verify(exactly = 1) { audioManager.mode = AudioManager.MODE_NORMAL }
        verify(exactly = 1) { StreamAudioManager.clearCommunicationDevice(audioManager) }
    }
}
