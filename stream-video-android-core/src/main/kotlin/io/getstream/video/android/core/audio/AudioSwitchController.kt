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
import android.media.AudioManager
import androidx.core.content.getSystemService
import com.twilio.audioswitch.AudioDevice
import com.twilio.audioswitch.AudioDeviceChangeListener
import com.twilio.audioswitch.AudioSwitch
import io.getstream.log.taggedLogger
import io.getstream.video.android.core.audio.AudioSwitchHandler.Companion.onAudioFocusChangeListener
import io.getstream.video.android.core.utils.audioModeName
import kotlinx.coroutines.CancellationException

internal class AudioSwitchController(
    private val context: Context,
    private val preferredDeviceList: List<Class<out AudioDevice>>,
    private val audioDeviceChangeListener: AudioDeviceChangeListener,
) : AudioHandler {
    private val logger by taggedLogger("Audio:SwitchController")

    private var audioSwitch: AudioSwitch? = null
    private val pendingReleaseAudioSwitches = mutableListOf<AudioSwitch>()
    private var isActivated = false

    /**
     * The audio mode asked for through [setCommunicationModeEnabled], or null while whatever
     * AudioSwitch chose stands. Written from the caller's thread and read from the audio scope
     * that drives [selectDevice].
     */
    @Volatile
    private var requestedAudioMode: Int? = null

    override fun start() {
        if (audioSwitch != null) return

        val switch = getAudioSwitch()
        audioSwitch = switch
        isActivated = false
        try {
            // Wrapped rather than handed over directly: activating AudioSwitch puts the device back in
            // MODE_IN_COMMUNICATION, and route changes arrive here and nowhere else, so this is the
            // only place an earlier request can be re-applied over them.
            switch.start { devices, selected ->
                applyRequestedAudioMode()
                audioDeviceChangeListener(devices, selected)
            }
        } catch (t: Throwable) {
            audioSwitch = null
            isActivated = false
            throw t
        }
    }

    override fun stop() {
        stop(releaseActiveAudioRouting = true)
    }

    /**
     * Stops device tracking and cleans up this controller.
     *
     * When [releaseActiveAudioRouting] is `true`, invokes [AudioSwitch.stop] so active routing is
     * deactivated and the prior audio state (audio focus, audio mode, microphone mute, and
     * communication device / speakerphone) is restored, including any previously suspended
     * [AudioSwitch] whose release was deferred by `stop(releaseActiveAudioRouting = false)`.
     *
     * When `false` (for example, when handing routing off to Telecom or tearing down a non-owning
     * call while another call owns audio), invokes [AudioSwitch.stop] with
     * `releaseAudioRouting = false` so all receivers and callbacks are unregistered without
     * deactivating or releasing the active audio route. If [AudioSwitch] had already been
     * activated, the instance is retained so a later `stop(releaseActiveAudioRouting = true)` can
     * abandon audio focus and restore the saved audio state when the call ends.
     */
    fun stop(releaseActiveAudioRouting: Boolean) {
        val switch = audioSwitch
        val wasActivated = isActivated
        val deferredSwitches = if (releaseActiveAudioRouting) {
            pendingReleaseAudioSwitches.toList()
        } else {
            emptyList()
        }
        try {
            if (releaseActiveAudioRouting) {
                if (switch != null) {
                    try {
                        switch.stop()
                    } catch (t: CancellationException) {
                        throw t
                    } catch (t: Throwable) {
                        logger.e(t) { "[stop] Failed to stop AudioSwitch" }
                    }
                }
                // Release deferred switches in reverse order so the earliest pre-call audio
                // snapshot is restored last.
                for (deferred in deferredSwitches.asReversed()) {
                    if (deferred !== switch) {
                        try {
                            deferred.stop()
                        } catch (t: CancellationException) {
                            throw t
                        } catch (t: Throwable) {
                            logger.e(t) { "[stop] Failed to stop deferred AudioSwitch" }
                        }
                    }
                }
            } else if (switch != null) {
                try {
                    switch.stop(releaseAudioRouting = false)
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    logger.e(t) {
                        "[stop] Failed to stop AudioSwitch without releasing audio routing"
                    }
                }
            }
        } finally {
            audioSwitch = null
            isActivated = false
            // AudioSwitch restores the mode it saved before activating, so a request from this
            // session must not be re-applied over the mode the next one starts from.
            requestedAudioMode = null
            if (releaseActiveAudioRouting) {
                pendingReleaseAudioSwitches.clear()
            } else if (
                switch != null &&
                wasActivated &&
                pendingReleaseAudioSwitches.none { it === switch }
            ) {
                pendingReleaseAudioSwitches.add(switch)
            }
        }
    }

    fun selectDevice(device: AudioDevice?) {
        val switch = audioSwitch ?: return

        switch.selectDevice(device)

        if (!isActivated) {
            switch.activate()
            isActivated = true
        }
        // activate() puts the device in MODE_IN_COMMUNICATION, and a route change can do it again
        // later, so a request made earlier is re-applied rather than assumed to still hold.
        applyRequestedAudioMode()
    }

    /**
     * Chooses between [AudioManager.MODE_IN_COMMUNICATION] and [AudioManager.MODE_NORMAL] for the
     * running call.
     *
     * Some vendors pick their VoIP capture chain from the audio mode rather than from the requested
     * `MediaRecorder.AudioSource`, and that chain sits below the `AudioEffect` API where the audio
     * device module flags and source constraints cannot reach it. Leaving communication mode is the
     * only lever on it, at the cost of communication routing and Bluetooth capture — SCO carries
     * the headset microphone and only runs in communication mode.
     *
     * Remembered and re-applied on every route change, because AudioSwitch sets the mode itself
     * when it activates a device.
     *
     * @return true when the mode was applied, false when there is no [AudioManager] to apply it to.
     */
    fun setCommunicationModeEnabled(enabled: Boolean): Boolean {
        requestedAudioMode = if (enabled) {
            AudioManager.MODE_IN_COMMUNICATION
        } else {
            AudioManager.MODE_NORMAL
        }
        return applyRequestedAudioMode()
    }

    private fun applyRequestedAudioMode(): Boolean {
        val mode = requestedAudioMode ?: return false
        val audioManager = context.getSystemService<AudioManager>() ?: return false

        if (audioManager.mode == mode) return true

        logger.i {
            "[applyRequestedAudioMode] ${audioModeName(
                audioManager.mode,
            )} -> ${audioModeName(mode)}"
        }
        audioManager.mode = mode
        return true
    }

    fun getAudioSwitch(): AudioSwitch {
        return AudioSwitch(
            context = context,
            audioFocusChangeListener = onAudioFocusChangeListener,
            preferredDeviceList = preferredDeviceList,
        )
    }
}
