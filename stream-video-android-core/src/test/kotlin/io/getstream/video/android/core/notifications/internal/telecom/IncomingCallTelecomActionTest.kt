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

package io.getstream.video.android.core.notifications.internal.telecom

import android.app.PendingIntent
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.CallLeaveReason
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.RingingState
import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.core.UserActionCause
import io.getstream.video.android.core.notifications.IncomingNotificationAction
import io.getstream.video.android.core.notifications.IncomingNotificationData
import io.getstream.video.android.model.StreamCallId
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test

class IncomingCallTelecomActionTest {

    private val callId = StreamCallId(type = "default", id = "call-123")

    @Test
    fun `onDisconnect does not create a call when the call is not cached`() {
        val streamVideo = mockk<StreamVideo>(relaxed = true)
        every { streamVideo.findCall(callId.type, callId.id) } returns null

        IncomingCallTelecomAction(streamVideo).onDisconnect(callId)

        verify(exactly = 1) { streamVideo.findCall(callId.type, callId.id) }
        verify(exactly = 0) { streamVideo.call(any(), any()) }
    }

    @Test
    fun `onAnswer does not create a call when the call is not cached`() {
        val streamVideo = mockk<StreamVideo>(relaxed = true)
        every { streamVideo.findCall(callId.type, callId.id) } returns null

        IncomingCallTelecomAction(streamVideo).onAnswer(callId)

        verify(exactly = 1) { streamVideo.findCall(callId.type, callId.id) }
        verify(exactly = 0) { streamVideo.call(any(), any()) }
    }

    @Test
    fun `onDisconnect leaves an active cached call without creating a new one`() {
        val callState = mockk<CallState>(relaxed = true) {
            every { ringingState } returns MutableStateFlow<RingingState>(RingingState.Active)
        }
        val call = mockk<Call>(relaxed = true) {
            every { state } returns callState
        }
        val streamVideo = mockk<StreamVideo>(relaxed = true)
        every { streamVideo.findCall(callId.type, callId.id) } returns call

        IncomingCallTelecomAction(streamVideo).onDisconnect(callId)

        verify(exactly = 1) {
            call.leave(CallLeaveReason.UserAction(UserActionCause.WEARABLE_CANCEL))
        }
        verify(exactly = 0) { streamVideo.call(any(), any()) }
    }

    @Test
    fun `onDisconnect sends reject pending intent for an incoming cached call without creating`() {
        val rejectIntent = mockk<PendingIntent>(relaxed = true)
        val callState = mockk<CallState>(relaxed = true) {
            every { ringingState } returns MutableStateFlow<RingingState>(RingingState.Incoming())
            every { incomingNotificationData } returns IncomingNotificationData(
                hashMapOf(IncomingNotificationAction.Reject to rejectIntent),
            )
        }
        val call = mockk<Call>(relaxed = true) {
            every { state } returns callState
        }
        val streamVideo = mockk<StreamVideo>(relaxed = true)
        every { streamVideo.findCall(callId.type, callId.id) } returns call

        IncomingCallTelecomAction(streamVideo).onDisconnect(callId)

        verify(exactly = 1) { rejectIntent.send() }
        verify(exactly = 0) { streamVideo.call(any(), any()) }
    }
}
