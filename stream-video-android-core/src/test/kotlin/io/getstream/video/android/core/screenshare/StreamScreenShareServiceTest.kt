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

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StreamScreenShareServiceTest {

    @Test
    fun `null intent does not crash and does not enter the foreground`() {
        val service = newService()
        val binder = binderOf(service)
        var started: Boolean? = null
        binder.setForegroundListener { started = it }

        val result = service.onStartCommand(null, 0, 1)

        assertThat(result).isEqualTo(Service.START_NOT_STICKY)
        assertThat(started).isFalse()
        assertThat(shadowOf(service).lastForegroundNotification).isNull()
        assertThat(shadowOf(service).isStoppedBySelf).isTrue()
    }

    @Test
    fun `missing call id does not enter the foreground`() {
        val service = newService()
        var started: Boolean? = null
        binderOf(service).setForegroundListener { started = it }

        val result = service.onStartCommand(Intent(), 0, 1)

        assertThat(result).isEqualTo(Service.START_NOT_STICKY)
        assertThat(started).isFalse()
        assertThat(shadowOf(service).lastForegroundNotification).isNull()
    }

    @Test
    fun `capture readiness is reported only after the media projection foreground starts`() {
        val service = newService()
        val binder = binderOf(service)
        var started: Boolean? = null
        binder.setForegroundListener { started = it }
        assertThat(started).isNull()

        val result = service.onStartCommand(
            StreamScreenShareService.createIntent(service, "default:call"),
            0,
            1,
        )

        assertThat(result).isEqualTo(Service.START_NOT_STICKY)
        assertThat(started).isTrue()
        assertThat(shadowOf(service).lastForegroundNotificationId)
            .isEqualTo(StreamScreenShareService.NOTIFICATION_ID)
        assertThat(foregroundServiceType(service))
            .isEqualTo(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        assertThat(shadowOf(service).isStoppedBySelf).isFalse()
    }

    @Test
    fun `a listener attached after failure still observes the failure`() {
        val service = newService()
        service.onStartCommand(null, 0, 1)

        var started: Boolean? = null
        binderOf(service).setForegroundListener { started = it }

        assertThat(started).isFalse()
    }

    @Test
    fun `a valid start proceeds after a null intent`() {
        val service = newService()
        val binder = binderOf(service)
        service.onStartCommand(null, 0, 1)

        var started: Boolean? = null
        binder.setForegroundListener { started = it }
        assertThat(started).isFalse()

        val result = service.onStartCommand(
            StreamScreenShareService.createIntent(service, "default:call"),
            0,
            2,
        )

        assertThat(result).isEqualTo(Service.START_NOT_STICKY)
        assertThat(started).isTrue()
        assertThat(shadowOf(service).lastForegroundNotificationId)
            .isEqualTo(StreamScreenShareService.NOTIFICATION_ID)
        assertThat(foregroundServiceType(service))
            .isEqualTo(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }

    private fun newService(): StreamScreenShareService {
        return Robolectric.buildService(StreamScreenShareService::class.java).create().get()
    }

    private fun binderOf(service: StreamScreenShareService): StreamScreenShareService.LocalBinder {
        return service.onBind(null) as StreamScreenShareService.LocalBinder
    }

    private fun foregroundServiceType(service: StreamScreenShareService): Int {
        val method = ShadowService::class.java.getDeclaredMethod("getForegroundServiceType")
        method.isAccessible = true
        return method.invoke(shadowOf(service)) as Int
    }
}
