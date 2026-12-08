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

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.webrtc.CapturerObserver
import org.webrtc.VideoFrame

class CaptureFrameRateMeterTest {

    private var nowNanos = 0L
    private val reported = mutableListOf<Int?>()
    private val delegate = mockk<CapturerObserver>(relaxed = true)
    private val frame = mockk<VideoFrame>(relaxed = true)

    private val meter = CaptureFrameRateMeter(
        delegate = delegate,
        onFrameRate = { reported.add(it) },
        windowMillis = 5_000L,
        nanoTime = { nowNanos },
    )

    private fun captureFrames(count: Int, intervalMillis: Long) {
        repeat(count) {
            meter.onFrameCaptured(frame)
            nowNanos += intervalMillis * 1_000_000L
        }
    }

    @Test
    fun `forwards every callback to the delegate`() {
        meter.onCapturerStarted(true)
        meter.onFrameCaptured(frame)
        meter.onCapturerStopped()

        verify(exactly = 1) { delegate.onCapturerStarted(true) }
        verify(exactly = 1) { delegate.onFrameCaptured(frame) }
        verify(exactly = 1) { delegate.onCapturerStopped() }
    }

    @Test
    fun `reports nothing before a full window has elapsed`() {
        captureFrames(count = 60, intervalMillis = 66)

        assertTrue(reported.isEmpty())
    }

    @Test
    fun `reports 15 fps for a camera delivering a frame every 66 ms`() {
        // 5 s window at 66.7 ms per frame.
        captureFrames(count = 80, intervalMillis = 67)

        assertEquals(listOf<Int?>(15), reported)
    }

    @Test
    fun `reports 30 fps for a camera delivering a frame every 33 ms`() {
        captureFrames(count = 160, intervalMillis = 33)

        assertEquals(listOf<Int?>(30), reported)
    }

    @Test
    fun `reports only when the rate changes`() {
        captureFrames(count = 320, intervalMillis = 33) // two windows at ~30 fps
        meter.onCapturerStarted(true) // e.g. the camera was flipped; the window restarts
        captureFrames(count = 160, intervalMillis = 67) // a window at ~15 fps

        assertEquals(listOf<Int?>(30, 15), reported)
    }

    @Test
    fun `reports null and restarts the window when the capturer stops`() {
        captureFrames(count = 80, intervalMillis = 67)
        meter.onCapturerStopped()
        // A new capture must not reuse the pre-stop frame count: a 4 s run is still too short.
        captureFrames(count = 60, intervalMillis = 67)

        assertEquals(listOf<Int?>(15, null), reported)
    }

    @Test
    fun `still reports null on stop when the delegate throws`() {
        captureFrames(count = 80, intervalMillis = 67)
        every { delegate.onCapturerStopped() } throws IllegalStateException("boom")

        runCatching { meter.onCapturerStopped() }

        assertEquals(listOf<Int?>(15, null), reported)
    }

    @Test
    fun `keeps measuring after the delegate throws on a frame`() {
        every { delegate.onFrameCaptured(any()) } throws IllegalStateException("boom")

        repeat(80) {
            runCatching { meter.onFrameCaptured(frame) }
            nowNanos += 67_000_000L
        }

        assertEquals(listOf<Int?>(15), reported)
    }
}
