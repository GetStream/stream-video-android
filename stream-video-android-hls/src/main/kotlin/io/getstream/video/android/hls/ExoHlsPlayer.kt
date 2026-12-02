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

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSourceException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import io.getstream.video.android.core.StreamVideoBuilder
import io.getstream.video.android.core.call.hls.HlsPlaybackError
import io.getstream.video.android.core.call.hls.HlsPlaybackListener
import io.getstream.video.android.core.call.hls.HlsPlaybackMetrics
import io.getstream.video.android.core.call.hls.HlsPlaybackState
import io.getstream.video.android.core.call.hls.HlsPlayer
import io.getstream.video.android.core.call.hls.HlsPlayerFactory
import io.getstream.video.android.core.internal.ExperimentalStreamVideoApi
import io.getstream.video.android.core.internal.InternalStreamVideoApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import kotlin.math.roundToInt

/**
 * Plays HLS broadcasts with Media3 ExoPlayer. Register it on [StreamVideoBuilder] and opt into
 * HLS on the join. `LivestreamPlayer` shows the broadcast when the call's playback type is HLS.
 *
 * ```kotlin
 * StreamVideoBuilder(
 *     context = context,
 *     apiKey = apiKey,
 *     user = user,
 *     token = token,
 *     hlsPlayerFactory = ExoHlsPlayerFactory(),
 * ).build()
 *
 * call.join(enableHlsPlayback = true)
 * ```
 */
@ExperimentalStreamVideoApi
public class ExoHlsPlayerFactory : HlsPlayerFactory() {

    @InternalStreamVideoApi
    override fun create(context: Context, playlistUrl: String): HlsPlayer =
        ExoHlsPlayer(context.applicationContext, playlistUrl)
}

/**
 * [HlsPlayer] backed by ExoPlayer. ExoPlayer is bound to the thread that builds it, so it is built
 * on the main thread at the first [attach] rather than when the call joins.
 *
 * Failed loads are retried, see [HlsLoadErrorHandlingPolicy]. Before the first frame that has a
 * limit: playback that has not started [FIRST_FRAME_TIMEOUT_MS] after the player was built stops
 * with the error [ERROR_LOAD_TIMEOUT]. A pause stops that clock, and resuming starts it again.
 */
@OptIn(ExperimentalStreamVideoApi::class)
internal class ExoHlsPlayer(
    private val context: Context,
    override val playlistUrl: String,
) : HlsPlayer {

    private val mainHandler = Handler(Looper.getMainLooper())

    private val _videoAspectRatio = MutableStateFlow<Float?>(null)
    override val videoAspectRatio: StateFlow<Float?> = _videoAspectRatio.asStateFlow()

    // Main thread only.
    private var player: ExoPlayer? = null
    private var surface: SurfaceView? = null
    private var audioEnabled = true
    private var paused = false
    private var released = false
    private var playbackListener: HlsPlaybackListener? = null
    private var reportedState: HlsPlaybackState? = null
    private var hasPlayed = false
    private var seeking = false
    private var droppedFrames = 0
    private val segmentBitrate = SegmentBitrateMeter()
    private val timelineWindow = Timeline.Window()
    private val firstFrameTimeout = Runnable(::onFirstFrameTimeout)

    internal val exoPlayer: ExoPlayer? get() = player
    internal val attachedSurface: SurfaceView? get() = surface

    override fun attach(surfaceView: SurfaceView) {
        if (released) return
        val player = player ?: buildPlayer().also { player = it }
        if (surface !== surfaceView) {
            surface?.let(player::clearVideoSurfaceView)
            player.setVideoSurfaceView(surfaceView)
            surface = surfaceView
            fitSurfaceToVideo()
        }
        player.playWhenReady = !paused
    }

    override fun detach(surfaceView: SurfaceView) {
        if (released || surface !== surfaceView) return
        player?.clearVideoSurfaceView(surfaceView)
        surface = null
    }

    override fun setAudioEnabled(enabled: Boolean) {
        runOnMain {
            audioEnabled = enabled
            player?.volume = volumeFor(enabled)
        }
    }

    override fun setPaused(paused: Boolean) = runOnMain {
        if (released || this.paused == paused) return@runOnMain
        this.paused = paused
        val player = player ?: return@runOnMain
        if (paused) {
            // A viewer who paused before the first frame did not fail to load.
            mainHandler.removeCallbacks(firstFrameTimeout)
            player.pause()
            return@runOnMain
        }
        // An idle player already timed out, see onFirstFrameTimeout.
        if (!hasPlayed && player.playbackState != Player.STATE_IDLE) {
            mainHandler.postDelayed(firstFrameTimeout, FIRST_FRAME_TIMEOUT_MS)
        } else if (player.isCurrentMediaItemLive) {
            player.seekToDefaultPosition()
        }
        player.play()
    }

    override fun release() {
        runOnMain(::releaseOnMain)
    }

    override fun setPlaybackListener(listener: HlsPlaybackListener?) = runOnMain {
        if (released) return@runOnMain
        playbackListener = listener
        reportedState = null
        player?.let(::reportState)
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    override fun readPlaybackMetrics(): HlsPlaybackMetrics? {
        val player = player ?: return null
        val format = player.videoFormat
        return HlsPlaybackMetrics(
            bitrateKbps = segmentBitrate.bitrateKbps(),
            bufferLengthMs = player.totalBufferedDuration,
            liveLatencyMs = liveLatencyMs(
                programDateOffsetMs = player.currentLiveOffset,
                playlistEdgeLatencyMs = playlistEdgeLatencyMs(player),
            ),
            droppedFrames = droppedFrames,
            width = format?.width?.takeIf { it != Format.NO_VALUE } ?: player.videoSize.width,
            height = format?.height?.takeIf { it != Format.NO_VALUE } ?: player.videoSize.height,
        )
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun releaseOnMain() {
        if (released) return
        released = true
        mainHandler.removeCallbacks(firstFrameTimeout)
        surface = null
        playbackListener = null
        player?.release()
        player = null
    }

    private fun reportState(player: Player) {
        val state = hlsPlaybackStateOf(
            playbackState = player.playbackState,
            playWhenReady = player.playWhenReady,
            isPlaying = player.isPlaying,
            hasPlayed = hasPlayed,
            seeking = seeking,
        ) ?: return
        if (state == HlsPlaybackState.Playing) {
            hasPlayed = true
            seeking = false
            mainHandler.removeCallbacks(firstFrameTimeout)
        }
        if (state == reportedState) return
        reportedState = state
        playbackListener?.onPlaybackStateChanged(state)
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun buildPlayer(): ExoPlayer {
        val player = ExoPlayer.Builder(context)
            // Retries loads through network loss instead of failing after a few seconds offline.
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(context)
                    .setLoadErrorHandlingPolicy(HlsLoadErrorHandlingPolicy()),
            )
            // An HLS viewer has no WebRTC audio, so the stream takes media audio focus: it pauses
            // for a phone call and resumes after, and pauses when headphones are unplugged.
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus = */
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            // Keeps the CPU and Wi-Fi awake while the stream plays in the background.
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        try {
            player.addListener(
                ExoHlsPlayerListener(player) {
                    _videoAspectRatio.value = it
                    fitSurfaceToVideo()
                },
            )
            player.addListener(
                object : Player.Listener {
                    override fun onPositionDiscontinuity(
                        oldPosition: Player.PositionInfo,
                        newPosition: Player.PositionInfo,
                        reason: Int,
                    ) {
                        if (reason == Player.DISCONTINUITY_REASON_SEEK) seeking = true
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        playbackListener?.onPlaybackError(hlsPlaybackErrorOf(error))
                    }

                    override fun onRenderedFirstFrame() {
                        playbackListener?.onFirstFrameRendered()
                    }

                    override fun onEvents(player: Player, events: Player.Events) {
                        if (events.containsAny(
                                Player.EVENT_PLAYBACK_STATE_CHANGED,
                                Player.EVENT_PLAY_WHEN_READY_CHANGED,
                                Player.EVENT_IS_PLAYING_CHANGED,
                            )
                        ) {
                            reportState(player)
                        }
                    }
                },
            )
            player.addAnalyticsListener(
                object : AnalyticsListener {
                    override fun onDroppedVideoFrames(
                        eventTime: AnalyticsListener.EventTime,
                        droppedFrames: Int,
                        elapsedMs: Long,
                    ) {
                        this@ExoHlsPlayer.droppedFrames += droppedFrames
                    }

                    override fun onLoadCompleted(
                        eventTime: AnalyticsListener.EventTime,
                        loadEventInfo: LoadEventInfo,
                        mediaLoadData: MediaLoadData,
                    ) {
                        if (!countsAsMeasuredSegment(
                                mediaLoadData.dataType,
                                mediaLoadData.trackType,
                            )
                        ) {
                            return
                        }
                        val startMs = mediaLoadData.mediaStartTimeMs
                        val endMs = mediaLoadData.mediaEndTimeMs
                        if (startMs == C.TIME_UNSET || endMs == C.TIME_UNSET) return
                        segmentBitrate.add(loadEventInfo.bytesLoaded, endMs - startMs)
                    }

                    override fun onLoadError(
                        eventTime: AnalyticsListener.EventTime,
                        loadEventInfo: LoadEventInfo,
                        mediaLoadData: MediaLoadData,
                        error: IOException,
                        wasCanceled: Boolean,
                    ) {
                        if (!wasCanceled) playbackListener?.onLoadError(loadErrorCodeName(error))
                    }
                },
            )
            player.volume = volumeFor(audioEnabled)
            // Set the MIME type so playlist URLs without an .m3u8 extension still play as HLS.
            player.setMediaItem(
                MediaItem.Builder()
                    .setUri(playlistUrl)
                    .setMimeType(MimeTypes.APPLICATION_M3U8)
                    .build(),
            )
            player.prepare()
            if (!paused) mainHandler.postDelayed(firstFrameTimeout, FIRST_FRAME_TIMEOUT_MS)
        } catch (error: Throwable) {
            player.release()
            throw error
        }
        return player
    }

    private fun onFirstFrameTimeout() {
        val player = player ?: return
        if (released || hasPlayed) return
        player.stop()
        // Loads that fail for good stop playback before this, so a retried or hung load got here.
        playbackListener?.onPlaybackError(
            HlsPlaybackError(reason = HlsPlaybackError.Reason.Network, code = ERROR_LOAD_TIMEOUT),
        )
    }

    private fun fitSurfaceToVideo() {
        val player = player ?: return
        surface?.holder?.let { fitSurfaceToVideo(it, player.videoSize) }
    }

    private fun volumeFor(enabled: Boolean): Float = if (enabled) 1f else 0f

    /** Distance from the playhead to the end of the playlist, when it carries no program date time. */
    private fun playlistEdgeLatencyMs(player: Player): Long {
        val timeline = player.currentTimeline
        if (timeline.isEmpty) return 0
        val window = timeline.getWindow(player.currentMediaItemIndex, timelineWindow)
        if (window.durationUs == C.TIME_UNSET) return 0
        return Util.usToMs(window.durationUs) - player.contentPosition
    }
}

/** Maps an ExoPlayer error to the SDK's error, keeping ExoPlayer's name for it as the code. */
@OptIn(ExperimentalStreamVideoApi::class)
internal fun hlsPlaybackErrorOf(error: PlaybackException): HlsPlaybackError =
    HlsPlaybackError(reason = hlsPlaybackErrorReasonOf(error.errorCode), code = error.errorCodeName)

@OptIn(ExperimentalStreamVideoApi::class)
internal fun hlsPlaybackErrorReasonOf(errorCode: Int): HlsPlaybackError.Reason = when (errorCode) {
    PlaybackException.ERROR_CODE_TIMEOUT,
    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    -> HlsPlaybackError.Reason.Network

    PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
    PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
    PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
    -> HlsPlaybackError.Reason.Source

    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
    PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
    PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
    -> HlsPlaybackError.Reason.Decoder

    else -> HlsPlaybackError.Reason.Other
}

/**
 * Maps ExoPlayer's state to the state the SDK derives stalls from. Buffering before the first
 * play is [HlsPlaybackState.Loading], and after a seek [HlsPlaybackState.Seeking], so neither
 * counts as a stall. Null while idle.
 */
internal fun hlsPlaybackStateOf(
    playbackState: @Player.State Int,
    playWhenReady: Boolean,
    isPlaying: Boolean,
    hasPlayed: Boolean,
    seeking: Boolean,
): HlsPlaybackState? = when {
    playbackState == Player.STATE_IDLE -> null
    playbackState == Player.STATE_ENDED -> HlsPlaybackState.Ended
    isPlaying -> HlsPlaybackState.Playing
    !playWhenReady -> HlsPlaybackState.Paused
    playbackState == Player.STATE_BUFFERING -> when {
        !hasPlayed -> HlsPlaybackState.Loading
        seeking -> HlsPlaybackState.Seeking
        else -> HlsPlaybackState.Buffering
    }
    // Ready with playWhenReady set but not playing: playback is suppressed, e.g. by audio focus.
    else -> HlsPlaybackState.Paused
}

/**
 * Publishes the stream's aspect ratio and keeps playback near the live edge.
 *
 * A live stream that stops playing falls behind its edge: a stall, or a pause for audio focus or
 * unplugged headphones, resumes where it stopped while the broadcast moved on. When playback
 * resumes, the listener jumps to the live edge if it is behind by more than the playlist
 * hold-back, see [isBehindLiveEdge]. The first play is not a resume. It also rejoins the edge
 * when playback falls behind the live window. Other errors are left to the player's default
 * handling.
 */
internal class ExoHlsPlayerListener(
    private val player: Player,
    private val onVideoAspectRatio: (Float) -> Unit,
) : Player.Listener {

    private val window = Timeline.Window()
    private var hasPlayed = false

    /** Set when playback resumes, cleared by the next playlist refresh. */
    private var resumed = false

    override fun onVideoSizeChanged(videoSize: VideoSize) {
        videoAspectRatioOf(videoSize)?.let(onVideoAspectRatio)
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (!isPlaying) return
        if (hasPlayed) {
            resumed = true
            jumpToLiveEdgeIfBehind()
        }
        hasPlayed = true
    }

    // The playlist refresh that moves the live position can arrive after playback resumed.
    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        if (!resumed || reason != Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE) return
        resumed = false
        jumpToLiveEdgeIfBehind()
    }

    private fun jumpToLiveEdgeIfBehind() {
        if (!player.isPlaying || !player.isCurrentMediaItemLive) return
        val timeline = player.currentTimeline
        if (timeline.isEmpty) return
        // Measured against the default position, the live start point. The tolerance is the
        // hold-back already in the window, not liveConfiguration.targetOffsetMs: with program
        // date time that offset also contains the gap between the clock and the playlist edge.
        val liveWindow = timeline.getWindow(player.currentMediaItemIndex, window)
        val behind = isBehindLiveEdge(
            positionMs = player.currentPosition,
            livePositionMs = liveWindow.defaultPositionMs,
            holdBackMs = playlistHoldBackMs(liveWindow.durationUs, liveWindow.defaultPositionMs),
        )
        if (behind) player.seekToDefaultPosition()
    }

    override fun onPlayerError(error: PlaybackException) {
        // The live window moved past the playback position, e.g. after a stall or a long pause.
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            player.seekToDefaultPosition()
            player.prepare()
        }
    }
}

/**
 * True when [positionMs] is behind [livePositionMs], the window's default position, by more than
 * [holdBackMs]. That is the playlist hold-back, the end of the window minus the default position,
 * or [DEFAULT_LIVE_EDGE_TOLERANCE_MS] when the window has no duration. Playback is then more than
 * twice the hold-back behind the playlist edge, so the normal offset and small drift never count.
 */
internal fun isBehindLiveEdge(
    positionMs: Long,
    livePositionMs: Long,
    holdBackMs: Long,
): Boolean {
    if (livePositionMs == C.TIME_UNSET) return false
    val toleranceMs = if (holdBackMs == C.TIME_UNSET) {
        DEFAULT_LIVE_EDGE_TOLERANCE_MS
    } else {
        holdBackMs
    }
    return livePositionMs - positionMs > toleranceMs
}

/**
 * The playlist hold-back, in milliseconds: how far [defaultPositionMs] sits behind the end of a
 * window of [durationUs]. [C.TIME_UNSET] when the window has no duration, so the caller uses
 * [DEFAULT_LIVE_EDGE_TOLERANCE_MS].
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun playlistHoldBackMs(durationUs: Long, defaultPositionMs: Long): Long {
    if (durationUs == C.TIME_UNSET || defaultPositionMs == C.TIME_UNSET) return C.TIME_UNSET
    val holdBackMs = Util.usToMs(durationUs) - defaultPositionMs
    return if (holdBackMs < 0L) 0L else holdBackMs
}

/** How long the player retries before the first frame, before it gives up. */
internal const val FIRST_FRAME_TIMEOUT_MS = 60_000L

/** Error reported when playback has not started within [FIRST_FRAME_TIMEOUT_MS]. */
internal const val ERROR_LOAD_TIMEOUT = "load_timeout"

/**
 * Names a load error like a playback error, for example `ERROR_CODE_IO_NETWORK_CONNECTION_FAILED`.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun loadErrorCodeName(error: IOException): String {
    val reason = generateSequence<Throwable>(error, Throwable::cause)
        .filterIsInstance<DataSourceException>()
        .firstOrNull()
        ?.reason
        ?: PlaybackException.ERROR_CODE_IO_UNSPECIFIED
    return PlaybackException.getErrorCodeName(reason)
}

/** How far behind the live start point playback may resume when the window has no duration. */
internal const val DEFAULT_LIVE_EDGE_TOLERANCE_MS = 6_000L

/**
 * Sizes the buffer of [holder] to [videoSize]. ExoPlayer stretches each frame over the buffer, so
 * a buffer of the video's size lets the compositor scale it into the view, which the renderer keeps
 * at the video's aspect ratio: the frame is fitted rather than stretched or cropped. Does nothing
 * while the size is unknown.
 */
internal fun fitSurfaceToVideo(holder: SurfaceHolder, videoSize: VideoSize) {
    if (videoSize.width <= 0 || videoSize.height <= 0) return
    val width = (videoSize.width * videoSize.pixelWidthHeightRatio).roundToInt()
    holder.setFixedSize(width, videoSize.height)
}

/** Display aspect ratio of [videoSize], accounting for non-square pixels. Null while unknown. */
internal fun videoAspectRatioOf(videoSize: VideoSize): Float? {
    if (videoSize.width <= 0 || videoSize.height <= 0) return null
    return videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
}
