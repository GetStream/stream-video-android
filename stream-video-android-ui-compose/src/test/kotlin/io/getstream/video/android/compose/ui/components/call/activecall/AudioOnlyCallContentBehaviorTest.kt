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

package io.getstream.video.android.compose.ui.components.call.activecall

import android.os.Looper
import android.view.ContextThemeWrapper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import com.google.common.truth.Truth.assertThat
import io.getstream.video.android.compose.permission.VideoPermissionsState
import io.getstream.video.android.compose.pip.findComponentActivity
import io.getstream.video.android.compose.ui.components.call.ringing.incomingcall.IncomingCallContent
import io.getstream.video.android.compose.ui.components.call.ringing.outgoingcall.OutgoingCallContent
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.ParticipantState
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
internal class AudioOnlyCallContentBehaviorTest {

    private val grantedPermissions = object : VideoPermissionsState {
        override val allPermissionsGranted: Boolean = true
        override val shouldShowRationale: Boolean = false
        override fun launchPermissionRequest() = Unit
    }

    @Test
    fun `AudioOnlyCallContent applies the caller modifier exactly once`() {
        var applied = 0
        val countingModifier = Modifier.composed {
            applied++
            Modifier
        }

        show {
            AudioOnlyCallContent(
                modifier = countingModifier,
                call = mockCall(),
                isMicrophoneEnabled = true,
                permissions = grantedPermissions,
                headerContent = {},
                detailsContent = { _, _ -> },
                controlsContent = {},
            )
        }

        assertThat(applied).isEqualTo(1)
    }

    @Test
    fun `AudioOnlyCallContent invokes an explicit onBackPressed on system back`() {
        var backPressed = 0

        val activity = show {
            AudioOnlyCallContent(
                call = mockCall(),
                isMicrophoneEnabled = true,
                permissions = grantedPermissions,
                headerContent = {},
                detailsContent = { _, _ -> },
                controlsContent = {},
                onBackPressed = { backPressed++ },
            )
        }
        activity.onBackPressedDispatcher.onBackPressed()

        assertThat(backPressed).isEqualTo(1)
    }

    @Test
    fun `AudioOnlyCallContent leaves system back alone when onBackPressed is omitted`() {
        val activity = show {
            AudioOnlyCallContent(
                call = mockCall(),
                isMicrophoneEnabled = true,
                permissions = grantedPermissions,
                headerContent = {},
                detailsContent = { _, _ -> },
                controlsContent = {},
            )
        }

        assertThat(activity.onBackPressedDispatcher.hasEnabledCallbacks()).isFalse()
    }

    @Test
    fun `IncomingCallContent only intercepts back when onBackPressed is provided`() {
        var backPressed = 0
        val explicit = show {
            IncomingCall(onBackPressed = { backPressed++ })
        }
        explicit.onBackPressedDispatcher.onBackPressed()
        val omitted = show { IncomingCall() }

        assertThat(backPressed).isEqualTo(1)
        assertThat(omitted.onBackPressedDispatcher.hasEnabledCallbacks()).isFalse()
    }

    @Test
    fun `OutgoingCallContent only intercepts back when onBackPressed is provided`() {
        var backPressed = 0
        val explicit = show {
            OutgoingCall(onBackPressed = { backPressed++ })
        }
        explicit.onBackPressedDispatcher.onBackPressed()
        val omitted = show { OutgoingCall() }

        assertThat(backPressed).isEqualTo(1)
        assertThat(omitted.onBackPressedDispatcher.hasEnabledCallbacks()).isFalse()
    }

    @Test
    fun `findComponentActivity unwraps context wrappers`() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()

        assertThat(
            ContextThemeWrapper(activity, 0).findComponentActivity(),
        ).isSameInstanceAs(activity)
        assertThat(RuntimeEnvironment.getApplication().findComponentActivity()).isNull()
    }

    @Composable
    private fun IncomingCall(onBackPressed: (() -> Unit)? = null) {
        val call = mockCall()
        if (onBackPressed != null) {
            IncomingCallContent(
                call = call,
                participants = emptyList(),
                isCameraEnabled = false,
                headerContent = {},
                detailsContent = { _, _ -> },
                controlsContent = {},
                onBackPressed = onBackPressed,
            )
        } else {
            IncomingCallContent(
                call = call,
                participants = emptyList(),
                isCameraEnabled = false,
                headerContent = {},
                detailsContent = { _, _ -> },
                controlsContent = {},
            )
        }
    }

    @Composable
    private fun OutgoingCall(onBackPressed: (() -> Unit)? = null) {
        val call = mockCall()
        if (onBackPressed != null) {
            OutgoingCallContent(
                call = call,
                participants = emptyList(),
                headerContent = {},
                detailsContent = { _, _ -> },
                controlsContent = {},
                onBackPressed = onBackPressed,
            )
        } else {
            OutgoingCallContent(
                call = call,
                participants = emptyList(),
                headerContent = {},
                detailsContent = { _, _ -> },
                controlsContent = {},
            )
        }
    }

    private fun mockCall(): Call {
        val call = mockk<Call>(relaxed = true)
        every { call.state.remoteParticipants } returns MutableStateFlow(emptyList<ParticipantState>())
        every { call.state.duration } returns MutableStateFlow(null)
        return call
    }

    private fun show(content: @Composable () -> Unit): ComponentActivity {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent(content = content)
        shadowOf(Looper.getMainLooper()).idle()
        return activity
    }
}
