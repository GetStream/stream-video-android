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
import androidx.annotation.RequiresApi
import androidx.core.telecom.CallEndpointCompat
import com.twilio.audioswitch.AudioDevice

/**
 * Maps Android Telecom [CallEndpointCompat] endpoints to [StreamAudioDevice] entries and matches
 * [StreamAudioDevice] selections back to Telecom endpoints.
 */
@RequiresApi(Build.VERSION_CODES.O)
internal object TelecomAudioEndpointMapper {

    fun toStreamAudioDevice(endpoint: CallEndpointCompat): StreamAudioDevice? {
        val rawName = endpoint.name.toString().trim()
        return when (endpoint.type) {
            CallEndpointCompat.TYPE_BLUETOOTH -> {
                val displayName = rawName.ifBlank { "Bluetooth" }
                StreamAudioDevice.BluetoothHeadset(
                    name = displayName,
                    audio = AudioDevice.BluetoothHeadset(name = displayName),
                )
            }

            CallEndpointCompat.TYPE_WIRED_HEADSET -> {
                val displayName = rawName.ifBlank { "Wired Headset" }
                StreamAudioDevice.WiredHeadset(
                    name = displayName,
                    audio = AudioDevice.WiredHeadset(name = displayName),
                )
            }

            CallEndpointCompat.TYPE_EARPIECE -> {
                val displayName = rawName.ifBlank { "Earpiece" }
                StreamAudioDevice.Earpiece(
                    name = displayName,
                    audio = AudioDevice.Earpiece(name = displayName),
                )
            }

            CallEndpointCompat.TYPE_SPEAKER -> {
                val displayName = rawName.ifBlank { "Speakerphone" }
                StreamAudioDevice.Speakerphone(
                    name = displayName,
                    audio = AudioDevice.Speakerphone(name = displayName),
                )
            }

            else -> null
        }
    }

    fun toOrderedStreamAudioDevices(
        endpoints: List<CallEndpointCompat>,
    ): List<StreamAudioDevice> = endpoints
        .mapNotNull(::toStreamAudioDevice)
        .sortedBy(::devicePriority)

    fun toEndpointType(device: StreamAudioDevice?): Int? = when (device) {
        is StreamAudioDevice.Speakerphone -> CallEndpointCompat.TYPE_SPEAKER
        is StreamAudioDevice.Earpiece -> CallEndpointCompat.TYPE_EARPIECE
        is StreamAudioDevice.BluetoothHeadset -> CallEndpointCompat.TYPE_BLUETOOTH
        is StreamAudioDevice.WiredHeadset -> CallEndpointCompat.TYPE_WIRED_HEADSET
        null -> null
    }

    fun findMatchingEndpoint(
        endpoints: List<CallEndpointCompat>,
        device: StreamAudioDevice,
    ): CallEndpointCompat? {
        val targetType = toEndpointType(device) ?: return null
        val matchingType = endpoints.filter { it.type == targetType }
        if (matchingType.size <= 1) return matchingType.firstOrNull()
        val desiredName = device.name.trim()
        return matchingType.firstOrNull {
            it.name.toString().trim().equals(desiredName, ignoreCase = true)
        } ?: matchingType.firstOrNull()
    }

    private fun devicePriority(device: StreamAudioDevice): Int = when (device) {
        is StreamAudioDevice.BluetoothHeadset -> 0
        is StreamAudioDevice.WiredHeadset -> 1
        is StreamAudioDevice.Earpiece -> 2
        is StreamAudioDevice.Speakerphone -> 3
    }
}
