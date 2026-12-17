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

package io.getstream.video.android.core.internal.module

import com.google.common.truth.Truth.assertThat
import org.junit.Test

internal class RedactSecretsTest {

    @Test
    fun `on every credential field, then replace its value`() {
        val line = """{"token":"a","access_token":"b","stats_token":"c","voip_token":"d","password":"e"}"""

        assertThat(redactSecrets(line)).isEqualTo(
            """{"token":"██","access_token":"██","stats_token":"██","voip_token":"██","password":"██"}""",
        )
    }

    @Test
    fun `on spaces around the colon, then replace the value`() {
        assertThat(redactSecrets("""{"token" : "secret"}""")).isEqualTo("""{"token" : "██"}""")
    }

    @Test
    fun `on an escaped quote in the value, then replace the whole value`() {
        assertThat(redactSecrets("""{"password":"se\"cret","id":"x"}"""))
            .isEqualTo("""{"password":"██","id":"x"}""")
    }

    @Test
    fun `on fields that only resemble a credential, then keep them`() {
        val line = """{"tokens":"a","revoke_tokens_issued_before":"b","username":"c","id":"token"}"""

        assertThat(redactSecrets(line)).isEqualTo(line)
    }

    @Test
    fun `on a line that is not JSON, then keep it`() {
        val line = "--> GET https://video.stream-io-api.com/video/call?api_key=key"

        assertThat(redactSecrets(line)).isEqualTo(line)
    }
}
