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

package io.getstream.video.android.core

import android.content.Context
import android.net.ConnectivityManager
import io.getstream.android.core.api.StreamClient
import io.getstream.android.core.api.authentication.StreamTokenProvider
import io.getstream.android.core.api.model.connection.StreamConnectionState
import io.getstream.android.core.api.model.value.StreamToken
import io.getstream.android.core.api.subscribe.StreamSubscription
import io.getstream.video.android.core.socket.coordinator.v2.AnonymousStreamTokenProvider
import io.getstream.video.android.core.socket.coordinator.v2.GuestStreamTokenProvider
import io.getstream.video.android.model.User
import io.getstream.video.android.model.UserType
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Dispatch-level tests for [StreamVideoBuilder] focused on the per-user-type token-provider
 * selection and the `localCoordinatorAddress` -> `ws://` plumbing.
 *
 * Uses the [StreamVideoBuilder.streamClientFactory] seam to stub the [StreamClient] factory so
 * the tests never call core's Android-service-dependent initialisation path.
 */
internal class StreamVideoBuilderDispatchTest {

    @After
    fun tearDown() {
        // Every successful build() ends in StreamVideo.install(client); without removal the
        // singleton retains the client (live scopes, OkHttp pools, notification manager) for
        // the executor's lifetime and the suite exhausts the CI heap. removeClient() also
        // cleans up the retained client.
        StreamVideo.removeClient()
        unmockkAll()
    }

    @Test
    fun `Anonymous path selects AnonymousStreamTokenProvider and does not throw`() {
        // iOS parity: anonymous users construct normally (REST-only); only explicit
        // connect attempts fail.
        val capturedProvider = captureFactoryArgsFor(
            user = User(id = "anon-1", type = UserType.Anonymous),
            token = "",
        )?.tokenProvider
        assertTrue(
            capturedProvider is AnonymousStreamTokenProvider,
            "Expected AnonymousStreamTokenProvider, got: ${capturedProvider?.javaClass}",
        )
    }

    @Test
    fun `Authenticated path uses the builder StreamTokenProvider`() {
        val provider = StreamTokenProvider { StreamToken.fromString("user-token") }
        val capturedProvider = captureFactoryArgsFor(
            user = User(id = "auth-1", type = UserType.Authenticated),
            token = "user-token",
            tokenProvider = provider,
        )?.tokenProvider
        assertSame(provider, capturedProvider)
    }

    @Test
    fun `Guest path selects GuestStreamTokenProvider`() {
        val capturedProvider = captureFactoryArgsFor(
            user = User(id = "guest-1", type = UserType.Guest),
            token = "",
        )?.tokenProvider
        assertTrue(
            capturedProvider is GuestStreamTokenProvider,
            "Expected GuestStreamTokenProvider, got: ${capturedProvider?.javaClass}",
        )
    }

    @Test
    fun `Guest path starts guest user setup so device registration can wait`() {
        val builder = builderFor(
            user = User(id = "guest-1", type = UserType.Guest),
            token = "",
        )
        builder.streamClientFactory = {
            mockk<StreamClient>(relaxed = true).also { streamClient ->
                every {
                    streamClient.subscribe(any())
                } returns Result.success(mockk<StreamSubscription>(relaxed = true))
                every { streamClient.connectionState } returns MutableStateFlow(StreamConnectionState.Idle)
            }
        }
        builder.build()

        val client = StreamVideo.instance() as StreamVideoClient
        assertTrue(
            client.guestUserJob != null,
            "guest builder must start guestUserJob so createDevice waits for the guest token",
        )
    }

    @Test
    fun `localCoordinatorAddress threads into resolvedWssUrl as ws`() {
        val user = User(id = "auth-1", type = UserType.Authenticated)
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns context
        every {
            context.getSystemService(Context.CONNECTIVITY_SERVICE)
        } returns mockk<ConnectivityManager>(relaxed = true)
        val builder = StreamVideoBuilder(
            context = context,
            apiKey = "apikey",
            user = user,
            token = "user-token",
            localCoordinatorAddress = "10.0.2.2:3030",
        )
        var capturedUrl: String? = null
        builder.streamClientFactory = { args ->
            capturedUrl = args.resolvedWssUrl
            mockk<StreamClient>(relaxed = true)
        }
        runCatching { builder.build() }
        assertEquals("ws://10.0.2.2:3030/video/connect", capturedUrl)
    }

    private fun builderFor(
        user: User,
        token: String = "token",
        tokenProvider: StreamTokenProvider? = null,
    ): StreamVideoBuilder {
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns context
        every {
            context.getSystemService(Context.CONNECTIVITY_SERVICE)
        } returns mockk<ConnectivityManager>(relaxed = true)
        return StreamVideoBuilder(
            context = context,
            apiKey = "apikey",
            user = user,
            token = token,
            tokenProvider = tokenProvider ?: StreamTokenProvider { StreamToken.fromString(token) },
        )
    }

    /**
     * Substitutes the `streamClientFactory` seam so the factory args can be observed without
     * invoking core's real factory.
     */
    private fun captureFactoryArgsFor(
        user: User,
        token: String,
        tokenProvider: StreamTokenProvider? = null,
    ): StreamClientFactoryArgs? {
        val builder = builderFor(user = user, token = token, tokenProvider = tokenProvider)
        var captured: StreamClientFactoryArgs? = null
        builder.streamClientFactory = { args ->
            captured = args
            mockk<StreamClient>(relaxed = true)
        }
        runCatching { builder.build() }
        return captured
    }
}
