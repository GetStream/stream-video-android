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

package io.getstream.video.android.compose.lifecycle

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.CameraManager
import io.getstream.video.android.core.MicrophoneManager
import io.getstream.video.android.core.ScreenShareManager
import io.getstream.video.android.core.SpeakerManager
import io.getstream.video.android.core.pip.PictureInPictureConfiguration
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController

@RunWith(RobolectricTestRunner::class)
internal class MediaPiPLifecycleTest {

    private val cameraEnabled = MutableStateFlow(true)
    private val camera = mockk<CameraManager>(relaxed = true) {
        every { isEnabled } returns cameraEnabled
    }
    private val microphone = mockk<MicrophoneManager>(relaxed = true)
    private val speaker = mockk<SpeakerManager>(relaxed = true)
    private val screenShare = mockk<ScreenShareManager>(relaxed = true)
    private val call = mockk<Call>(relaxed = true).also { call ->
        every { call.camera } returns camera
        every { call.microphone } returns microphone
        every { call.speaker } returns speaker
        every { call.screenShare } returns screenShare
    }

    @Test
    fun `camera is paused in background and restored in foreground by default`() {
        val controller = show()

        controller.pause()
        verify(exactly = 1) { camera.pause(fromUser = false) }
        verify(exactly = 0) { camera.resume(any()) }

        controller.resume()
        verifyOrder {
            camera.pause(fromUser = false)
            camera.resume(fromUser = false)
        }
    }

    @Test
    fun `audio and screen sharing are not changed in background or foreground`() {
        show().pause().stop().start().resume()

        verify { microphone wasNot Called }
        verify { speaker wasNot Called }
        verify { screenShare wasNot Called }
    }

    @Test
    fun `camera turned off in background is not restored`() {
        val controller = show().pause()

        cameraEnabled.value = false
        controller.resume()

        verify(exactly = 0) { camera.resume(any()) }
    }

    @Test
    fun `camera keeps running when picture in picture is enabled`() {
        show(PictureInPictureConfiguration(true)).pause()

        verify(exactly = 0) { camera.pause(any()) }
    }

    private fun show(
        configuration: PictureInPictureConfiguration? = null,
    ): ActivityController<ComponentActivity> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            if (configuration == null) {
                MediaPiPLifecycle(call)
            } else {
                MediaPiPLifecycle(call, configuration)
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        return controller
    }
}
