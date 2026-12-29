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

package io.getstream.video.android.core.socket.common

import com.google.common.truth.Truth.assertThat
import io.getstream.video.android.core.base.RecordingStreamLogger
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import okhttp3.WebSocket
import org.junit.After
import org.junit.Before
import org.junit.Test

internal class StreamWebSocketLogTest {

    private val logger = RecordingStreamLogger()

    @Before
    fun setUp() {
        logger.install()
    }

    @After
    fun tearDown() {
        logger.uninstall()
    }

    @Test
    fun `on sending a raw frame, then log its size instead of its contents`() {
        val webSocket = mockk<WebSocket> { every { send(any<String>()) } returns true }
        val streamWebSocket = StreamWebSocket<Any, GenericParser<Any>>(
            parser = mockk(),
            socketCreator = { webSocket },
        )
        val frame = """{"token":"the-user-jwt","user_details":{"id":"user-id"}}"""

        streamWebSocket.sendRaw(frame)

        verify { webSocket.send(frame) }
        val log = logger.lines.joinToString("\n")
        assertThat(log).doesNotContain("the-user-jwt")
        assertThat(log).contains("${frame.length} bytes")
    }
}
