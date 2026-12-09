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

package io.getstream.video.android.core.screenshare

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import com.google.common.truth.Truth.assertThat
import io.getstream.video.android.core.DeviceStatus
import io.getstream.video.android.core.MediaManagerImpl
import io.getstream.video.android.core.ScreenShareManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScreenShareManagerTest {

    @Test
    fun `stopping during startCapture stops the capturer and a later share still publishes`() {
        val capturer = mockk<ScreenCapturerAndroid>(relaxed = true)
        val fixture = fixture(capturer)
        var captures = 0
        every { capturer.startCapture(any(), any(), any()) } answers {
            captures++
            if (captures == 1) fixture.manager.disable()
        }

        fixture.manager.enable(Intent())

        verify(exactly = 1) { capturer.stopCapture() }
        verify(exactly = 0) { fixture.track.setEnabled(true) }
        assertThat(fixture.status.value).isEqualTo(DeviceStatus.Disabled)

        fixture.manager.enable(Intent())

        assertThat(captures).isEqualTo(2)
        verify(exactly = 1) { fixture.track.setEnabled(true) }
        assertThat(fixture.status.value).isEqualTo(DeviceStatus.Enabled)
    }

    @Test
    fun `enabling while a share is running leaves the foreground service in place`() {
        val capturer = mockk<ScreenCapturerAndroid>(relaxed = true)
        val fixture = fixture(capturer)
        setField(fixture.manager, "isScreenSharing", true)
        fixture.status.value = DeviceStatus.Enabled

        fixture.manager.enable(Intent())

        verify(exactly = 0) { fixture.context.stopService(any()) }
        verify(exactly = 0) { fixture.context.bindService(any(), any(), any<Int>()) }
        assertThat(fixture.status.value).isEqualTo(DeviceStatus.Enabled)
        verify(exactly = 0) { capturer.startCapture(any(), any(), any()) }
    }

    private fun fixture(capturer: ScreenCapturerAndroid): Fixture {
        val context = mockk<Context>(relaxed = true)
        val mediaManager = mockk<MediaManagerImpl>(relaxed = true)
        val track = mockk<VideoTrack>(relaxed = true)
        val source = mockk<VideoSource>(relaxed = true)
        every { mediaManager.context } returns context
        every { mediaManager.scope } returns CoroutineScope(UnconfinedTestDispatcher())
        every { mediaManager.call.cid } returns "default:call"
        every { mediaManager.screenShareTrack } returns track
        every { mediaManager.screenShareVideoSource } returns source
        every { source.capturerObserver } returns mockk(relaxed = true)

        val service = Robolectric.buildService(StreamScreenShareService::class.java).create().get()
        service.onStartCommand(
            StreamScreenShareService.createIntent(service, "default:call"),
            0,
            1,
        )
        val binder = service.onBind(null) as StreamScreenShareService.LocalBinder
        every { context.bindService(any(), any(), any<Int>()) } answers {
            val connection = secondArg<ServiceConnection>()
            connection.onServiceConnected(ComponentName("app", "svc"), binder)
            true
        }

        val manager = ScreenShareManager(mediaManager, mockk(relaxed = true))
        setField(manager, "setupCompleted", true)
        setField(manager, "surfaceTextureHelper", mockk<SurfaceTextureHelper>(relaxed = true))
        manager.screenCapturerFactory = { _, _ -> capturer }
        val status = statusOf(manager)
        return Fixture(manager, context, track, status)
    }

    private fun statusOf(manager: ScreenShareManager): MutableStateFlow<DeviceStatus> {
        val field = ScreenShareManager::class.java.getDeclaredField("_status")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return field.get(manager) as MutableStateFlow<DeviceStatus>
    }

    private fun setField(target: Any, name: String, value: Any?) {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }

    private class Fixture(
        val manager: ScreenShareManager,
        val context: Context,
        val track: VideoTrack,
        val status: MutableStateFlow<DeviceStatus>,
    )
}
