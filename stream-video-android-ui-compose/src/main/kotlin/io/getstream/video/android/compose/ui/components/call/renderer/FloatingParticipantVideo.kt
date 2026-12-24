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

package io.getstream.video.android.compose.ui.components.call.renderer

import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Card
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.getstream.android.core.ui.design.StreamTokens
import io.getstream.video.android.compose.theme.LocalShadowColor
import io.getstream.video.android.compose.theme.ParticipantVideoParams
import io.getstream.video.android.compose.theme.VideoTheme
import io.getstream.video.android.compose.ui.components.avatar.LocalAvatarPreviewProvider
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.ParticipantState
import io.getstream.video.android.core.internal.InternalStreamVideoApi

/**
 * Represents a floating item used to feature a participant video, usually the local participant.
 * This component must be used inside [Box].
 *
 * @param modifier Modifier for styling.
 * @param call The call containing state.
 * @param participant The participant to render.
 * @param parentBounds Bounds of the parent, used to constrain the component to the parent bounds,
 * when dragging the floating UI around the screen.
 * @param alignment Determines where the floating participant video will be placed.
 * @param style Defined properties for styling a single video call track.
 * @param videoRenderer A single video renderer that renders the participant. Defaults to
 * [io.getstream.video.android.compose.theme.VideoComponentFactory.ParticipantVideo].
 */
@Composable
public fun BoxScope.FloatingParticipantVideo(
    modifier: Modifier = Modifier,
    call: Call,
    participant: ParticipantState,
    parentBounds: IntSize,
    alignment: Alignment = Alignment.TopEnd,
    style: VideoRendererStyle =
        RegularVideoRendererStyle(isShowingConnectionQualityIndicator = false),
    videoRenderer: @Composable (ParticipantState) -> Unit = {
        VideoTheme.componentFactory.ParticipantVideo(
            params = ParticipantVideoParams(
                call = call,
                participant = participant,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(StreamTokens.radius3xl)),
                style = style,
            ),
        )
    },
) {
    var videoSize by remember { mutableStateOf(IntSize(0, 0)) }
    var offsetX by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }
    val offset by animateOffsetAsState(targetValue = Offset(offsetX, offsetY), label = "offsets")
    val density = LocalDensity.current

    LaunchedEffect(parentBounds.width) {
        offsetX = 0f
        offsetY = 0f
    }

    val shape = RoundedCornerShape(StreamTokens.radius3xl)
    val paddingOffset = density.run { StreamTokens.spacingXs.toPx() }

    if (LocalInspectionMode.current) {
        Card(
            elevation = 0.dp,
            modifier = Modifier
                .then(modifier)
                .align(alignment)
                .padding(StreamTokens.spacingXs)
                .onGloballyPositioned { videoSize = it.size }
                .size(
                    height = StreamTokens.size208,
                    width = StreamTokens.size144,
                )
                .clip(shape)
                .floatingShadow(shape),
            shape = shape,
        ) {
            Image(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("local_video_renderer"),
                painter = painterResource(
                    id = LocalAvatarPreviewProvider.getLocalAvatarPreviewPlaceholder(),
                ),
                contentScale = ContentScale.Crop,
                contentDescription = null,
            )
        }
        return
    }

    Card(
        elevation = 0.dp,
        modifier = Modifier
            .align(alignment)
            .size(
                height = StreamTokens.size208,
                width = StreamTokens.size144,
            )
            .offset { IntOffset(offset.x.toInt(), offset.y.toInt()) }
            .pointerInput(parentBounds) {
                detectDragGestures { change, dragAmount ->
                    change.consume()

                    val newOffsetX = (offsetX + dragAmount.x)
                        .coerceAtLeast(
                            -calculateHorizontalOffsetBounds(
                                parentBounds = parentBounds,
                                paddingValues = PaddingValues(StreamTokens.spacingNone),
                                floatingVideoSize = videoSize,
                                density = density,
                                offset = paddingOffset * 2,
                            ),
                        )
                        .coerceAtMost(
                            0f,
                        )

                    val newOffsetY = (offsetY + dragAmount.y)
                        .coerceAtLeast(0f)
                        .coerceAtMost(
                            calculateVerticalOffsetBounds(
                                parentBounds = parentBounds,
                                paddingValues = PaddingValues(StreamTokens.spacingNone),
                                floatingVideoSize = videoSize,
                                density = density,
                                offset = paddingOffset * 2,
                            ),
                        )

                    offsetX = newOffsetX
                    offsetY = newOffsetY
                }
            }
            .then(modifier)
            .padding(StreamTokens.spacingXs)
            .onGloballyPositioned { videoSize = it.size }
            .floatingShadow(shape),
        shape = shape,
    ) {
        videoRenderer.invoke(participant)
    }
}

@Composable
private fun Modifier.floatingShadow(shape: Shape): Modifier = shadow(
    elevation = 8.dp,
    shape = shape,
    clip = false,
    ambientColor = LocalShadowColor.current,
    spotColor = LocalShadowColor.current,
)

private fun calculateHorizontalOffsetBounds(
    parentBounds: IntSize,
    paddingValues: PaddingValues,
    floatingVideoSize: IntSize,
    density: Density,
    offset: Float,
): Float {
    val rightPadding =
        density.run { paddingValues.calculateRightPadding(LayoutDirection.Ltr).toPx() }

    return parentBounds.width - rightPadding - floatingVideoSize.width - offset
}

private fun calculateVerticalOffsetBounds(
    parentBounds: IntSize,
    paddingValues: PaddingValues,
    floatingVideoSize: IntSize,
    density: Density,
    offset: Float,
): Float {
    val bottomPadding = density.run { paddingValues.calculateBottomPadding().toPx() }

    return parentBounds.height - bottomPadding - floatingVideoSize.height - offset
}

@Composable
@InternalStreamVideoApi
public fun BoxScope.DefaultFloatingParticipantVideo(
    call: Call,
    me: ParticipantState,
    callParticipants: List<ParticipantState>,
    parentSize: IntSize,
    style: VideoRendererStyle,
) {
    FloatingParticipantVideo(
        call = call,
        participant = if (LocalInspectionMode.current) {
            callParticipants.first()
        } else {
            me
        },
        style = style.copy(isShowingConnectionQualityIndicator = false),
        parentBounds = parentSize,
    )
}
