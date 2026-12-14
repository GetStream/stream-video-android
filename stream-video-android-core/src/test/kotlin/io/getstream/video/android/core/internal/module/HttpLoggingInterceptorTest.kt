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
import io.getstream.video.android.core.socket.common.token.TokenRepository
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.logging.HttpLoggingInterceptor
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
internal class HttpLoggingInterceptorTest(private val level: HttpLoggingInterceptor.Level) {

    @Test
    fun `on a request with a token, then log the headers without the token`() {
        val lines = mutableListOf<String>()
        // Same order as the coordinator and SFU clients: auth first, then logging.
        val client = OkHttpClient.Builder()
            .addInterceptor(CoordinatorAuthInterceptor("api-key", TokenRepository(TOKEN)))
            .addInterceptor(createHttpLoggingInterceptor(level) { lines += it })
            // Answers in place of the network, so the test makes no connection.
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{}".toResponseBody())
                    .build()
            }
            .build()
        val request = Request.Builder().url("https://video.stream-io-api.com/video/call").build()

        client.newCall(request).execute().close()

        val log = lines.joinToString("\n")
        assertThat(log).doesNotContain(TOKEN)
        assertThat(log).contains("Authorization: ██")
        assertThat(log).contains("stream-auth-type: jwt")
    }

    companion object {
        private const val TOKEN = "the-user-jwt"

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun data(): Collection<Array<Any>> = listOf(
            arrayOf(HttpLoggingInterceptor.Level.HEADERS),
            arrayOf(HttpLoggingInterceptor.Level.BODY),
        )
    }
}
