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

import android.os.Build
import android.os.ParcelUuid
import androidx.core.telecom.CallEndpointCompat
import com.twilio.audioswitch.AudioDevice
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
internal class TelecomAudioEndpointMapperTest {

    @Test
    fun `maps supported endpoints preserving names and falls back on blank names`() {
        val bt =
            endpoint(
                CallEndpointCompat.TYPE_BLUETOOTH,
                "Headset Pro",
                "11111111-1111-1111-1111-111111111111",
            )
        val blankBt =
            endpoint(
                CallEndpointCompat.TYPE_BLUETOOTH,
                "   ",
                "22222222-2222-2222-2222-222222222222",
            )
        val wired =
            endpoint(
                CallEndpointCompat.TYPE_WIRED_HEADSET,
                "USB-C Headset",
                "33333333-3333-3333-3333-333333333333",
            )
        val earpiece =
            endpoint(
                CallEndpointCompat.TYPE_EARPIECE,
                "Earpiece",
                "44444444-4444-4444-4444-444444444444",
            )
        val speaker =
            endpoint(
                CallEndpointCompat.TYPE_SPEAKER,
                "Speaker",
                "55555555-5555-5555-5555-555555555555",
            )
        val streaming =
            endpoint(
                CallEndpointCompat.TYPE_STREAMING,
                "Stream",
                "66666666-6666-6666-6666-666666666666",
            )

        assertEquals(
            StreamAudioDevice.BluetoothHeadset(
                "Headset Pro",
                AudioDevice.BluetoothHeadset("Headset Pro"),
            ),
            TelecomAudioEndpointMapper.toStreamAudioDevice(bt),
        )
        assertEquals(
            StreamAudioDevice.BluetoothHeadset(
                "Bluetooth",
                AudioDevice.BluetoothHeadset("Bluetooth"),
            ),
            TelecomAudioEndpointMapper.toStreamAudioDevice(blankBt),
        )
        assertEquals(
            StreamAudioDevice.WiredHeadset(
                "USB-C Headset",
                AudioDevice.WiredHeadset("USB-C Headset"),
            ),
            TelecomAudioEndpointMapper.toStreamAudioDevice(wired),
        )
        assertEquals(
            StreamAudioDevice.Earpiece("Earpiece", AudioDevice.Earpiece("Earpiece")),
            TelecomAudioEndpointMapper.toStreamAudioDevice(earpiece),
        )
        assertEquals(
            StreamAudioDevice.Speakerphone("Speaker", AudioDevice.Speakerphone("Speaker")),
            TelecomAudioEndpointMapper.toStreamAudioDevice(speaker),
        )
        assertNull(TelecomAudioEndpointMapper.toStreamAudioDevice(streaming))
    }

    @Test
    fun `orders mapped endpoints bluetooth then wired then earpiece then speaker`() {
        val speaker =
            endpoint(
                CallEndpointCompat.TYPE_SPEAKER,
                "Speaker",
                "11111111-1111-1111-1111-111111111111",
            )
        val earpiece =
            endpoint(
                CallEndpointCompat.TYPE_EARPIECE,
                "Earpiece",
                "22222222-2222-2222-2222-222222222222",
            )
        val wired =
            endpoint(
                CallEndpointCompat.TYPE_WIRED_HEADSET,
                "Wired",
                "33333333-3333-3333-3333-333333333333",
            )
        val bt =
            endpoint(
                CallEndpointCompat.TYPE_BLUETOOTH,
                "Buds",
                "44444444-4444-4444-4444-444444444444",
            )

        val ordered = TelecomAudioEndpointMapper.toOrderedStreamAudioDevices(
            listOf(speaker, earpiece, wired, bt),
        )

        assertEquals(
            listOf(
                StreamAudioDevice.BluetoothHeadset::class.java,
                StreamAudioDevice.WiredHeadset::class.java,
                StreamAudioDevice.Earpiece::class.java,
                StreamAudioDevice.Speakerphone::class.java,
            ),
            ordered.map { it::class.java },
        )
    }

    @Test
    fun `matches multiple bluetooth endpoints by name and falls back when single`() {
        val btWatch =
            endpoint(
                CallEndpointCompat.TYPE_BLUETOOTH,
                "Watch",
                "11111111-1111-1111-1111-111111111111",
            )
        val btEarbuds =
            endpoint(
                CallEndpointCompat.TYPE_BLUETOOTH,
                "Earbuds",
                "22222222-2222-2222-2222-222222222222",
            )

        val pickEarbuds = StreamAudioDevice.BluetoothHeadset(
            name = "Earbuds",
            audio = AudioDevice.BluetoothHeadset("Earbuds"),
        )
        assertEquals(
            btEarbuds,
            TelecomAudioEndpointMapper.findMatchingEndpoint(
                listOf(btWatch, btEarbuds),
                pickEarbuds,
            ),
        )

        // Single BT endpoint matches even if caller constructed a default-named BluetoothHeadset.
        val defaultBt = StreamAudioDevice.BluetoothHeadset(audio = AudioDevice.BluetoothHeadset())
        assertEquals(
            btEarbuds,
            TelecomAudioEndpointMapper.findMatchingEndpoint(listOf(btEarbuds), defaultBt),
        )
    }

    private fun endpoint(type: Int, name: String, uuid: String): CallEndpointCompat =
        mockk<CallEndpointCompat>(relaxed = true).also {
            every { it.type } returns type
            every { it.name } returns name
            every { it.identifier } returns ParcelUuid.fromString(uuid)
        }
}
