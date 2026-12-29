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
import kotlinx.coroutines.CancellationException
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

    /**
     * Switches stopped with `stop(releaseActiveAudioRouting = false)` that still hold the audio
     * mode, focus and route, in the order they were stopped. Released by the next
     * `stop(releaseActiveAudioRouting = true)`.
     */
    private val pendingReleaseAudioSwitches = mutableListOf<StreamAudioSwitch>()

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
            try {
                switch.start(audioDeviceChangeListener)
            } catch (t: Throwable) {
                // Nothing runs, so a later start() must be allowed to try again.
                streamAudioSwitch = null
                synchronized(this) {
                    isAudioSwitchInitScheduled = false
                }
                throw t
            }
        }
    }

    override fun stop() {
        stop(releaseActiveAudioRouting = true)
    }

    /**
     * Stops device tracking and cleans up this controller.
     *
     * When [releaseActiveAudioRouting] is `true`, the current switch is stopped with
     * [StreamAudioSwitch.stop] and so is every switch whose release was deferred by an earlier
     * `stop(releaseActiveAudioRouting = false)`, so the audio mode, audio focus and route are
     * restored.
     *
     * When `false` (handing routing off to Telecom, or a non-owning call tearing down while another
     * call owns audio), the switch is stopped with [StreamAudioSwitch.stopKeepingAudioRouting]:
     * device tracking is released, but the audio mode, focus and route stay as they are. The switch
     * is retained so a later `stop(releaseActiveAudioRouting = true)` can restore the audio state
     * it saved when the call ends.
     */
    fun stop(releaseActiveAudioRouting: Boolean) {
        val switch = streamAudioSwitch
        try {
            if (releaseActiveAudioRouting) {
                logger.d { "[stop] AudioSwitch" }
                releaseAll(switch)
            } else if (switch != null) {
                logger.d { "[stop] AudioSwitch, keeping the active call's audio routing" }
                try {
                    switch.stopKeepingAudioRouting()
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    logger.e(t) { "[stop] Failed to stop AudioSwitch without releasing routing" }
                }
            }
        } finally {
            streamAudioSwitch = null
            synchronized(this) {
                isAudioSwitchInitScheduled = false
            }
            if (releaseActiveAudioRouting) {
                pendingReleaseAudioSwitches.clear()
            } else if (
                switch != null &&
                switch.hasDeferredRouting() &&
                pendingReleaseAudioSwitches.none { it === switch }
            ) {
                pendingReleaseAudioSwitches.add(switch)
            }
        }
    }

    /**
     * Stops this controller without restoring process-wide audio routing, and abandons each
     * switch's own audio focus.
     *
     * Used when this call ends while another call owns routing. The controller is discarded
     * afterwards, so focus left held by [stop] with `releaseActiveAudioRouting = false` would
     * otherwise leak. The owning call's audio mode and route are left as they are.
     */
    fun stopAbandoningOwnFocusKeepingRoute() {
        val current = streamAudioSwitch
        val deferred = pendingReleaseAudioSwitches.toList()
        try {
            if (current != null) {
                try {
                    current.stopAbandoningOwnFocusKeepingRoute()
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    logger.e(t) {
                        "[stop] Failed to stop AudioSwitch while abandoning own audio focus"
                    }
                }
            }
            for (switch in deferred) {
                if (switch === current) continue
                try {
                    switch.stopAbandoningOwnFocusKeepingRoute()
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    logger.e(t) { "[stop] Failed to abandon deferred AudioSwitch audio focus" }
                }
            }
        } finally {
            streamAudioSwitch = null
            synchronized(this) {
                isAudioSwitchInitScheduled = false
            }
            pendingReleaseAudioSwitches.clear()
        }
    }

    private fun releaseAll(current: StreamAudioSwitch?) {
        val deferred = pendingReleaseAudioSwitches.toList()
        if (current != null) {
            try {
                current.stop()
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                logger.e(t) { "[stop] Failed to stop AudioSwitch" }
            }
        }
        // Reverse order, so the earliest pre-call audio state is restored last.
        for (switch in deferred.asReversed()) {
            if (switch === current) continue
            try {
                switch.stop()
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                logger.e(t) { "[stop] Failed to stop deferred AudioSwitch" }
            }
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
