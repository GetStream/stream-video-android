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

package io.getstream.video.android.compose.ui.components.livestream

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.getstream.video.android.compose.ui.components.video.VideoRenderer
import io.getstream.video.android.compose.ui.components.video.config.VideoRendererConfig
import io.getstream.video.android.compose.ui.components.video.config.videoRenderConfig
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.ParticipantState
import io.getstream.webrtc.android.ui.VideoTextureViewRenderer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

@Composable
internal fun LivestreamRenderer(
    call: Call,
    configuration: VideoRendererConfig = videoRenderConfig(),
    enablePausing: Boolean,
    onPausedPlayer: ((isPaused: Boolean) -> Unit)? = {},
    livestreamFlow: Flow<ParticipantState.Video?> = firstVideoEnabledParticipantVideo(
        call.state.participants,
    ),
    onAudioToggle: (Boolean) -> Unit = {},
) {
    var isPaused by rememberSaveable { mutableStateOf(false) }
    val livestream by livestreamFlow
        .filter { !isPaused }
        .collectAsStateWithLifecycle(null)
    var videoTextureView: VideoTextureViewRenderer? by remember { mutableStateOf(null) }

    Box(modifier = Modifier.fillMaxSize()) {
        VideoRenderer(
            videoRendererConfig = configuration,
            modifier = Modifier
                .fillMaxSize()
                .clickable(enabled = enablePausing) {
                    if (onPausedPlayer != null) {
                        isPaused = !isPaused
                        livestream?.track?.video?.setEnabled(!isPaused)
                        onPausedPlayer.invoke(isPaused)

                        if (isPaused) {
                            videoTextureView?.pauseVideo()
                        } else {
                            videoTextureView?.resumeVideo()
                        }
                        onAudioToggle(!isPaused)
                    }
                },
            call = call,
            video = livestream,
            onRendered = { renderer ->
                videoTextureView = renderer
            },
        )

        PausedIndicator(visible = isPaused)
    }
}

/**
 * Shows [content], the call's HLS renderer, and pauses the broadcast on tap through
 * [Call.setHlsPlaybackPaused], like [LivestreamRenderer] pauses a WebRTC livestream.
 */
@Composable
internal fun BoxScope.HlsLivestreamRenderer(
    call: Call,
    enablePausing: Boolean,
    onPausedPlayer: ((isPaused: Boolean) -> Unit)?,
    onAudioToggle: (Boolean) -> Unit,
    content: @Composable BoxScope.(Call) -> Unit,
) {
    // The call keeps the pause, so the icon comes back with it after this renderer leaves the
    // screen, for example while the host is backstage.
    val isPaused by call.hlsPlaybackPaused.collectAsStateWithLifecycle()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(enabled = enablePausing && onPausedPlayer != null) {
                val paused = !isPaused
                // Leave can ignore the pause. The callbacks would then claim a change that did not happen.
                if (!call.setHlsPlaybackPaused(paused)) return@clickable
                onPausedPlayer?.invoke(paused)
                onAudioToggle(!paused)
            },
        contentAlignment = Alignment.Center,
    ) {
        content(call)
        PausedIndicator(visible = isPaused)
    }
}

@Composable
private fun BoxScope.PausedIndicator(visible: Boolean) {
    AnimatedVisibility(
        visible = visible,
        enter = scaleIn(spring(Spring.DampingRatioMediumBouncy), initialScale = 1.5f),
        exit = scaleOut(tween(150)),
        modifier = Modifier.align(Alignment.Center),
    ) {
        Image(
            modifier = Modifier.alpha(0.75f),
            painter = painterResource(
                id = io.getstream.video.android.compose.R.drawable.stream_design_ic_play_fill,
            ),
            contentDescription = null,
        )
    }
}

/**
 * The video of the first participant in [participants] whose video is enabled, or `null` when
 * no participant has video enabled. Follows changes to both the participant list and each
 * participant's [ParticipantState.videoEnabled] / [ParticipantState.video] state.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun firstVideoEnabledParticipantVideo(
    participants: Flow<List<ParticipantState>>,
): Flow<ParticipantState.Video?> = participants
    .flatMapLatest { list ->
        if (list.isEmpty()) {
            flowOf(null)
        } else {
            combine(
                list.map { participant ->
                    participant.videoEnabled.map { enabled -> participant to enabled }
                },
            ) { pairs -> pairs.firstOrNull { (_, enabled) -> enabled }?.first }
        }
    }
    .flatMapLatest { participant -> participant?.video ?: flowOf(null) }
