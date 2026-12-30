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

package io.getstream.video.android.core.call.audio

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Preserves both stereo channels on affected voice routes by writing their average to both sides.
 *
 * Some Samsung voice paths discard the right channel instead of downmixing stereo. SCO is mono
 * on all manufacturers; built-in speaker and earpiece need the workaround only on Samsung in
 * communication mode. Other routes retain stereo. This policy belongs to the SDK so device
 * workarounds can change independently of the WebRTC playback API.
 *
 * Owned by one audio device module and called only on its playback thread. Route queries are
 * limited to once per ten 10 ms buffers; a recreated Android track is checked immediately.
 * No PCM buffer or view is retained across callbacks.
 *
 * Adapted from GetStream/webrtc PR #174. Copyright 2026 The WebRTC project authors.
 * The original BSD license is retained in META-INF/LICENSE-call-route-mono-mixer.txt.
 */
internal class CallRouteMonoMixer(
    private val audioManager: AudioManager,
) : JavaAudioDeviceModule.PlaybackAudioProcessor {
    private var currentTrack: AudioTrack? = null
    private var buffersUntilRouteCheck = 0
    private var mixing = false

    override fun process(audioTrack: AudioTrack, buffer: ByteBuffer, sizeInBytes: Int) {
        if (audioTrack !== currentTrack) {
            currentTrack = audioTrack
            buffersUntilRouteCheck = 0
            mixing = false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || audioTrack.channelCount != 2 ||
            sizeInBytes <= 0 || sizeInBytes > buffer.limit() || sizeInBytes % BYTES_PER_STEREO_FRAME != 0
        ) {
            return
        }
        if (buffersUntilRouteCheck == 0) {
            mixing = playsOnlyLeftChannel(audioTrack.routedDevice)
            buffersUntilRouteCheck = BUFFERS_PER_ROUTE_CHECK
        }
        buffersUntilRouteCheck--
        if (!mixing) return

        val order = buffer.order()
        try {
            buffer.order(ByteOrder.nativeOrder())
            var offset = 0
            while (offset < sizeInBytes) {
                val mixed = ((buffer.getShort(offset).toInt() + buffer.getShort(offset + 2).toInt()) / 2).toShort()
                buffer.putShort(offset, mixed)
                buffer.putShort(offset + 2, mixed)
                offset += BYTES_PER_STEREO_FRAME
            }
        } finally {
            buffer.order(order)
        }
    }

    private fun playsOnlyLeftChannel(device: AudioDeviceInfo?): Boolean = when (device?.type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> true
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
        -> {
            // Samsung's communication path can drop R; other manufacturers may play true stereo.
            "samsung".equals(Build.MANUFACTURER, ignoreCase = true) &&
                audioManager.mode == AudioManager.MODE_IN_COMMUNICATION
        }
        else -> false
    }

    private companion object {
        const val BUFFERS_PER_ROUTE_CHECK = 10
        const val BYTES_PER_STEREO_FRAME = 4
    }
}
