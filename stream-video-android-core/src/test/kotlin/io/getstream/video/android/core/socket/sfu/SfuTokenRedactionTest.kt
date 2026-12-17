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

package io.getstream.video.android.core.socket.sfu

import com.google.common.truth.Truth.assertThat
import io.getstream.video.android.core.events.SfuDataRequest
import io.getstream.video.android.core.socket.common.ConnectionConf
import io.getstream.video.android.core.socket.sfu.state.SfuSocketState
import org.junit.Test
import stream.video.sfu.event.HealthCheckRequest
import stream.video.sfu.event.JoinRequest
import stream.video.sfu.event.SfuRequest

internal class SfuTokenRedactionTest {

    private val joinRequest = JoinRequest(token = TOKEN, session_id = "session-id")

    @Test
    fun `on a join request, then the redacted copy keeps every field but the token`() {
        val redacted = joinRequest.withRedactedToken()

        assertThat(redacted.toString()).doesNotContain(TOKEN)
        assertThat(redacted.toString()).contains("session_id=session-id")
        assertThat(redacted).isEqualTo(joinRequest.copy(token = REDACTED_TOKEN))
    }

    @Test
    fun `on a join request without a token, then the redacted copy is unchanged`() {
        val withoutToken = joinRequest.copy(token = "")

        assertThat(withoutToken.withRedactedToken()).isSameInstanceAs(withoutToken)
    }

    @Test
    fun `on a connection config, then its string form leaves out the token`() {
        val conf = ConnectionConf.SfuConnectionConf(
            endpoint = "wss://sfu.example.com/ws",
            apiKey = "api-key",
            joinRequest = joinRequest,
            token = TOKEN,
        )

        // Socket states carry the config and are logged on every transition.
        val logged = SfuSocketState.Connecting(conf).toString()

        assertThat(logged).doesNotContain(TOKEN)
        assertThat(logged).contains("session_id=session-id")
        assertThat(logged).contains("wss://sfu.example.com/ws")
    }

    @Test
    fun `on a join data request, then its string form leaves out the token`() {
        val request = SfuDataRequest(SfuRequest(join_request = joinRequest))

        assertThat(request.toString()).doesNotContain(TOKEN)
        assertThat(request.toString()).contains("session_id=session-id")
    }

    @Test
    fun `on another data request, then its string form is unchanged`() {
        val sfuRequest = SfuRequest(health_check_request = HealthCheckRequest())

        assertThat(SfuDataRequest(sfuRequest).toString())
            .isEqualTo("SfuDataRequest(sfuRequest=$sfuRequest)")
    }

    private companion object {
        const val TOKEN = "the-sfu-jwt"
    }
}
