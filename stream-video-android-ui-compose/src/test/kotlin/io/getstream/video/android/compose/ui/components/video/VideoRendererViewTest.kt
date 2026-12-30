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

package io.getstream.video.android.compose.ui.components.video

import android.os.Build
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.ParticipantState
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import stream.video.sfu.models.TrackType

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
internal class VideoRendererViewTest {

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `detach does not create a call when the call is no longer cached`() {
        val streamVideo = mockk<StreamVideo>(relaxed = true)
        val callId = StreamCallId(type = "default", id = "left-call")
        mockkObject(StreamVideo.Companion)
        every { StreamVideo.instanceOrNull() } returns streamVideo
        every { streamVideo.findCall(callId.type, callId.id) } returns null

        val view = createViewWithTrack(callId)
        view.invokeCleanTrack()

        verify(exactly = 1) { streamVideo.findCall(callId.type, callId.id) }
        verify(exactly = 0) { streamVideo.call(any(), any()) }
    }

    @Test
    fun `detach clears track visibility on a cached call without recreating it`() {
        val call = mockk<Call>(relaxed = true)
        val streamVideo = mockk<StreamVideo>(relaxed = true)
        val callId = StreamCallId(type = "default", id = "active-call")
        mockkObject(StreamVideo.Companion)
        every { StreamVideo.instanceOrNull() } returns streamVideo
        every { streamVideo.findCall(callId.type, callId.id) } returns call

        val view = createViewWithTrack(callId)
        view.invokeCleanTrack()

        verify(exactly = 1) {
            call.setVisibility("session-1", TrackType.TRACK_TYPE_VIDEO, false, any())
        }
        verify(exactly = 0) { streamVideo.call(any(), any()) }
    }

    private fun createViewWithTrack(callId: StreamCallId): VideoRendererView {
        val view = VideoRendererView(RuntimeEnvironment.getApplication())
        val media = ParticipantState.Video(
            sessionId = "session-1",
            track = null,
            enabled = true,
            paused = false,
        )
        VideoRendererView::class.java.getDeclaredField("cid").apply {
            isAccessible = true
            set(view, callId)
        }
        VideoRendererView::class.java.getDeclaredField("video").apply {
            isAccessible = true
            set(view, media)
        }
        return view
    }

    private fun VideoRendererView.invokeCleanTrack() {
        VideoRendererView::class.java.getDeclaredMethod("cleanTrack").apply {
            isAccessible = true
            invoke(this@invokeCleanTrack)
        }
    }
}
