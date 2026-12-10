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
import io.getstream.log.taggedLogger
import kotlin.getValue

internal class AudioSwitchController(
    private val context: Context,
    private val preferredDeviceList: List<Class<out StreamAudioDevice>>,
    private val audioDeviceChangeListener: StreamAudioDeviceChangeListener,
    private val onDeviceSelected: ((StreamAudioDevice) -> Unit)? = null,
) : AudioHandler {
    private val logger by taggedLogger(TAG)
    private var streamAudioSwitch: StreamAudioSwitch? = null
    private var isAudioSwitchInitScheduled = false

    override fun start() {
        if (!isAudioSwitchInitScheduled) {
            isAudioSwitchInitScheduled = true

            logger.d { "[start] AudioSwitch" }
            val switch = StreamAudioSwitch(
                context = context,
                preferredDeviceList = preferredDeviceList,
                onDeviceSelected = onDeviceSelected,
            )
            streamAudioSwitch = switch
            switch.start(audioDeviceChangeListener)
        }
    }

    override fun stop() {
        stop(releaseActiveAudioRouting = true)
    }

    /**
     * Stops device tracking and cleans up this controller.
     *
     * When [releaseActiveAudioRouting] is `false` (a non-owning call tearing down while another
     * call owns process-wide audio routing), the switch is stopped with
     * [StreamAudioSwitch.stopKeepingAudioRouting]: device tracking and this switch's focus request
     * are released, but the audio mode and the current route are left for the active call.
     */
    fun stop(releaseActiveAudioRouting: Boolean) {
        if (releaseActiveAudioRouting) {
            logger.d { "[stop] AudioSwitch" }
            streamAudioSwitch?.stop()
        } else {
            logger.d { "[stop] AudioSwitch, keeping the active call's audio routing" }
            streamAudioSwitch?.stopKeepingAudioRouting()
        }
        streamAudioSwitch = null
        synchronized(this) {
            isAudioSwitchInitScheduled = false
        }
    }

    override fun selectDevice(audioDevice: StreamAudioDevice?) {
        logger.d { "[selectDevice] AudioSwitch" }
        streamAudioSwitch?.selectDevice(audioDevice)
    }

    fun setCommunicationModeEnabled(enabled: Boolean): Boolean =
        streamAudioSwitch?.setCommunicationModeEnabled(enabled) ?: false

    companion object {
        private const val TAG = "StreamAudioSwitchController"
    }
}
