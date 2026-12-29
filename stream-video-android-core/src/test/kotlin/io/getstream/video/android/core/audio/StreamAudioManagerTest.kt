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

import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StreamAudioManagerTest {

    private val audioManager = mockk<AudioManager>(relaxed = true)
    private val device = mockk<AudioDeviceInfo>(relaxed = true)

    @Test
    fun `setCommunicationDevice reports an accepted request`() {
        every { audioManager.setCommunicationDevice(device) } returns true

        assertThat(StreamAudioManager.setCommunicationDevice(audioManager, device)).isTrue()
    }

    @Test
    fun `setCommunicationDevice reports a request the platform rejected`() {
        every { audioManager.setCommunicationDevice(device) } returns false

        assertThat(StreamAudioManager.setCommunicationDevice(audioManager, device)).isFalse()
    }

    @Test
    fun `setCommunicationDevice reports a device that is not a communication device`() {
        every { audioManager.setCommunicationDevice(device) } throws IllegalArgumentException("not valid")

        assertThat(StreamAudioManager.setCommunicationDevice(audioManager, device)).isFalse()
    }

    @Test
    fun `setCommunicationDevice with no device clears the request`() {
        assertThat(StreamAudioManager.setCommunicationDevice(audioManager, null)).isTrue()

        verify(exactly = 1) { audioManager.clearCommunicationDevice() }
    }
}
