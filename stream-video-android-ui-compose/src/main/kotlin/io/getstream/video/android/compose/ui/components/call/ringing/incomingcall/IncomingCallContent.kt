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

package io.getstream.video.android.compose.ui.components.call.ringing.incomingcall

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.getstream.android.core.ui.design.StreamTokens
import io.getstream.video.android.compose.theme.IncomingCallControlsContentParams
import io.getstream.video.android.compose.theme.IncomingCallDetailsContentParams
import io.getstream.video.android.compose.theme.IncomingCallHeaderContentParams
import io.getstream.video.android.compose.theme.VideoTheme
import io.getstream.video.android.compose.ui.components.background.CallBackground
import io.getstream.video.android.compose.ui.components.call.internal.NoOpBackPress
import io.getstream.video.android.compose.ui.components.call.internal.SystemBackHandler
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.MemberState
import io.getstream.video.android.core.call.state.CallAction
import io.getstream.video.android.model.User.Companion.isLocalUser

/**
 * Represents the Incoming Call state and UI, when the user receives a call from other people.
 *
 * @param call The call contains states and will be rendered with participants.
 * @param isVideoType Represent the call type is a video or an audio.
 * @param modifier Modifier for styling.
 * @param isShowingHeader Weather or not the app bar will be shown.
 * @param backgroundContent Content shown for the call background.
 * @param headerContent Content shown for the call header.
 * @param detailsContent Content shown for call details, such as call participant information.
 * @param controlsContent Content shown for controlling call, such as accepting a call or declining a call.
 * @param onBackPressed Handler for the system back press. When it is not passed, no back handler is
 * registered and the host handles back.
 * @param onCallAction Handler used when the user interacts with Call UI.
 */
@Composable
public fun IncomingCallContent(
    modifier: Modifier = Modifier,
    call: Call,
    isVideoType: Boolean = true,
    isShowingHeader: Boolean = true,
    backgroundContent: (@Composable BoxScope.() -> Unit)? = null,
    headerContent: (@Composable ColumnScope.() -> Unit)? = null,
    detailsContent: (
        @Composable ColumnScope.(
            participants: List<MemberState>,
            topPadding: Dp,
        ) -> Unit
    )? = null,
    controlsContent: (@Composable BoxScope.() -> Unit)? = null,
    onBackPressed: () -> Unit = NoOpBackPress,
    onCallAction: (CallAction) -> Unit = {},
) {
    val members: List<MemberState> by call.state.members.collectAsStateWithLifecycle()
    val remoteMembers = members.filterNot { it.user.isLocalUser() }

    val isMicrophoneEnabled by if (LocalInspectionMode.current) {
        remember { mutableStateOf(true) }
    } else {
        call.microphone.isEnabled.collectAsStateWithLifecycle()
    }
    val isCameraEnabled by if (LocalInspectionMode.current) {
        remember { mutableStateOf(true) }
    } else {
        call.camera.isEnabled.collectAsStateWithLifecycle()
    }

    IncomingCallContent(
        call = call,
        isVideoType = isVideoType,
        participants = remoteMembers,
        isMicrophoneEnabled = isMicrophoneEnabled,
        isCameraEnabled = isCameraEnabled,
        isShowingHeader = isShowingHeader,
        modifier = modifier,
        backgroundContent = backgroundContent,
        headerContent = headerContent,
        detailsContent = detailsContent,
        controlsContent = controlsContent,
        onBackPressed = onBackPressed,
        onCallAction = onCallAction,
    )
}

/**
 * Stateless variant of the Incoming call UI, which you can use to build your own custom logic that
 * powers the state and handlers.
 *
 * @param call The call contains states and will be rendered with participants.
 * @param isVideoType The type of call, Audio or Video.
 * @param participants List of call members.
 * @param isCameraEnabled Whether the video should be enabled when entering the call or not.
 * @param modifier Modifier for styling.
 * @param isShowingHeader If the app bar header is shown or not.
 * @param backgroundContent Content shown for the call background.
 * @param onBackPressed Handler for the system back press. When it is not passed, no back handler is
 * registered and the host handles back.
 * @param onCallAction Handler used when the user interacts with Call UI.
 */
@Composable
public fun IncomingCallContent(
    modifier: Modifier = Modifier,
    call: Call,
    isVideoType: Boolean = true,
    participants: List<MemberState>,
    isMicrophoneEnabled: Boolean? = null,
    isCameraEnabled: Boolean,
    isShowingHeader: Boolean = true,
    backgroundContent: (@Composable BoxScope.() -> Unit)? = null,
    headerContent: (@Composable ColumnScope.() -> Unit)? = null,
    detailsContent: (
        @Composable ColumnScope.(
            participants: List<MemberState>,
            topPadding: Dp,
        ) -> Unit
    )? = null,
    controlsContent: (@Composable BoxScope.() -> Unit)? = null,
    onBackPressed: () -> Unit = NoOpBackPress,
    onCallAction: (CallAction) -> Unit = {},
) {
    SystemBackHandler(onBackPressed)

    CallBackground(
        modifier = modifier,
        backgroundContent = backgroundContent,
    ) {
        Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
            if (isShowingHeader) {
                headerContent?.invoke(this) ?: with(VideoTheme.componentFactory) {
                    IncomingCallHeaderContent(
                        params = IncomingCallHeaderContentParams(call = call),
                    )
                }
            }

            val topPadding = if (participants.size == 1) {
                StreamTokens.spacingXl
            } else {
                StreamTokens.spacingMd
            }
            detailsContent?.invoke(this, participants, topPadding)
                ?: with(VideoTheme.componentFactory) {
                    IncomingCallDetailsContent(
                        params = IncomingCallDetailsContentParams(
                            participants = participants,
                            topPadding = topPadding,
                            isVideoType = isVideoType,
                        ),
                    )
                }
            Spacer(modifier = Modifier.height(StreamTokens.size80))
        }

        controlsContent?.invoke(this) ?: with(VideoTheme.componentFactory) {
            IncomingCallControlsContent(
                params = IncomingCallControlsContentParams(
                    isCameraEnabled = isCameraEnabled,
                    isMicrophoneEnabled = isMicrophoneEnabled,
                    isVideoCall = isVideoType,
                    onCallAction = onCallAction,
                ),
            )
        }
    }
}
