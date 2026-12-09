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

import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.getstream.video.android.core.DEFAULT_CONNECTION_TIMEOUT_MS
import io.getstream.video.android.core.socket.common.token.TokenProvider
import io.getstream.video.android.core.socket.common.token.TokenRepository
import io.getstream.video.android.core.user.StreamUserRepositoryImpl
import io.getstream.video.android.model.User
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import io.getstream.video.android.core.tokenRepository as sharedTokenRepository

@RunWith(RobolectricTestRunner::class)
class CoordinatorConnectionModuleTimeoutTest {

    private val scope = CoroutineScope(SupervisorJob())

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `default connection timeout is 10 seconds`() {
        assertThat(DEFAULT_CONNECTION_TIMEOUT_MS).isEqualTo(10_000L)
    }

    @Test
    fun `default connection timeout bounds every coordinator request phase`() {
        val sharedToken = sharedTokenRepository.getToken()
        val moduleTokenRepository = TokenRepository("token")
        val connection = module(DEFAULT_CONNECTION_TIMEOUT_MS, moduleTokenRepository)
        val http = connection.http

        assertThat(http.connectTimeoutMillis).isEqualTo(10_000)
        assertThat(http.readTimeoutMillis).isEqualTo(10_000)
        assertThat(http.writeTimeoutMillis).isEqualTo(10_000)
        assertThat(http.callTimeoutMillis).isEqualTo(10_000)
        // Building the module must not call StreamVideoBuilder.build(), which writes this
        // token into the process-wide repository and 401s later coordinator tests.
        assertThat(connection.tokenRepository).isSameInstanceAs(moduleTokenRepository)
        assertThat(connection.tokenRepository).isNotSameInstanceAs(sharedTokenRepository)
        assertThat(sharedTokenRepository.getToken()).isEqualTo(sharedToken)
    }

    private fun module(
        connectionTimeoutInMs: Long,
        moduleTokenRepository: TokenRepository = TokenRepository("token"),
    ) = CoordinatorConnectionModule(
        context = ApplicationProvider.getApplicationContext(),
        tokenProvider = mockk<TokenProvider>(relaxed = true),
        userRepository = StreamUserRepositoryImpl(User.anonymous()),
        tokenRepository = moduleTokenRepository,
        scope = scope,
        apiUrl = "https://video.stream-io-api.com",
        wssUrl = "wss://video.stream-io-api.com/video/connect",
        connectionTimeoutInMs = connectionTimeoutInMs,
        apiKey = "api-key",
        lifecycle = mockk<Lifecycle>(relaxed = true),
    )
}
