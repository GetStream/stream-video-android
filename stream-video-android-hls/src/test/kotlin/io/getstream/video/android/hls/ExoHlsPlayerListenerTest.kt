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

package io.getstream.video.android.hls

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import com.google.common.truth.Truth.assertThat
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
internal class ExoHlsPlayerListenerTest {

    private val player = mockk<Player>(relaxed = true)
    private val aspectRatios = mutableListOf<Float>()
    private val listener = ExoHlsPlayerListener(player) { aspectRatios += it }

    @Test
    fun `falling behind the live window rejoins the live edge`() {
        listener.onPlayerError(playbackError(PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW))

        verifyOrder {
            player.seekToDefaultPosition()
            player.prepare()
        }
        confirmVerified(player)
    }

    @Test
    fun `other playback errors are left alone`() {
        listener.onPlayerError(
            playbackError(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED),
        )
        listener.onPlayerError(
            playbackError(PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED),
        )

        confirmVerified(player)
    }

    @Test
    fun `resuming behind the live edge jumps to it`() {
        givenLive(positionMs = 140_000, livePositionMs = 150_000)

        playThenResume()

        verify(exactly = 1) { player.seekToDefaultPosition() }
    }

    @Test
    fun `resuming within the hold-back of the live edge stays where it is`() {
        givenLive(positionMs = 140_000, livePositionMs = 150_000, holdBackMs = 12_000)

        playThenResume()

        verify(exactly = 0) { player.seekToDefaultPosition() }
    }

    @Test
    fun `the first play does not jump`() {
        givenLive(positionMs = 30_000, livePositionMs = 150_000)

        listener.onIsPlayingChanged(true)
        listener.onTimelineChanged(
            player.currentTimeline,
            Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE,
        )

        verify(exactly = 0) { player.seekToDefaultPosition() }
    }

    @Test
    fun `the first playlist refresh after resuming jumps if the live edge moved ahead`() {
        givenLive(positionMs = 140_000, livePositionMs = 145_000)
        playThenResume()
        verify(exactly = 0) { player.seekToDefaultPosition() }

        every { player.currentTimeline } returns liveTimeline(defaultPositionMs = 150_000)
        listener.onTimelineChanged(
            player.currentTimeline,
            Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE,
        )
        listener.onTimelineChanged(
            player.currentTimeline,
            Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE,
        )

        verify(exactly = 1) { player.seekToDefaultPosition() }
    }

    @Test
    fun `playlist refreshes during steady playback do not jump`() {
        givenLive(positionMs = 30_000, livePositionMs = 150_000)

        listener.onIsPlayingChanged(true)
        repeat(3) {
            listener.onTimelineChanged(
                player.currentTimeline,
                Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE,
            )
        }

        verify(exactly = 0) { player.seekToDefaultPosition() }
    }

    @Test
    fun `a stream that is not live or not playing is not checked`() {
        givenLive(positionMs = 30_000, livePositionMs = 150_000)
        every { player.isCurrentMediaItemLive } returns false
        playThenResume()

        every { player.isCurrentMediaItemLive } returns true
        every { player.isPlaying } returns false
        listener.onTimelineChanged(
            player.currentTimeline,
            Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE,
        )

        verify(exactly = 0) { player.seekToDefaultPosition() }
    }

    @Test
    fun `the jump threshold is the hold-back, or 6 seconds without a duration`() {
        assertThat(isBehindLiveEdge(44_000, 50_000, holdBackMs = C.TIME_UNSET)).isFalse()
        assertThat(isBehindLiveEdge(43_999, 50_000, holdBackMs = C.TIME_UNSET)).isTrue()
        assertThat(isBehindLiveEdge(38_000, 50_000, holdBackMs = 12_000)).isFalse()
        assertThat(isBehindLiveEdge(37_999, 50_000, holdBackMs = 12_000)).isTrue()
        assertThat(isBehindLiveEdge(0, C.TIME_UNSET, holdBackMs = C.TIME_UNSET)).isFalse()
    }

    @Test
    fun `the hold-back is the window duration minus the default position`() {
        assertThat(playlistHoldBackMs(C.TIME_UNSET, 150_000)).isEqualTo(C.TIME_UNSET)
        assertThat(playlistHoldBackMs(162_000_000L, C.TIME_UNSET)).isEqualTo(C.TIME_UNSET)
        assertThat(playlistHoldBackMs(162_000_000L, 150_000)).isEqualTo(12_000)
        assertThat(playlistHoldBackMs(140_000_000L, 150_000)).isEqualTo(0)
    }

    @Test
    fun `a target offset larger than the hold-back does not keep playback from jumping`() {
        givenLive(positionMs = 140_000, livePositionMs = 150_000, holdBackMs = 4_000)

        playThenResume()

        verify(exactly = 1) { player.seekToDefaultPosition() }
    }

    private fun playThenResume() {
        listener.onIsPlayingChanged(true)
        listener.onIsPlayingChanged(false)
        listener.onIsPlayingChanged(true)
    }

    private fun givenLive(
        positionMs: Long,
        livePositionMs: Long,
        holdBackMs: Long = C.TIME_UNSET,
    ) {
        every { player.isPlaying } returns true
        every { player.isCurrentMediaItemLive } returns true
        every { player.currentPosition } returns positionMs
        every { player.currentMediaItemIndex } returns 0
        every { player.currentTimeline } returns liveTimeline(livePositionMs, holdBackMs)
    }

    @OptIn(UnstableApi::class)
    private fun liveTimeline(
        defaultPositionMs: Long,
        holdBackMs: Long = C.TIME_UNSET,
    ): Timeline = SinglePeriodTimeline(
        /* durationUs = */
        200_000_000L,
        /* isSeekable = */
        true,
        /* isDynamic = */
        true,
        /* useLiveConfiguration = */
        false,
        /* manifest = */
        null,
        MediaItem.fromUri("https://example.com/playlist.m3u8"),
    ).let { base ->
        object : ForwardingTimeline(base) {
            override fun getWindow(
                windowIndex: Int,
                window: Timeline.Window,
                defaultPositionProjectionUs: Long,
            ): Timeline.Window = super.getWindow(windowIndex, window, defaultPositionProjectionUs)
                .also {
                    it.defaultPositionUs = defaultPositionMs * 1_000
                    it.durationUs = if (holdBackMs == C.TIME_UNSET) {
                        C.TIME_UNSET
                    } else {
                        (defaultPositionMs + holdBackMs) * 1_000
                    }
                    // Larger than the gap in the jump tests, so a selection that still reads
                    // targetOffsetMs would not seek.
                    it.liveConfiguration = MediaItem.LiveConfiguration.Builder()
                        .setTargetOffsetMs(30_000)
                        .build()
                }
        }
    }

    @Test
    fun `a known video size publishes its aspect ratio`() {
        listener.onVideoSizeChanged(VideoSize.UNKNOWN)
        listener.onVideoSizeChanged(VideoSize(1920, 1080))

        assertThat(aspectRatios).hasSize(1)
        assertThat(aspectRatios.single()).isWithin(0.001f).of(16f / 9f)
    }

    @OptIn(UnstableApi::class)
    private fun playbackError(errorCode: Int) = PlaybackException("test", null, errorCode)
}
