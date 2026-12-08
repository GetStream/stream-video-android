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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import io.getstream.video.android.compose.theme.VideoTheme
import io.getstream.video.android.compose.ui.components.video.config.VideoRendererConfig
import io.getstream.video.android.compose.ui.components.video.config.videoRenderConfig
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.ParticipantState
import io.getstream.video.android.core.model.VideoTrack
import io.getstream.webrtc.android.ui.VideoTextureViewRenderer
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
internal class VideoRendererFrameTimeoutTest {

    private companion object {
        const val SESSION_ID = "session-1"
        const val SPINNER = "video_renderer_fallback"
        const val NO_FRAME = "video_renderer_fallback_no_frame"
        const val AVATAR = "Stream_UserAvatar"
        const val CUSTOM = "custom_fallback"
        const val TIMEOUT_MS = 4_000L

        // Time advances in whole frames, so assertions around the deadline keep a margin.
        const val FRAME_MS = 16L
        const val MARGIN_MS = 200L
    }

    @get:Rule
    val composeRule = createComposeRule()

    private val participant: ParticipantState = mockk(relaxed = true) {
        every { sessionId } returns SESSION_ID
        every { userNameOrId } returns MutableStateFlow("Parent")
        every { image } returns MutableStateFlow("")
    }
    private val callState: CallState = mockk(relaxed = true) {
        every { participantVideoEnabledOverrides } returns MutableStateFlow(emptyMap())
        every { participants } returns MutableStateFlow(listOf(participant))
        every { me } returns MutableStateFlow(null)
    }
    private val frameCallbacks = mutableListOf<() -> Unit>()
    private val call: Call = mockk(relaxed = true) {
        every { state } returns callState
        every { initRenderer(any(), any(), any(), any(), any()) } answers {
            val renderer = firstArg<VideoTextureViewRenderer>()
            val onRendered = arg<(VideoTextureViewRenderer) -> Unit>(3)
            frameCallbacks += { onRendered(renderer) }
        }
    }

    private var video by mutableStateOf(videoMedia())
    private var config by mutableStateOf(videoRenderConfig())
    private val renderedCallbacks = mutableListOf<VideoTextureViewRenderer>()

    @Test
    fun `shows the loading indicator while waiting for the first frame`() {
        show()

        composeRule.advanceBy(TIMEOUT_MS - MARGIN_MS)

        composeRule.onNodeWithTag(SPINNER).assertIsDisplayed()
        composeRule.assertAbsent(NO_FRAME)
    }

    @Test
    fun `shows the participant avatar once the grace period passes without a frame`() {
        show()

        composeRule.advanceBy(TIMEOUT_MS + MARGIN_MS)

        composeRule.onNodeWithTag(NO_FRAME).assertIsDisplayed()
        composeRule.onNodeWithTag(AVATAR).assertIsDisplayed()
        composeRule.assertAbsent(SPINNER)
    }

    @Test
    fun `a frame before the grace period passes keeps the avatar away`() {
        show()
        composeRule.advanceBy(TIMEOUT_MS - MARGIN_MS)

        renderFrame()
        composeRule.advanceBy(TIMEOUT_MS * 2)

        composeRule.assertAbsent(NO_FRAME)
        composeRule.onNodeWithTag(SPINNER).assertIsDisplayed()
    }

    @Test
    fun `the avatar is hidden again when the first frame finally renders`() {
        show()
        composeRule.advanceBy(TIMEOUT_MS + MARGIN_MS)
        composeRule.onNodeWithTag(NO_FRAME).assertIsDisplayed()

        renderFrame()

        composeRule.assertAbsent(NO_FRAME)
    }

    @Test
    fun `the caller onRendered callback still fires`() {
        show()

        renderFrame()

        assertEquals(1, renderedCallbacks.size)
    }

    @Test
    fun `rebinding to a new track restarts the grace period and the loading indicator`() {
        show()
        composeRule.advanceBy(TIMEOUT_MS + MARGIN_MS)
        composeRule.onNodeWithTag(NO_FRAME).assertIsDisplayed()

        composeRule.runOnIdle { video = videoMedia(streamId = "stream-2") }
        composeRule.advanceBy(MARGIN_MS)
        composeRule.onNodeWithTag(SPINNER).assertIsDisplayed()
        composeRule.advanceBy(TIMEOUT_MS - 2 * MARGIN_MS)
        composeRule.assertAbsent(NO_FRAME)
        composeRule.advanceBy(2 * MARGIN_MS)

        composeRule.onNodeWithTag(NO_FRAME).assertIsDisplayed()
    }

    @Test
    fun `muting the track resets the avatar and stops the timer`() {
        show()
        composeRule.advanceBy(TIMEOUT_MS + MARGIN_MS)
        composeRule.onNodeWithTag(NO_FRAME).assertIsDisplayed()

        composeRule.runOnIdle { video = videoMedia(enabled = false) }
        composeRule.advanceBy(TIMEOUT_MS * 2)

        composeRule.onNodeWithTag(SPINNER).assertIsDisplayed()
        composeRule.assertAbsent(NO_FRAME)
    }

    @Test
    fun `a muted track never gets the avatar`() {
        video = videoMedia(enabled = false)
        show()

        composeRule.advanceBy(TIMEOUT_MS * 2)

        composeRule.onNodeWithTag(SPINNER).assertIsDisplayed()
        composeRule.assertAbsent(NO_FRAME)
    }

    @Test
    fun `a paused track never gets the avatar`() {
        video = videoMedia(paused = true)
        show()

        composeRule.advanceBy(TIMEOUT_MS * 2)

        composeRule.onNodeWithTag(SPINNER).assertIsDisplayed()
        composeRule.assertAbsent(NO_FRAME)
    }

    @Test
    fun `a track hidden by the incoming video override never gets the avatar`() {
        every { callState.participantVideoEnabledOverrides } returns
            MutableStateFlow(mapOf(SESSION_ID to false))
        show()

        composeRule.advanceBy(TIMEOUT_MS * 2)

        composeRule.onNodeWithTag(SPINNER).assertIsDisplayed()
        composeRule.assertAbsent(NO_FRAME)
    }

    @Test
    fun `the grace period is configurable`() {
        config = videoRenderConfig { firstFrameTimeoutMillis = 500 }
        show()

        composeRule.advanceBy(300)
        composeRule.assertAbsent(NO_FRAME)
        composeRule.advanceBy(400)

        composeRule.onNodeWithTag(NO_FRAME).assertIsDisplayed()
    }

    @Test
    fun `a non positive grace period keeps the loading indicator`() {
        config = videoRenderConfig { firstFrameTimeoutMillis = 0 }
        show()

        composeRule.advanceBy(TIMEOUT_MS * 10)

        composeRule.onNodeWithTag(SPINNER).assertIsDisplayed()
        composeRule.assertAbsent(NO_FRAME)
    }

    @Test
    fun `custom fallback content is rendered as is`() {
        config = videoRenderConfig {
            fallbackContent = { Box(Modifier.fillMaxSize().testTag(CUSTOM)) }
        }
        show()

        composeRule.advanceBy(TIMEOUT_MS * 2)

        composeRule.onNodeWithTag(CUSTOM).assertIsDisplayed()
        composeRule.assertAbsent(SPINNER)
        composeRule.assertAbsent(NO_FRAME)
    }

    @Test
    fun `the default configuration waits a few seconds`() {
        assertTrue(VideoRendererConfig().firstFrameTimeoutMillis in 3_000L..5_000L)
    }

    private fun show() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            VideoTheme {
                VideoRenderer(
                    modifier = Modifier.fillMaxSize(),
                    call = call,
                    video = video,
                    videoRendererConfig = config,
                    onRendered = { renderedCallbacks += it },
                )
            }
        }
    }

    private fun renderFrame() {
        composeRule.runOnIdle { frameCallbacks.last().invoke() }
        composeRule.advanceBy(MARGIN_MS)
    }

    private fun videoMedia(
        streamId: String = "stream-1",
        enabled: Boolean = true,
        paused: Boolean = false,
    ) = ParticipantState.Video(
        sessionId = SESSION_ID,
        track = VideoTrack(streamId, mockk(relaxed = true)),
        enabled = enabled,
        paused = paused,
    )

    private fun ComposeContentTestRule.advanceBy(millis: Long) {
        // Frame by frame, letting the main looper deliver state changes, so they recompose in order.
        waitForIdle()
        repeat(((millis + FRAME_MS - 1) / FRAME_MS).toInt()) {
            mainClock.advanceTimeByFrame()
            waitForIdle()
        }
    }

    private fun ComposeContentTestRule.assertAbsent(tag: String) {
        onNodeWithTag(tag).assertDoesNotExist()
    }
}
