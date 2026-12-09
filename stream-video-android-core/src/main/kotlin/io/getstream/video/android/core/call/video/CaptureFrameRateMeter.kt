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

package io.getstream.video.android.core.call.video

import org.webrtc.CapturerObserver
import org.webrtc.VideoFrame
import kotlin.math.roundToInt

/**
 * A [CapturerObserver] that measures the frame rate the camera actually delivers while forwarding
 * every call to the [delegate] untouched.
 *
 * The camera is asked for the capture format's maximum rate, but with auto-exposure it often runs
 * slower (15 fps indoors on some phones). The measurement is taken on the raw camera frames, before
 * WebRTC drops any to meet the encoder's `maxFramerate`, so it reflects the camera and not our own
 * cap and can recover when the camera speeds up again.
 *
 * @param delegate The observer that receives the frames.
 * @param onFrameRate Called with the measured rate, rounded to whole fps, whenever it changes, and
 * with null once the capturer stops. May be invoked on the capture thread, so it must not block.
 * @param windowMillis How long frames are counted before a new rate is reported.
 * @param nanoTime Monotonic clock, replaceable in tests.
 */
internal class CaptureFrameRateMeter(
    private val delegate: CapturerObserver,
    private val onFrameRate: (Int?) -> Unit,
    private val windowMillis: Long = DEFAULT_WINDOW_MILLIS,
    private val nanoTime: () -> Long = System::nanoTime,
) : CapturerObserver {

    companion object {
        const val DEFAULT_WINDOW_MILLIS = 5_000L
        const val MAX_FRAME_GAP_MILLIS = 1_000L
        const val MIN_REPORTED_FPS = 5
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val NANOS_PER_SECOND = 1_000_000_000.0
    }

    private val lock = Any()
    private var windowStartNanos = 0L
    private var lastFrameNanos = 0L
    private var framesInWindow = 0
    private var lastReported: Int? = null

    override fun onCapturerStarted(success: Boolean) {
        resetWindow()
        delegate.onCapturerStarted(success)
    }

    override fun onCapturerStopped() {
        try {
            delegate.onCapturerStopped()
        } finally {
            resetWindow()
            report(null)
        }
    }

    override fun onFrameCaptured(frame: VideoFrame) {
        val measured = record()
        try {
            delegate.onFrameCaptured(frame)
        } finally {
            if (measured != null) report(measured)
        }
    }

    /** Counts a frame and returns the rate when the window completes, otherwise null. */
    private fun record(): Int? = synchronized(lock) {
        val now = nanoTime()
        if (framesInWindow == 0 || now - lastFrameNanos > MAX_FRAME_GAP_MILLIS * NANOS_PER_MILLI) {
            // Restart the window after a delivery gap (e.g. camera stall or AE warm-up) so a
            // transient pause doesn't average the whole window down to 1-3 fps.
            windowStartNanos = now
            lastFrameNanos = now
            framesInWindow = 1
            return null
        }
        lastFrameNanos = now
        framesInWindow++
        val elapsedNanos = now - windowStartNanos
        if (elapsedNanos < windowMillis * NANOS_PER_MILLI) return null

        // The first frame only opens the window, so N frames span N - 1 intervals.
        val fps = (framesInWindow - 1) * NANOS_PER_SECOND / elapsedNanos
        windowStartNanos = now
        framesInWindow = 1
        fps.roundToInt().coerceAtLeast(MIN_REPORTED_FPS)
    }

    private fun resetWindow() = synchronized(lock) {
        windowStartNanos = 0L
        lastFrameNanos = 0L
        framesInWindow = 0
    }

    private fun report(fps: Int?) {
        val changed = synchronized(lock) {
            (lastReported != fps).also { lastReported = fps }
        }
        if (changed) onFrameRate(fps)
    }
}
