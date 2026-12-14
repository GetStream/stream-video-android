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

package io.getstream.video.android.core.socket.coordinator

import androidx.lifecycle.Lifecycle
import com.google.common.truth.Truth.assertThat
import io.getstream.video.android.core.base.RecordingStreamLogger
import io.getstream.video.android.core.internal.network.NetworkStateProvider
import io.getstream.video.android.core.socket.common.scope.ClientScope
import io.getstream.video.android.core.socket.common.scope.UserScope
import io.getstream.video.android.core.socket.common.token.TokenProvider
import io.getstream.video.android.core.socket.common.token.TokenRepository
import io.getstream.video.android.core.user.StreamUserRepositoryImpl
import io.getstream.video.android.model.User
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import org.junit.Test

internal class CoordinatorSocketConnectionLogTest {

    private val logger = RecordingStreamLogger()
    private val clientScope = ClientScope()

    @Before
    fun setUp() {
        logger.install()
    }

    @After
    fun tearDown() {
        clientScope.cancel()
        logger.uninstall()
    }

    @Test
    fun `on sending the auth request, then log it without the user token`() {
        val connection = CoordinatorSocketConnection(
            apiKey = "api-key",
            url = "wss://video.stream-io-api.com/video/connect",
            userRepository = StreamUserRepositoryImpl(User(id = "user-id")),
            token = TOKEN,
            httpClient = OkHttpClient(),
            networkStateProvider = mockk<NetworkStateProvider>(relaxed = true),
            // Runs the launched send in place, so the test needs no dispatcher control.
            scope = UserScope(clientScope, Dispatchers.Unconfined),
            lifecycle = mockk<Lifecycle>(relaxed = true),
            tokenProvider = mockk<TokenProvider>(relaxed = true),
            tokenRepository = TokenRepository(TOKEN),
        )

        connection.onCreated()

        assertThat(logger.lines.filter { "auth request" in it }).isNotEmpty()
        assertThat(logger.lines.joinToString("\n")).doesNotContain(TOKEN)
    }

    private companion object {
        const val TOKEN = "the-user-jwt"
    }
}
