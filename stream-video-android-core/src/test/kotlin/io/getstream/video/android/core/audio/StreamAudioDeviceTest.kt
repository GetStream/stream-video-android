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
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class StreamAudioDeviceTest {

    private fun info(type: Int): AudioDeviceInfo = mockk<AudioDeviceInfo>(relaxed = true).also {
        every { it.type } returns type
    }

    @Test
    @Config(sdk = [34])
    fun `LE Audio headsets and hearing aids are Bluetooth headsets from API 31`() {
        listOf(AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID).forEach { type ->
            assertThat(StreamAudioDevice.fromAudioDeviceInfo(info(type)))
                .isInstanceOf(StreamAudioDevice.BluetoothHeadset::class.java)
        }
    }

    @Test
    @Config(sdk = [34])
    fun `a generic USB audio device is a wired headset from API 31`() {
        assertThat(StreamAudioDevice.fromAudioDeviceInfo(info(AudioDeviceInfo.TYPE_USB_DEVICE)))
            .isInstanceOf(StreamAudioDevice.WiredHeadset::class.java)
    }

    @Test
    @Config(sdk = [30])
    fun `LE Audio hearing aids and generic USB devices are not mapped below API 31`() {
        listOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_USB_DEVICE,
        ).forEach { type ->
            assertThat(StreamAudioDevice.fromAudioDeviceInfo(info(type))).isNull()
        }
    }

    @Test
    @Config(sdk = [30])
    fun `the classic device types are mapped on every API level`() {
        assertThat(StreamAudioDevice.fromAudioDeviceInfo(info(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)))
            .isInstanceOf(StreamAudioDevice.BluetoothHeadset::class.java)
        assertThat(StreamAudioDevice.fromAudioDeviceInfo(info(AudioDeviceInfo.TYPE_USB_HEADSET)))
            .isInstanceOf(StreamAudioDevice.WiredHeadset::class.java)
        assertThat(
            StreamAudioDevice.fromAudioDeviceInfo(info(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)),
        )
            .isInstanceOf(StreamAudioDevice.Earpiece::class.java)
        assertThat(
            StreamAudioDevice.fromAudioDeviceInfo(info(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)),
        )
            .isInstanceOf(StreamAudioDevice.Speakerphone::class.java)
    }
}
