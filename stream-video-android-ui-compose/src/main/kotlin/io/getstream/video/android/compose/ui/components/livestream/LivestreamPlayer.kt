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

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.getstream.video.android.compose.ui.components.livestream.state.LivestreamState
import io.getstream.video.android.compose.ui.components.video.config.VideoRendererConfig
import io.getstream.video.android.compose.ui.components.video.config.videoRenderConfig
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.ParticipantState
import io.getstream.video.android.core.RealtimeConnection
import io.getstream.video.android.core.call.hls.HlsPlaybackState
import io.getstream.video.android.core.internal.ExperimentalStreamVideoApi
import io.getstream.video.android.core.model.PlaybackType
import io.getstream.video.android.core.sorting.bySourcePriority
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import stream.video.sfu.models.ParticipantSource

/**
 * Renders a livestream video player UI based on the current state of the provided [call].
 *
 * This composable adapts its content based on the [livestreamState], displaying backstage,
 * live, ended, or error views accordingly. It supports pause/resume controls, retry logic,
 * and customizable UI slots for various livestream stages.
 *
 * @param modifier Modifier used to style the livestream container.
 * @param call The call instance providing state and media tracks for rendering.
 * @param enablePausing Whether the livestream video can be paused and resumed by the viewer.
 * @param onPausedPlayer Callback to observe pause/resume interactions.
 * @param backstageContent UI shown when the host hasn't started the livestream.
 * @param videoRendererConfig Configuration for how the video is rendered internally.
 * @param livestreamFlow A Flow emitting the video track of the host or primary speaker.
 * @param rendererContent UI responsible for rendering the host’s video stream.
 * @param overlayContent UI layered on top of the video for participant counts, controls, etc.
 * @param liveStreamEndedContent UI shown when the livestream has ended.
 * @param liveStreamHostVideoNotAvailableContent UI shown when the host has no video available.
 * @param liveStreamErrorContent UI shown in case of an error joining or rendering the livestream.
 * @param onRetryJoin Callback triggered when retrying to join the livestream after a failure.
 * @param hlsContent UI that plays the broadcast when the call joined over HLS, typically
 * `{ call -> HlsVideoRenderer(call) }` from the `stream-video-android-hls` module. It replaces
 * [rendererContent] while the call is live; the audio toggle mutes the broadcast through
 * [Call.setIncomingAudioEnabled]. [enablePausing] and [onPausedPlayer] apply to it as well: a tap
 * pauses the broadcast through [Call.setHlsPlaybackPaused]. When null, HLS calls render like
 * WebRTC calls.
 *
 */

@OptIn(ExperimentalStreamVideoApi::class)
@Composable
public fun LivestreamPlayer(
    modifier: Modifier = Modifier,
    call: Call,
    enablePausing: Boolean = true,
    onPausedPlayer: ((isPaused: Boolean) -> Unit)? = {},
    backstageContent: @Composable BoxScope.(Call) -> Unit = {
        LivestreamBackStage(call)
    },
    videoRendererConfig: VideoRendererConfig = videoRenderConfig(),
    livestreamFlow: Flow<ParticipantState.Video?> =
        call.state.participants.flatMapLatest { participants ->
            // Re-sort by ingress source priority before picking. The grid-level preset
            // already orders ingress sources first, but applying the livestream-specific
            // priority here makes the picker independent of whatever preset is active —
            // changing the grid preset cannot accidentally affect the livestream host.
            // Stable sort preserves the upstream order among equal-priority participants.
            val sorted = participants.sortedWith(
                bySourcePriority(
                    ParticipantSource.PARTICIPANT_SOURCE_RTMP,
                    ParticipantSource.PARTICIPANT_SOURCE_WHIP,
                    ParticipantSource.PARTICIPANT_SOURCE_SRT,
                    ParticipantSource.PARTICIPANT_SOURCE_RTSP,
                ),
            )
            if (sorted.isEmpty()) {
                flow { emit(null) }
            } else {
                combine(
                    sorted.map { participant ->
                        participant.videoEnabled.map { enabled -> participant to enabled }
                    },
                ) { pairs ->
                    pairs.firstOrNull { (_, enabled) -> enabled }?.first
                }
            }
        }.flatMapLatest { participant ->
            participant?.video ?: flow { emit(null) }
        },
    rendererContent: @Composable BoxScope.(Call) -> Unit = defaultRenderer,
    overlayContent: @Composable BoxScope.(Call) -> Unit = defaultLivestreamPlayerOverlay,
    liveStreamEndedContent: @Composable BoxScope.(Call) -> Unit = {
        LivestreamEndedUi(call)
    },
    liveStreamHostVideoNotAvailableContent: @Composable BoxScope.(Call) -> Unit = {
        HostVideoNotAvailableUi(call)
    },
    liveStreamErrorContent: @Composable BoxScope.(Call, () -> Unit) -> Unit = { _, retryJoin ->
        LivestreamErrorUi(call, retryJoin)
    },
    onRetryJoin: () -> Unit = {},
    hlsContent: (@Composable BoxScope.(Call) -> Unit)? = null,
) {
    val (isAudioEnabled, onAudioToggle) = rememberAudioToggleState(call)

    val playbackType by call.state.playbackType.collectAsStateWithLifecycle()
    val hlsRenderer = hlsContent?.takeIf { playbackType is PlaybackType.Hls }

    val wrappedRenderer = wrapRendererContent(
        call = call,
        enablePausing = enablePausing,
        onPausedPlayer = onPausedPlayer,
        videoRendererConfig = videoRendererConfig,
        livestreamFlow = livestreamFlow,
        onAudioToggle = onAudioToggle,
        rendererContent = rendererContent,
    )

    val wrappedOverlay = wrapOverlayContent(
        call = call,
        isAudioEnabled = isAudioEnabled,
        onAudioToggle = onAudioToggle,
        overlayContent = overlayContent,
    )

    val livestream by livestreamFlow.collectAsStateWithLifecycle(initialValue = null)
    val hlsPlaybackState by call.state.hlsPlaybackState.collectAsStateWithLifecycle()
    val hlsPlaybackError by call.state.hlsPlaybackError.collectAsStateWithLifecycle()
    // An HLS call has no participants, so the broadcast itself stands in for the host video
    // until it ends.
    val hostVideoAvailable = if (hlsRenderer != null) {
        hlsPlaybackState != HlsPlaybackState.Ended
    } else {
        livestream?.enabled == true
    }
    val hlsFailed = hlsRenderer != null && hlsPlaybackError != null

    val connection by call.state.connection.collectAsStateWithLifecycle()
    val endedAt by call.state.endedAt.collectAsStateWithLifecycle()
    val backstage by call.state.backstage.collectAsStateWithLifecycle()
    var hasJoinedSuccessfully by rememberSaveable { mutableStateOf(false) }
    var livestreamState by rememberSaveable { mutableStateOf(LivestreamState.INITIAL) }

    LaunchedEffect(connection, endedAt, backstage, hlsFailed) {
        if (connection is RealtimeConnection.Connected) hasJoinedSuccessfully = true
        livestreamState = nextLivestreamState(
            current = livestreamState,
            connection = connection,
            ended = endedAt != null,
            backstage = backstage,
            hasJoined = hasJoinedSuccessfully,
            hlsFailed = hlsFailed,
        )
    }

    LivestreamPlayerImpl(
        modifier = modifier,
        call = call,
        enablePausing = enablePausing,
        onPausedPlayer = onPausedPlayer,
        backstageContent = backstageContent,
        videoRendererConfig = videoRendererConfig,
        livestreamFlow = livestreamFlow,
        hostVideoAvailable = hostVideoAvailable,
        livestreamState = livestreamState,
        rendererContent = hlsRenderer?.let { renderer ->
            {
                HlsLivestreamRenderer(
                    call = it,
                    enablePausing = enablePausing,
                    onPausedPlayer = onPausedPlayer,
                    onAudioToggle = onAudioToggle,
                    content = renderer,
                )
            }
        } ?: wrappedRenderer,
        overlayContent = wrappedOverlay,
        liveStreamEndedContent = liveStreamEndedContent,
        liveStreamHostVideoNotAvailableContent = liveStreamHostVideoNotAvailableContent,
        liveStreamErrorContent = liveStreamErrorContent,
        onRetryJoin = onRetryJoin,
    )
}

/**
 * Returns the livestream state for the call's current [connection].
 *
 * An ended call leaves right away, so [ended] and a disconnect can arrive together. A joined
 * viewer then still sees the ended state rather than staying on the live one. A live call whose
 * HLS playback failed ([hlsFailed]), and a reconnect that gave up, show the error state.
 */
internal fun nextLivestreamState(
    current: LivestreamState,
    connection: RealtimeConnection,
    ended: Boolean,
    backstage: Boolean,
    hasJoined: Boolean,
    hlsFailed: Boolean = false,
): LivestreamState = when (connection) {
    is RealtimeConnection.Connected -> when {
        ended -> LivestreamState.ENDED
        backstage -> LivestreamState.BACKSTAGE
        hlsFailed -> LivestreamState.ERROR
        else -> LivestreamState.LIVE
    }

    is RealtimeConnection.Failed,
    RealtimeConnection.ReconnectingFailed,
    -> LivestreamState.ERROR
    is RealtimeConnection.InProgress -> LivestreamState.JOINING
    else -> if (ended && hasJoined) LivestreamState.ENDED else current
}

@Composable
internal fun LivestreamPlayerImpl(
    modifier: Modifier = Modifier,
    call: Call,
    enablePausing: Boolean,
    onPausedPlayer: ((isPaused: Boolean) -> Unit)?,
    backstageContent: @Composable BoxScope.(Call) -> Unit,
    videoRendererConfig: VideoRendererConfig,
    livestreamFlow: Flow<ParticipantState.Video?>,
    hostVideoAvailable: Boolean,
    livestreamState: LivestreamState,
    rendererContent: @Composable BoxScope.(Call) -> Unit,
    overlayContent: @Composable BoxScope.(Call) -> Unit,
    liveStreamEndedContent: @Composable BoxScope.(Call) -> Unit,
    liveStreamHostVideoNotAvailableContent: @Composable BoxScope.(
        Call,
    ) -> Unit,
    liveStreamErrorContent: @Composable BoxScope.(
        Call,
        () -> Unit,
    ) -> Unit,
    onRetryJoin: () -> Unit,
) {
    Box(
        modifier = modifier.fillMaxSize(),
    ) {
        when (livestreamState) {
            LivestreamState.INITIAL -> {
                LivestreamPlayerCompatibilityContent(
                    call,
                    backstageContent = backstageContent,
                    rendererContent = rendererContent,
                    overlayContent = overlayContent,
                )
            }

            LivestreamState.JOINING -> {
            }

            LivestreamState.BACKSTAGE -> {
                backstageContent.invoke(this, call)
            }

            LivestreamState.LIVE -> {
                if (hostVideoAvailable) {
                    rendererContent.invoke(this, call)
                } else {
                    liveStreamHostVideoNotAvailableContent.invoke(this, call)
                }
                overlayContent.invoke(this, call)
            }

            LivestreamState.ERROR -> {
                liveStreamErrorContent.invoke(this, call, onRetryJoin)
            }

            LivestreamState.ENDED -> {
                liveStreamEndedContent.invoke(this, call)
            }
        }
    }
}

@Composable
private fun BoxScope.LivestreamPlayerCompatibilityContent(
    call: Call,
    backstageContent: @Composable BoxScope.(Call) -> Unit,
    rendererContent: @Composable BoxScope.(Call) -> Unit,
    overlayContent: @Composable BoxScope.(Call) -> Unit,
) {
    val backstage by call.state.backstage.collectAsStateWithLifecycle()

    if (backstage) {
        backstageContent.invoke(this, call)
    } else {
        rendererContent.invoke(this, call)

        overlayContent.invoke(this, call)
    }
}

@Composable
private fun rememberAudioToggleState(call: Call): Pair<Boolean, (Boolean) -> Unit> {
    var isAudioEnabled by rememberSaveable { mutableStateOf(true) }

    val onAudioToggle: (Boolean) -> Unit = remember(call) {
        {
                enabled ->
            call.setIncomingAudioEnabled(enabled)
            isAudioEnabled = enabled
        }
    }

    return isAudioEnabled to onAudioToggle
}

@Composable
private fun wrapRendererContent(
    call: Call,
    enablePausing: Boolean,
    onPausedPlayer: ((isPaused: Boolean) -> Unit)? = {},
    videoRendererConfig: VideoRendererConfig,
    livestreamFlow: Flow<ParticipantState.Video?>,
    onAudioToggle: (Boolean) -> Unit,
    rendererContent: @Composable BoxScope.(Call) -> Unit,
): @Composable BoxScope.(Call) -> Unit {
    return if (rendererContent === defaultRenderer) {
        {
            LivestreamRenderer(
                call = call,
                enablePausing = enablePausing,
                onPausedPlayer = onPausedPlayer,
                configuration = videoRendererConfig,
                livestreamFlow = livestreamFlow,
                onAudioToggle = onAudioToggle,
            )
        }
    } else {
        rendererContent
    }
}

@Composable
private fun wrapOverlayContent(
    call: Call,
    isAudioEnabled: Boolean,
    onAudioToggle: (Boolean) -> Unit,
    overlayContent: @Composable BoxScope.(Call) -> Unit,
): @Composable BoxScope.(Call) -> Unit {
    return if (overlayContent === defaultLivestreamPlayerOverlay) {
        {
            LivestreamPlayerOverlay(
                call = call,
                isAudioEnabled = isAudioEnabled,
                onAudioToggle = onAudioToggle,
            )
        }
    } else {
        overlayContent
    }
}

private val defaultRenderer: @Composable BoxScope.(Call) -> Unit = { call ->
    LivestreamRenderer(
        call = call,
        enablePausing = true,
    )
}
private val defaultLivestreamPlayerOverlay: @Composable BoxScope.(Call) -> Unit = { call ->
    LivestreamPlayerOverlay(call = call)
}
