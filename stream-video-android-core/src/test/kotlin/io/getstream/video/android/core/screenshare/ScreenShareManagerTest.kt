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
import android.media.AudioRecord
import android.os.IBinder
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
    fun `disabling after capture starts does not publish the share and a later share still publishes`() {
        val capturer = mockk<ScreenCapturerAndroid>(relaxed = true)
        val fixture = fixture(capturer)
        var projections = 0
        every { capturer.mediaProjection } answers {
            projections++
            if (projections == 1) fixture.manager.disable()
            null
        }

        fixture.manager.enable(Intent())

        verify(exactly = 1) { capturer.stopCapture() }
        verify(exactly = 0) { fixture.track.setEnabled(true) }
        assertThat(fixture.status.value).isEqualTo(DeviceStatus.Disabled)
        assertThat(field(fixture.manager, "isScreenSharing")).isEqualTo(false)

        fixture.manager.enable(Intent())

        assertThat(projections).isEqualTo(2)
        verify(exactly = 1) { fixture.track.setEnabled(true) }
        assertThat(fixture.status.value).isEqualTo(DeviceStatus.Enabled)
        assertThat(field(fixture.manager, "isScreenSharing")).isEqualTo(true)
    }

    @Test
    fun `disabling during publish does not leave the share enabled and a later share still publishes`() {
        val capturer = mockk<ScreenCapturerAndroid>(relaxed = true)
        val fixture = fixture(capturer)
        var publishes = 0
        every { fixture.track.setEnabled(true) } answers {
            publishes++
            if (publishes == 1) fixture.manager.disable()
            true
        }

        fixture.manager.enable(Intent())

        verify(atLeast = 1) { capturer.stopCapture() }
        assertThat(fixture.status.value).isEqualTo(DeviceStatus.Disabled)
        assertThat(field(fixture.manager, "isScreenSharing")).isEqualTo(false)

        fixture.manager.enable(Intent())

        assertThat(publishes).isEqualTo(2)
        assertThat(fixture.status.value).isEqualTo(DeviceStatus.Enabled)
        assertThat(field(fixture.manager, "isScreenSharing")).isEqualTo(true)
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

    @Test
    fun `a failed publish stops screen audio and a later share still publishes`() {
        val capturer = mockk<ScreenCapturerAndroid>(relaxed = true)
        val record = mockk<AudioRecord>(relaxed = true)
        val fixture = fixture(capturer)
        var publishes = 0
        every { fixture.track.setEnabled(true) } answers {
            publishes++
            if (publishes == 1) {
                // Recording is already running when publishing the track throws.
                setField(fixture.manager, "screenAudioRecord", record)
                throw IllegalStateException("publish failed")
            }
            true
        }

        fixture.manager.enable(Intent(), includeAudio = true)

        verify(exactly = 1) { record.stop() }
        verify(exactly = 1) { record.release() }
        assertThat(field(fixture.manager, "screenAudioRecord")).isNull()
        assertThat(fixture.status.value).isEqualTo(DeviceStatus.Disabled)

        fixture.manager.enable(Intent())

        assertThat(publishes).isEqualTo(2)
        assertThat(fixture.status.value).isEqualTo(DeviceStatus.Enabled)
        verify(exactly = 1) { record.stop() }
    }

    @Test
    fun `when bind reenters with another published connection the caller unbinds only itself`() {
        val capturer = mockk<ScreenCapturerAndroid>(relaxed = true)
        val fixture = fixture(capturer)
        val bound = mutableListOf<ServiceConnection>()
        val unbound = mutableListOf<ServiceConnection>()
        val newer = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) = Unit
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        every { fixture.context.unbindService(any()) } answers {
            unbound.add(firstArg<ServiceConnection>())
        }
        every { fixture.context.bindService(any(), any(), any<Int>()) } answers {
            val connection = secondArg<ServiceConnection>()
            bound += connection
            if (bound.size == 1) {
                // bindService reenters on this thread and another connection is already
                // published. Another thread cannot write these fields under the lock.
                setField(fixture.manager, "shareAttempt", 2)
                setField(fixture.manager, "boundShareAttempt", 2)
                setField(fixture.manager, "boundConnection", newer)
                setField(fixture.manager, "screenShareServiceBound", true)
                true
            } else {
                connection.onServiceConnected(ComponentName("app", "svc"), fixture.binder)
                true
            }
        }

        fixture.manager.enable(Intent())

        assertThat(unbound).containsExactly(bound[0])
        assertThat(unbound).doesNotContain(newer)
        verify(exactly = 0) { capturer.startCapture(any(), any(), any()) }

        fixture.manager.enable(Intent())

        verify(exactly = 1) { fixture.track.setEnabled(true) }
        assertThat(fixture.status.value).isEqualTo(DeviceStatus.Enabled)
        assertThat(unbound).doesNotContain(bound.last())
    }

    @Test
    fun `when bind reenters and starts another share the caller unbinds only itself`() {
        val capturer = mockk<ScreenCapturerAndroid>(relaxed = true)
        val fixture = fixture(capturer)
        val bound = mutableListOf<ServiceConnection>()
        val unbound = mutableListOf<ServiceConnection>()
        every { fixture.context.unbindService(any()) } answers {
            unbound.add(firstArg())
        }
        every { fixture.context.bindService(any(), any(), any<Int>()) } answers {
            val connection = secondArg<ServiceConnection>()
            bound += connection
            if (bound.size == 1) {
                // Same-thread reentry: enable() starts the next share before this bind returns.
                fixture.manager.enable(Intent())
                true
            } else {
                connection.onServiceConnected(ComponentName("app", "svc"), fixture.binder)
                true
            }
        }

        fixture.manager.enable(Intent())

        assertThat(bound).hasSize(2)
        assertThat(unbound).containsExactly(bound[0])
        assertThat(field(fixture.manager, "boundConnection")).isSameInstanceAs(bound[1])
        assertThat(field(fixture.manager, "screenShareServiceBound")).isEqualTo(true)
        verify(exactly = 1) { capturer.startCapture(any(), any(), any()) }
        assertThat(fixture.status.value).isEqualTo(DeviceStatus.Enabled)
    }

    @Test
    fun `when bind reenters and loses ownership the caller unbinds itself`() {
        val capturer = mockk<ScreenCapturerAndroid>(relaxed = true)
        val fixture = fixture(capturer)
        var binds = 0
        every { fixture.context.bindService(any(), any(), any<Int>()) } answers {
            binds++
            if (binds == 1) {
                // bindService reenters on this thread and ownership moves before a new
                // connection is published.
                setField(fixture.manager, "shareAttempt", 2)
                setField(fixture.manager, "boundShareAttempt", 2)
                true
            } else {
                secondArg<ServiceConnection>().onServiceConnected(
                    ComponentName("app", "svc"),
                    fixture.binder,
                )
                true
            }
        }

        fixture.manager.enable(Intent())

        verify(exactly = 1) { fixture.context.unbindService(any()) }
        verify(exactly = 0) { capturer.startCapture(any(), any(), any()) }

        fixture.manager.enable(Intent())

        verify(exactly = 1) { fixture.track.setEnabled(true) }
        assertThat(fixture.status.value).isEqualTo(DeviceStatus.Enabled)
    }

    @Test
    fun `a service disconnect leaves the binding registered for the next stop`() {
        val capturer = mockk<ScreenCapturerAndroid>(relaxed = true)
        val fixture = fixture(capturer)
        fixture.manager.enable(Intent())
        val connection = field(fixture.manager, "boundConnection") as ServiceConnection

        connection.onServiceDisconnected(ComponentName("app", "svc"))

        assertThat(field(fixture.manager, "screenShareServiceBound")).isEqualTo(true)
        fixture.manager.disable()
        verify(exactly = 1) { fixture.context.unbindService(connection) }
    }

    @Test
    fun `when bind reenters and disables the caller unbinds and a later share publishes`() {
        val capturer = mockk<ScreenCapturerAndroid>(relaxed = true)
        val fixture = fixture(capturer)
        var binds = 0
        every { fixture.context.bindService(any(), any(), any<Int>()) } answers {
            binds++
            if (binds == 1) {
                fixture.manager.disable()
                true
            } else {
                secondArg<ServiceConnection>().onServiceConnected(
                    ComponentName("app", "svc"),
                    fixture.binder,
                )
                true
            }
        }

        fixture.manager.enable(Intent())

        verify(exactly = 1) { fixture.context.unbindService(any()) }
        assertThat(fixture.status.value).isEqualTo(DeviceStatus.Disabled)
        verify(exactly = 0) { capturer.startCapture(any(), any(), any()) }

        fixture.manager.enable(Intent())

        verify(exactly = 1) { fixture.track.setEnabled(true) }
        assertThat(fixture.status.value).isEqualTo(DeviceStatus.Enabled)
    }

    @Test
    fun `calling cleanup twice only disposes surfaceTextureHelper and capturer once`() {
        val capturer = mockk<ScreenCapturerAndroid>(relaxed = true)
        val fixture = fixture(capturer)
        val helper = field(fixture.manager, "surfaceTextureHelper") as SurfaceTextureHelper

        fixture.manager.enable(Intent("test.PROJECTION"))
        assertThat(fixture.manager.hasSurfaceTextureHelper()).isTrue()

        fixture.manager.cleanup()
        assertThat(fixture.manager.hasSurfaceTextureHelper()).isFalse()

        fixture.manager.cleanup()

        verify(exactly = 1) { helper.dispose() }
        verify(exactly = 1) { capturer.dispose() }
    }

    @Test
    fun `cleanup marks surfaceTextureHelper disposed even if dispose throws`() {
        val capturer = mockk<ScreenCapturerAndroid>(relaxed = true)
        val fixture = fixture(capturer)
        val helper = field(fixture.manager, "surfaceTextureHelper") as SurfaceTextureHelper
        every { helper.dispose() } throws RuntimeException("egl error")

        fixture.manager.cleanup()
        fixture.manager.cleanup()

        assertThat(fixture.manager.hasSurfaceTextureHelper()).isFalse()
        verify(exactly = 1) { helper.dispose() }
    }

    @Test
    fun `enable after mediaManager is released does not start screen share or bind service`() {
        val capturer = mockk<ScreenCapturerAndroid>(relaxed = true)
        val fixture = fixture(capturer)
        val mediaManager = fixture.manager.mediaManager
        every { mediaManager.isReleased() } returns true

        fixture.manager.enable(Intent("test.PROJECTION"), includeAudio = true)

        assertThat(fixture.status.value).isNotEqualTo(DeviceStatus.Enabled)
        assertThat(fixture.manager.audioEnabled.value).isFalse()
        verify(exactly = 0) { capturer.startCapture(any(), any(), any()) }
        verify(exactly = 0) { fixture.context.bindService(any(), any(), any<Int>()) }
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

        val manager = ScreenShareManager(mediaManager, mockk(relaxed = true)) { _, _ -> capturer }
        setField(manager, "setupCompleted", true)
        setField(manager, "surfaceTextureHelper", mockk<SurfaceTextureHelper>(relaxed = true))
        val status = statusOf(manager)
        return Fixture(manager, context, track, status, binder)
    }

    private fun field(target: Any, name: String): Any? {
        val declared = target.javaClass.getDeclaredField(name)
        declared.isAccessible = true
        return declared.get(target)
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
        val binder: StreamScreenShareService.LocalBinder,
    )
}
