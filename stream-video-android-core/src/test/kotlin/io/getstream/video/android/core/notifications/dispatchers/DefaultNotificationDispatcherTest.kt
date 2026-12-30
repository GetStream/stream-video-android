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

package io.getstream.video.android.core.notifications.dispatchers

import android.app.Notification
import androidx.core.app.NotificationManagerCompat
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.model.StreamCallId
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DefaultNotificationDispatcherTest {

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `notify posts notification without creating a call when not cached`() {
        val notificationManager = mockk<NotificationManagerCompat>(relaxed = true)
        val streamVideo = mockk<StreamVideo>(relaxed = true)
        val callId = StreamCallId(type = "default", id = "missed-call")
        val notification = Notification()
        mockkObject(StreamVideo.Companion)
        every { StreamVideo.instanceOrNull() } returns streamVideo
        every { streamVideo.findCall(callId.type, callId.id) } returns null

        DefaultNotificationDispatcher(notificationManager).notify(callId, 42, notification)

        verify(exactly = 1) { streamVideo.findCall(callId.type, callId.id) }
        verify(exactly = 0) { streamVideo.call(any(), any()) }
        verify(exactly = 1) { notificationManager.notify(42, notification) }
    }

    @Test
    fun `notify updates notification state on a cached call`() {
        val notificationManager = mockk<NotificationManagerCompat>(relaxed = true)
        val callState = mockk<CallState>(relaxed = true)
        val call = mockk<Call>(relaxed = true) {
            every { state } returns callState
        }
        val streamVideo = mockk<StreamVideo>(relaxed = true)
        val callId = StreamCallId(type = "default", id = "active-call")
        val notification = Notification()
        mockkObject(StreamVideo.Companion)
        every { StreamVideo.instanceOrNull() } returns streamVideo
        every { streamVideo.findCall(callId.type, callId.id) } returns call

        DefaultNotificationDispatcher(notificationManager).notify(callId, 42, notification)

        verify(exactly = 1) { callState.updateNotification(42, notification) }
        verify(exactly = 0) { streamVideo.call(any(), any()) }
        verify(exactly = 1) { notificationManager.notify(42, notification) }
    }
}
