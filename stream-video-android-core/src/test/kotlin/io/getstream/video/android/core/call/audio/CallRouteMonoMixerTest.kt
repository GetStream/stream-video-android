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
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Adapted from GetStream/webrtc PR #174. Copyright 2026 The WebRTC project authors.
 * The original BSD license is retained in META-INF/LICENSE-call-route-mono-mixer.txt.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
class CallRouteMonoMixerTest {
    private val audioManager = mockk<AudioManager>()
    private val track = mockk<AudioTrack>()
    private val buffer = ByteBuffer.allocateDirect(12)
    private lateinit var mixer: CallRouteMonoMixer

    @Before
    fun setUp() {
        ShadowBuild.setManufacturer("samsung")
        every { track.channelCount } returns 2
        every { audioManager.mode } returns AudioManager.MODE_IN_COMMUNICATION
        mixer = CallRouteMonoMixer(audioManager)
    }

    @Test
    fun `SCO mixes both sides on every manufacturer`() {
        ShadowBuild.setManufacturer("Google")
        route(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        assertArrayEquals(shortArrayOf(500, 500, 300, 300), play(0, 1000, 400, 200))
    }

    @Test
    fun `Samsung speaker mixes only in communication mode`() {
        route(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        assertArrayEquals(shortArrayOf(500, 500), play(0, 1000))
        every { audioManager.mode } returns AudioManager.MODE_NORMAL
        repeat(9) { play(0, 0) }
        assertArrayEquals(shortArrayOf(0, 1000), play(0, 1000))
    }

    @Test
    fun `Samsung earpiece mixes in communication mode`() {
        route(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        assertArrayEquals(shortArrayOf(500, 500), play(0, 1000))
    }

    @Test
    fun `other manufacturer speaker retains stereo`() {
        ShadowBuild.setManufacturer("Google")
        route(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        assertArrayEquals(shortArrayOf(0, 1000), play(0, 1000))
    }

    @Test
    fun `media wired and USB routes retain stereo`() {
        for (type in intArrayOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
        )) {
            mixer = CallRouteMonoMixer(audioManager)
            route(type)
            assertArrayEquals(shortArrayOf(0, 1000), play(0, 1000))
        }
    }

    @Test
    fun `unknown route retains stereo`() {
        every { track.routedDevice } returns null
        assertArrayEquals(shortArrayOf(0, 1000), play(0, 1000))
    }

    @Test
    fun `mono output bypasses route query`() {
        every { track.channelCount } returns 1
        assertArrayEquals(shortArrayOf(0, 1000), play(0, 1000))
        verify(exactly = 0) { track.routedDevice }
    }

    @Test
    fun `route and mode checks are throttled to ten buffers`() {
        route(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        repeat(10) { play(0, 1000) }
        verify(exactly = 1) { track.routedDevice }
        verify(exactly = 1) { audioManager.mode }
        play(0, 1000)
        verify(exactly = 2) { track.routedDevice }
        verify(exactly = 2) { audioManager.mode }
    }

    @Test
    fun `route changes preserve and restore stereo`() {
        route(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        repeat(10) { play(0, 1000) }
        route(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        assertArrayEquals(shortArrayOf(500, 500), play(0, 1000))
        repeat(9) { play(0, 0) }
        route(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        assertArrayEquals(shortArrayOf(0, 1000), play(0, 1000))
    }

    @Test
    fun `recreated track checks route immediately`() {
        route(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        play(0, 1000)
        val nextTrack = mockk<AudioTrack>()
        every { nextTrack.channelCount } returns 2
        val device = mockk<AudioDeviceInfo>()
        every { device.type } returns AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        every { nextTrack.routedDevice } returns device
        fill(buffer, 0, 1000)
        mixer.process(nextTrack, buffer, 4)
        assertArrayEquals(shortArrayOf(0, 1000), read(buffer, 2))
        verify(exactly = 1) { nextTrack.routedDevice }
    }

    @Test
    fun `recreated buffer is modified without stale views`() {
        route(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        play(0, 1000)
        val next = ByteBuffer.allocateDirect(4)
        fill(next, 200, 600)
        mixer.process(track, next, 4)
        assertArrayEquals(shortArrayOf(400, 400), read(next, 2))
        assertArrayEquals(shortArrayOf(500, 500), read(buffer, 2))
    }

    @Test
    fun `only valid bytes are mixed and metadata is preserved`() {
        route(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        fill(buffer, 0, 1000, 100, 900, 111, 222)
        buffer.position(2)
        buffer.limit(8)
        mixer.process(track, buffer, 4)
        assertArrayEquals(shortArrayOf(500, 500, 100, 900), read(buffer, 4))
        assertEquals(2, buffer.position())
        assertEquals(8, buffer.limit())
        assertEquals(ByteOrder.BIG_ENDIAN, buffer.order())
    }

    @Test
    fun `extreme samples do not overflow`() {
        route(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        assertArrayEquals(
            shortArrayOf(32767, 32767, -32768, -32768),
            play(32767, 32767, -32768, -32768),
        )
    }

    @Test
    fun `incomplete stereo frame and oversized input are ignored`() {
        route(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        fill(buffer, 0, 1000)
        for (size in intArrayOf(0, -4, 2, 16)) mixer.process(track, buffer, size)
        assertArrayEquals(shortArrayOf(0, 1000), read(buffer, 2))
        verify(exactly = 0) { track.routedDevice }
    }

    private fun route(type: Int) {
        val device = mockk<AudioDeviceInfo>()
        every { device.type } returns type
        every { track.routedDevice } returns device
    }

    private fun play(vararg samples: Int): ShortArray {
        fill(buffer, *samples)
        mixer.process(track, buffer, samples.size * 2)
        return read(buffer, samples.size)
    }

    private fun fill(target: ByteBuffer, vararg samples: Int) {
        val view = target.duplicate().order(ByteOrder.nativeOrder())
        samples.forEachIndexed { index, sample -> view.putShort(index * 2, sample.toShort()) }
    }

    private fun read(target: ByteBuffer, count: Int): ShortArray {
        val view = target.duplicate().order(ByteOrder.nativeOrder())
        return ShortArray(count) { view.getShort(it * 2) }
    }
}
