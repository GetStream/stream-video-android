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

import com.twilio.audioswitch.AudioDevice
import io.getstream.log.taggedLogger
import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.core.StreamVideoClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

internal class AudioSwitchDecorator(private val controller: AudioSwitchController) :
    AudioHandler {

    private val logger by taggedLogger("Audio:SwitchDecorator")
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        logger.e(throwable) { "[AudioSwitchDecorator] Uncaught exception in audio coroutine" }
    }
    private var scope: CoroutineScope? = null

    /**
     * Synchronized to make scope initialization and replacement atomic.
     * Prevents races where multiple scopes are created or a cancelled scope
     * is reused, leading to silent no-op executions.
     * Not a hot path, so the overhead is negligible.
     */
    @Synchronized
    private fun ensureScope(): CoroutineScope? {
        val ctx = (StreamVideo.instanceOrNull() as? StreamVideoClient)
            ?.getAudioContext() ?: return null

        val existing = scope

        if (existing != null && existing.coroutineContext[Job]?.isActive == true) {
            return existing
        }

        val newScope = ctx.createChildScope() ?: return null
        scope = newScope
        return newScope
    }

    override fun start() {
        val scope = ensureScope() ?: return
        try {
            scope.launch(exceptionHandler) {
                try {
                    controller.start()
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    logger.e(t) { "[start] Failed to start AudioSwitchController" }
                }
            }
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            logger.e(t) { "[start] Failed to launch AudioSwitch start" }
        }
    }

    override fun stop() {
        stop(releaseActiveAudioRouting = true)
    }

    /**
     * @param afterStop Invoked once after the controller stop attempt, including when that attempt
     * throws, when the audio scope is missing or cancelled, or when launching fails. Callers that
     * must run only once listeners are detached (and must still run if detach fails) pass that
     * work here. [stop] with no argument does not take this callback.
     */
    @OptIn(DelicateCoroutinesApi::class)
    fun stop(releaseActiveAudioRouting: Boolean, afterStop: (() -> Unit)? = null) {
        val afterStopRan = AtomicBoolean(false)
        val runAfterStopOnce: () -> Unit = {
            if (afterStop != null && afterStopRan.compareAndSet(false, true)) {
                try {
                    afterStop.invoke()
                } catch (after: Throwable) {
                    logger.e(after) { "[stop] afterStop callback failed" }
                }
            }
        }
        val scope = ensureScope()
        if (scope == null) {
            runAfterStopOnce()
            return
        }
        try {
            val job = scope.launch(start = CoroutineStart.ATOMIC) {
                try {
                    if (releaseActiveAudioRouting) {
                        controller.stop()
                    } else {
                        controller.stop(releaseActiveAudioRouting = false)
                    }
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    logger.e(t) {
                        "[stop] Failed to stop AudioSwitchController " +
                            "(releaseActiveAudioRouting=$releaseActiveAudioRouting)"
                    }
                } finally {
                    runAfterStopOnce()
                }
            }
            job.invokeOnCompletion {
                runAfterStopOnce()
            }
        } catch (t: CancellationException) {
            runAfterStopOnce()
            throw t
        } catch (t: Throwable) {
            logger.e(t) {
                "[stop] Failed to launch AudioSwitch stop " +
                    "(releaseActiveAudioRouting=$releaseActiveAudioRouting)"
            }
            runAfterStopOnce()
        }
    }

    fun selectDevice(device: AudioDevice?) {
        val scope = ensureScope() ?: return
        try {
            scope.launch(exceptionHandler) {
                try {
                    controller.selectDevice(device)
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    logger.e(t) { "[selectDevice] Failed to select audio device: $device" }
                }
            }
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            logger.e(t) { "[selectDevice] Failed to launch audio device selection: $device" }
        }
    }

    /**
     * Runs inline rather than on the audio scope, unlike the calls above: setting the mode is a
     * single cheap call with no device discovery behind it, and the caller is told whether the
     * platform took it.
     */
    fun setCommunicationModeEnabled(enabled: Boolean): Boolean =
        controller.setCommunicationModeEnabled(enabled)
}
