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

package io.getstream.video.android.compose.ui.components.call

import android.content.pm.PackageManager
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import com.google.common.truth.Truth.assertThat
import io.getstream.video.android.compose.permission.VideoPermissionsState
import io.getstream.video.android.compose.theme.ControlActionsParams
import io.getstream.video.android.compose.theme.IncomingCallContentParams
import io.getstream.video.android.compose.theme.OutgoingCallContentParams
import io.getstream.video.android.compose.theme.VideoComponentFactory
import io.getstream.video.android.compose.theme.VideoTheme
import io.getstream.video.android.compose.ui.components.audio.AudioRoomContent
import io.getstream.video.android.compose.ui.components.call.activecall.AudioOnlyCallContent
import io.getstream.video.android.compose.ui.components.call.activecall.CallContent
import io.getstream.video.android.compose.ui.components.call.internal.NoOpBackPress
import io.getstream.video.android.compose.ui.components.call.internal.PassiveBackPress
import io.getstream.video.android.compose.ui.components.call.ringing.RingingCallContent
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.CallLeaveReason
import io.getstream.video.android.core.MemberState
import io.getstream.video.android.core.ParticipantState
import io.getstream.video.android.core.RingingState
import io.getstream.video.android.core.call.state.CallAction
import io.getstream.video.android.core.call.state.FlipCamera
import io.getstream.video.android.core.call.state.LeaveCall
import io.getstream.video.android.core.pip.PictureInPictureConfiguration
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
internal class SystemBackBehaviorTest {

    private val permissions = object : VideoPermissionsState {
        override val allPermissionsGranted: Boolean = true
        override val shouldShowRationale: Boolean = false
        override fun launchPermissionRequest() = Unit
    }

    private val call = mockk<Call>(relaxed = true).also { call ->
        every { call.events } returns MutableSharedFlow()
        every { call.state.members } returns MutableStateFlow(emptyList<MemberState>())
        every { call.state.remoteParticipants } returns
            MutableStateFlow(emptyList<ParticipantState>())
        every { call.state.duration } returns MutableStateFlow(null)
        every { call.camera.isEnabled } returns MutableStateFlow(false)
        every { call.microphone.isEnabled } returns MutableStateFlow(false)
        every { call.state.screenSharingSession } returns MutableStateFlow(null)
    }

    private var backCount = 0
    private val onBack: () -> Unit = { backCount++ }

    @Test
    fun `CallContent leaves back to the host by default`() {
        assertThat(show { TestCallContent() }.interceptsBack()).isFalse()
    }

    @Test
    fun `CallContent invokes the passed back callback`() {
        assertBackIsHandled { TestCallContent(onBackPressed = onBack) }
    }

    @Test
    fun `CallContent enters picture in picture on back when it is enabled`() {
        val activity = show {
            TestCallContent(
                onBackPressed = onBack,
                pictureInPicture = PictureInPictureConfiguration(true),
            )
        }
        shadowOf(activity.packageManager)
            .setSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE, true)

        activity.onBackPressedDispatcher.onBackPressed()

        assertThat(activity.isInPictureInPictureMode).isTrue()
        assertThat(backCount).isEqualTo(0)
    }

    @Test
    fun `AudioRoomContent leaves back to the host by default`() {
        assertThat(show { TestAudioRoomContent() }.interceptsBack()).isFalse()
    }

    @Test
    fun `AudioRoomContent invokes the passed back callback`() {
        assertBackIsHandled { TestAudioRoomContent(onBackPressed = onBack) }
    }

    @Test
    fun `AudioOnlyCallContent handles back only when a callback is passed`() {
        assertThat(show { TestAudioOnlyCallContent() }.interceptsBack()).isFalse()
        assertBackIsHandled { TestAudioOnlyCallContent(onBackPressed = onBack) }
    }

    @Test
    fun `incoming screen handles back only when a callback is passed`() {
        ringing(RingingState.Incoming())
        assertThat(show { TestRingingCallContent() }.interceptsBack()).isFalse()
        assertBackIsHandled { TestRingingCallContent(onBackPressed = onBack) }
    }

    @Test
    fun `outgoing screen handles back only when a callback is passed`() {
        ringing(RingingState.Outgoing())
        assertThat(show { TestRingingCallContent() }.interceptsBack()).isFalse()
        assertBackIsHandled { TestRingingCallContent(onBackPressed = onBack) }
    }

    @Test
    fun `ringing params default to leaving back to the host`() {
        assertThat(IncomingCallContentParams(call).onBackPressed).isSameInstanceAs(NoOpBackPress)
        assertThat(OutgoingCallContentParams(call).onBackPressed).isSameInstanceAs(NoOpBackPress)
    }

    @Test
    fun `passive callback is not registered for back but can be invoked`() {
        ringing(RingingState.Incoming())
        val passive = PassiveBackPress(onBack)

        val activity = show { TestRingingCallContent(onBackPressed = passive) }

        assertThat(activity.interceptsBack()).isFalse()
        passive()
        assertThat(backCount).isEqualTo(1)
    }

    @Test
    fun `CallContent leaves the call once on LeaveCall by default`() {
        val onCallAction = captureOnCallAction { factory ->
            VideoTheme(componentFactory = factory) {
                CallContent(
                    call = call,
                    permissions = permissions,
                    appBarContent = {},
                    videoContent = {},
                    videoOverlayContent = {},
                    closedCaptionUi = {},
                )
            }
        }

        onCallAction(FlipCamera)
        verify(exactly = 1) { call.camera.flip() }
        verify(exactly = 0) { call.leave(any<CallLeaveReason>()) }

        onCallAction(LeaveCall)
        verify(exactly = 1) { call.leave(any<CallLeaveReason>()) }
    }

    @Test
    fun `CallContent does not leave the call when a custom handler is passed`() {
        val actions = mutableListOf<CallAction>()
        val onCallAction = captureOnCallAction { factory ->
            VideoTheme(componentFactory = factory) {
                CallContent(
                    call = call,
                    permissions = permissions,
                    onCallAction = { actions += it },
                    appBarContent = {},
                    videoContent = {},
                    videoOverlayContent = {},
                    closedCaptionUi = {},
                )
            }
        }

        onCallAction(LeaveCall)

        assertThat(actions).containsExactly(LeaveCall)
        verify(exactly = 0) { call.leave(any<CallLeaveReason>()) }
    }

    @Test
    fun `CallContent applies the caller modifier exactly once`() {
        var applied = 0
        show {
            TestCallContent(
                modifier = Modifier.composed {
                    applied++
                    Modifier
                },
            )
        }

        assertThat(applied).isEqualTo(1)
    }

    private fun captureOnCallAction(
        content: @Composable (VideoComponentFactory) -> Unit,
    ): (CallAction) -> Unit {
        var captured: ((CallAction) -> Unit)? = null
        val factory = object : VideoComponentFactory {
            @Composable
            override fun ControlActions(params: ControlActionsParams) {
                captured = params.onCallAction
            }
        }
        show { content(factory) }
        return checkNotNull(captured)
    }

    @Composable
    private fun TestCallContent(
        modifier: Modifier = Modifier,
        onBackPressed: () -> Unit = NoOpBackPress,
        pictureInPicture: PictureInPictureConfiguration? = null,
    ) {
        VideoTheme {
            if (pictureInPicture == null) {
                CallContent(
                    call = call,
                    modifier = modifier,
                    permissions = permissions,
                    onBackPressed = onBackPressed,
                    appBarContent = {},
                    videoContent = {},
                    videoOverlayContent = {},
                    controlsContent = {},
                    closedCaptionUi = {},
                )
            } else {
                CallContent(
                    call = call,
                    modifier = modifier,
                    permissions = permissions,
                    onBackPressed = onBackPressed,
                    appBarContent = {},
                    videoContent = {},
                    videoOverlayContent = {},
                    controlsContent = {},
                    pictureInPictureConfiguration = pictureInPicture,
                    pictureInPictureContent = {},
                    closedCaptionUi = {},
                )
            }
        }
    }

    @Composable
    private fun TestAudioRoomContent(onBackPressed: () -> Unit = NoOpBackPress) {
        VideoTheme {
            AudioRoomContent(
                call = call,
                permissions = permissions,
                onBackPressed = onBackPressed,
                appBarContent = {},
                audioContent = {},
                controlsContent = {},
            )
        }
    }

    @Composable
    private fun TestAudioOnlyCallContent(onBackPressed: () -> Unit = NoOpBackPress) {
        VideoTheme {
            AudioOnlyCallContent(
                call = call,
                isMicrophoneEnabled = false,
                permissions = permissions,
                headerContent = {},
                detailsContent = { _, _ -> },
                controlsContent = {},
                onBackPressed = onBackPressed,
            )
        }
    }

    @Composable
    private fun TestRingingCallContent(onBackPressed: () -> Unit = NoOpBackPress) {
        VideoTheme {
            RingingCallContent(
                call = call,
                headerContent = {},
                detailsContent = { _, _ -> },
                controlsContent = {},
                onBackPressed = onBackPressed,
                onAcceptedContent = {},
            )
        }
    }

    private fun ringing(state: RingingState) {
        every { call.state.ringingState } returns MutableStateFlow(state)
    }

    private fun assertBackIsHandled(content: @Composable () -> Unit) {
        backCount = 0
        val activity = show(content)
        activity.onBackPressedDispatcher.onBackPressed()
        assertThat(backCount).isEqualTo(1)
        assertThat(activity.isFinishing).isFalse()
    }

    private fun ComponentActivity.interceptsBack(): Boolean =
        onBackPressedDispatcher.hasEnabledCallbacks()

    private fun show(content: @Composable () -> Unit): ComponentActivity {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent(content = content)
        shadowOf(Looper.getMainLooper()).idle()
        return activity
    }
}
