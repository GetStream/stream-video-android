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

import android.os.Looper
import android.view.SurfaceView
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DataSourceException
import com.google.common.truth.Truth.assertThat
import io.getstream.video.android.core.call.hls.HlsPlaybackError
import io.getstream.video.android.core.call.hls.HlsPlaybackListener
import io.getstream.video.android.core.call.hls.HlsPlaybackState
import io.getstream.video.android.core.internal.ExperimentalStreamVideoApi
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.Duration
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@OptIn(ExperimentalStreamVideoApi::class)
internal class ExoHlsPlayerTest {

    private companion object {
        const val URL = "https://example.com/live.m3u8"
    }

    private val application = RuntimeEnvironment.getApplication()
    private val player = ExoHlsPlayerFactory().create(application, URL) as ExoHlsPlayer

    @After
    fun tearDown() {
        player.release()
    }

    @Test
    fun `creating the player does not build exoplayer until a surface is attached`() {
        assertThat(player.exoPlayer).isNull()

        player.attach(SurfaceView(application))

        val exoPlayer = player.exoPlayer!!
        assertThat(exoPlayer.currentMediaItem?.localConfiguration?.uri.toString()).isEqualTo(URL)
        assertThat(exoPlayer.playWhenReady).isTrue()
    }

    @Test
    fun `a playlist url without an m3u8 extension still plays as hls`() {
        val url = "https://example.com/playlist?token=abc"
        val player = ExoHlsPlayerFactory().create(application, url) as ExoHlsPlayer
        try {
            player.attach(SurfaceView(application))

            val mediaItem = player.exoPlayer!!.currentMediaItem!!
            assertThat(mediaItem.localConfiguration?.uri.toString()).isEqualTo(url)
            assertThat(mediaItem.localConfiguration?.mimeType).isEqualTo(MimeTypes.APPLICATION_M3U8)
        } finally {
            player.release()
        }
    }

    @Test
    fun `the stream plays as media audio`() {
        player.attach(SurfaceView(application))

        val audioAttributes = player.exoPlayer!!.audioAttributes
        assertThat(audioAttributes.usage).isEqualTo(C.USAGE_MEDIA)
        assertThat(audioAttributes.contentType).isEqualTo(C.AUDIO_CONTENT_TYPE_MOVIE)
    }

    @Test
    fun `detaching keeps playing and a later attach shows the same exoplayer`() {
        val first = SurfaceView(application)
        player.attach(first)
        val exoPlayer = player.exoPlayer

        player.detach(first)
        assertThat(player.attachedSurface).isNull()
        assertThat(exoPlayer!!.playWhenReady).isTrue()

        val second = SurfaceView(application)
        player.attach(second)
        assertThat(player.exoPlayer).isSameInstanceAs(exoPlayer)
        assertThat(player.attachedSurface).isSameInstanceAs(second)
    }

    @Test
    fun `detaching a surface that is no longer shown keeps the current surface`() {
        val first = SurfaceView(application)
        val second = SurfaceView(application)
        player.attach(first)
        player.attach(second)

        player.detach(first)

        assertThat(player.attachedSurface).isSameInstanceAs(second)
        assertThat(player.exoPlayer!!.playWhenReady).isTrue()
    }

    @Test
    fun `audio muted before the first attach applies to the new exoplayer`() {
        player.setAudioEnabled(false)
        player.attach(SurfaceView(application))
        assertThat(player.exoPlayer!!.volume).isEqualTo(0f)
        assertThat(player.exoPlayer!!.playWhenReady).isTrue()

        player.setAudioEnabled(true)
        assertThat(player.exoPlayer!!.volume).isEqualTo(1f)
    }

    @Test
    fun `audio toggled from another thread applies on the main thread`() {
        player.attach(SurfaceView(application))

        thread { player.setAudioEnabled(false) }.join()
        assertThat(player.exoPlayer!!.volume).isEqualTo(1f)
        shadowOf(Looper.getMainLooper()).idle()
        assertThat(player.exoPlayer!!.volume).isEqualTo(0f)

        thread { player.setAudioEnabled(true) }.join()
        shadowOf(Looper.getMainLooper()).idle()
        assertThat(player.exoPlayer!!.volume).isEqualTo(1f)
    }

    @Test
    fun `audio muted from another thread before the first attach applies to the new exoplayer`() {
        thread { player.setAudioEnabled(false) }.join()
        shadowOf(Looper.getMainLooper()).idle()

        player.attach(SurfaceView(application))

        assertThat(player.exoPlayer!!.volume).isEqualTo(0f)
    }

    @Test
    fun `release from another thread runs on the main thread and ends playback`() {
        val surface = SurfaceView(application)
        player.attach(surface)

        thread { player.release() }.join()
        assertThat(player.exoPlayer).isNotNull()
        shadowOf(Looper.getMainLooper()).idle()

        assertThat(player.exoPlayer).isNull()
        player.attach(surface)
        player.detach(surface)
        player.setAudioEnabled(false)
        assertThat(player.exoPlayer).isNull()
    }

    @Test
    fun `metrics are read only while exoplayer exists`() {
        assertThat(player.readPlaybackMetrics()).isNull()

        player.attach(SurfaceView(application))
        val metrics = player.readPlaybackMetrics()!!
        assertThat(metrics.droppedFrames).isEqualTo(0)
        assertThat(metrics.liveLatencyMs).isAtLeast(0)

        player.release()
        assertThat(player.readPlaybackMetrics()).isNull()
    }

    @Test
    fun `a listener set after release is never called`() {
        val states = mutableListOf<HlsPlaybackState>()
        player.attach(SurfaceView(application))
        player.release()

        player.setPlaybackListener(
            object : HlsPlaybackListener {
                override fun onPlaybackStateChanged(state: HlsPlaybackState) {
                    states += state
                }

                override fun onPlaybackError(error: HlsPlaybackError) = Unit
            },
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertThat(states).isEmpty()
    }

    @Test
    fun `buffering is loading before the first play, seeking after a seek, else a stall`() {
        fun state(hasPlayed: Boolean, seeking: Boolean) = hlsPlaybackStateOf(
            playbackState = Player.STATE_BUFFERING,
            playWhenReady = true,
            isPlaying = false,
            hasPlayed = hasPlayed,
            seeking = seeking,
        )

        assertThat(state(hasPlayed = false, seeking = false)).isEqualTo(HlsPlaybackState.Loading)
        assertThat(state(hasPlayed = true, seeking = true)).isEqualTo(HlsPlaybackState.Seeking)
        assertThat(state(hasPlayed = true, seeking = false)).isEqualTo(HlsPlaybackState.Buffering)
    }

    @Test
    fun `playback state maps playing, paused, ended and idle`() {
        fun state(playbackState: Int, playWhenReady: Boolean, isPlaying: Boolean) =
            hlsPlaybackStateOf(
                playbackState,
                playWhenReady,
                isPlaying,
                hasPlayed = true,
                seeking = false,
            )

        assertThat(state(Player.STATE_READY, playWhenReady = true, isPlaying = true))
            .isEqualTo(HlsPlaybackState.Playing)
        assertThat(state(Player.STATE_BUFFERING, playWhenReady = false, isPlaying = false))
            .isEqualTo(HlsPlaybackState.Paused)
        assertThat(state(Player.STATE_READY, playWhenReady = true, isPlaying = false))
            .isEqualTo(HlsPlaybackState.Paused)
        assertThat(state(Player.STATE_ENDED, playWhenReady = true, isPlaying = false))
            .isEqualTo(HlsPlaybackState.Ended)
        assertThat(state(Player.STATE_IDLE, playWhenReady = true, isPlaying = false)).isNull()
    }

    @Test
    fun `playback that never starts stops with a load timeout`() {
        val errors = mutableListOf<HlsPlaybackError>()
        player.setPlaybackListener(
            object : HlsPlaybackListener {
                override fun onPlaybackStateChanged(state: HlsPlaybackState) = Unit

                override fun onPlaybackError(error: HlsPlaybackError) {
                    errors += error
                }
            },
        )
        player.attach(SurfaceView(application))

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FIRST_FRAME_TIMEOUT_MS))

        assertThat(errors).containsExactly(
            HlsPlaybackError(reason = HlsPlaybackError.Reason.Network, code = ERROR_LOAD_TIMEOUT),
        )
        assertThat(player.exoPlayer!!.playbackState).isEqualTo(Player.STATE_IDLE)
    }

    @Test
    fun `a pause holds across attaches until playback resumes`() {
        player.attach(SurfaceView(application))

        player.setPaused(true)
        assertThat(player.exoPlayer!!.playWhenReady).isFalse()
        player.attach(SurfaceView(application))
        assertThat(player.exoPlayer!!.playWhenReady).isFalse()

        player.setPaused(false)
        assertThat(player.exoPlayer!!.playWhenReady).isTrue()
    }

    @Test
    fun `a pause before the first attach builds a paused player`() {
        player.setPaused(true)

        player.attach(SurfaceView(application))

        assertThat(player.exoPlayer!!.playWhenReady).isFalse()
    }

    @Test
    fun `a pause from another thread applies on the main thread`() {
        player.attach(SurfaceView(application))

        thread { player.setPaused(true) }.join()
        assertThat(player.exoPlayer!!.playWhenReady).isTrue()
        shadowOf(Looper.getMainLooper()).idle()

        assertThat(player.exoPlayer!!.playWhenReady).isFalse()
    }

    @Test
    fun `a paused player does not time out, and the clock restarts on resume`() {
        val errors = mutableListOf<HlsPlaybackError>()
        player.setPlaybackListener(
            object : HlsPlaybackListener {
                override fun onPlaybackStateChanged(state: HlsPlaybackState) = Unit

                override fun onPlaybackError(error: HlsPlaybackError) {
                    errors += error
                }
            },
        )
        player.attach(SurfaceView(application))
        val looper = shadowOf(Looper.getMainLooper())

        looper.idleFor(Duration.ofMillis(FIRST_FRAME_TIMEOUT_MS / 2))
        player.setPaused(true)
        looper.idleFor(Duration.ofMillis(FIRST_FRAME_TIMEOUT_MS))
        assertThat(errors).isEmpty()

        player.setPaused(false)
        looper.idleFor(Duration.ofMillis(FIRST_FRAME_TIMEOUT_MS - 1))
        assertThat(errors).isEmpty()
        looper.idleFor(Duration.ofMillis(1))
        assertThat(errors.map { it.code }).containsExactly(ERROR_LOAD_TIMEOUT)

        player.setPaused(true)
        player.setPaused(false)
        looper.idleFor(Duration.ofMillis(FIRST_FRAME_TIMEOUT_MS))
        assertThat(errors).hasSize(1)
    }

    @Test
    fun `a pause after release is ignored`() {
        player.attach(SurfaceView(application))
        player.release()

        player.setPaused(true)

        assertThat(player.exoPlayer).isNull()
    }

    @Test
    fun `a load error is named after its data source reason`() {
        val connectionFailed = IOException(
            DataSourceException(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED),
        )

        assertThat(loadErrorCodeName(connectionFailed))
            .isEqualTo("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        assertThat(loadErrorCodeName(IOException())).isEqualTo("ERROR_CODE_IO_UNSPECIFIED")
    }

    @Test
    fun `aspect ratio uses the display shape and stays unknown without a frame size`() {
        assertThat(videoAspectRatioOf(VideoSize(1920, 1080))).isWithin(0.001f).of(16f / 9f)
        assertThat(videoAspectRatioOf(VideoSize(960, 1080, 2f))).isWithin(0.001f).of(16f / 9f)
        assertThat(videoAspectRatioOf(VideoSize.UNKNOWN)).isNull()
    }
}
