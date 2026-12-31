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

package io.getstream.video.android.core.socket.coordinator.v2

import io.getstream.android.core.api.model.value.StreamUserId
import io.getstream.android.video.api.generated.models.CreateGuestRequest
import io.getstream.android.video.api.generated.models.CreateGuestResponse
import io.getstream.android.video.api.generated.models.UserResponse
import io.getstream.android.video.internal.generated.apis.ProductvideoApi
import io.getstream.video.android.model.User
import io.getstream.video.android.model.UserType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.assertEquals
import kotlin.time.Instant

internal class GuestStreamTokenProviderTest {

    @Test
    fun `loadToken calls createGuest once and adopts server-issued user`() = runTest {
        val api = mockk<ProductvideoApi>()
        val repo = mockk<WritableUserRepository>(relaxed = true)
        val initialUser = User(
            id = "guest-local",
            image = "https://example.com/avatar.png",
            name = "Guest Local",
            custom = mapOf("k" to "v"),
            type = UserType.Guest,
        )
        coEvery { api.createGuest(any()) } returns CreateGuestResponse(
            accessToken = "fake-jwt",
            duration = "10ms",
            user = serverIssuedUser(),
        )
        val subject = GuestStreamTokenProvider(api, initialUser, repo, onTokenIssued = {})

        val token = subject.loadToken(StreamUserId.fromString("guest-1"))

        coVerify(exactly = 1) { api.createGuest(any()) }
        assertEquals("fake-jwt", token.rawValue)
        verify(exactly = 1) {
            repo.setUser(
                match { user ->
                    user.id == "server-issued-id" && user.type == UserType.Guest
                },
            )
        }
    }

    @Test
    fun `loadToken publishes the issued token to onTokenIssued before returning`() = runTest {
        val api = mockk<ProductvideoApi>()
        val repo = mockk<WritableUserRepository>(relaxed = true)
        coEvery { api.createGuest(any()) } returns CreateGuestResponse(
            accessToken = "fake-jwt",
            duration = "10ms",
            user = serverIssuedUser(),
        )
        val issuedTokens = mutableListOf<String>()
        val subject = GuestStreamTokenProvider(
            api = api,
            initialUser = User(id = "guest-local", type = UserType.Guest),
            userRepository = repo,
            onTokenIssued = issuedTokens::add,
        )

        val token = subject.loadToken(StreamUserId.fromString("guest-1"))

        // Split-brain invariant: the REST auth path (legacy CoordinatorAuthInterceptor)
        // must observe the same JWT that core's StreamTokenManager receives.
        assertEquals(listOf("fake-jwt"), issuedTokens)
        assertEquals("fake-jwt", token.rawValue)
    }

    @Test
    fun `adopted user keeps local display name when server decorates it (iOS parity)`() = runTest {
        val api = mockk<ProductvideoApi>()
        val repo = mockk<WritableUserRepository>(relaxed = true)
        val initialUser = User(id = "guest-local", name = "Alex", type = UserType.Guest)
        coEvery { api.createGuest(any()) } returns CreateGuestResponse(
            accessToken = "fake-jwt",
            duration = "10ms",
            user = serverIssuedUser(name = "guest-abc123-Alex"),
        )
        val subject = GuestStreamTokenProvider(api, initialUser, repo, onTokenIssued = {})

        subject.loadToken(StreamUserId.fromString("guest-1"))

        verify(exactly = 1) { repo.setUser(match { it.name == "Alex" }) }
    }

    @Test
    fun `adopted user keeps server name when it does not derive from the local name`() = runTest {
        val api = mockk<ProductvideoApi>()
        val repo = mockk<WritableUserRepository>(relaxed = true)
        val initialUser = User(id = "guest-local", name = "Alex", type = UserType.Guest)
        coEvery { api.createGuest(any()) } returns CreateGuestResponse(
            accessToken = "fake-jwt",
            duration = "10ms",
            user = serverIssuedUser(name = "Server Chosen Name"),
        )
        val subject = GuestStreamTokenProvider(api, initialUser, repo, onTokenIssued = {})

        subject.loadToken(StreamUserId.fromString("guest-1"))

        verify(exactly = 1) { repo.setUser(match { it.name == "Server Chosen Name" }) }
    }

    @Test
    fun `UserRequest carries initial user fields`() = runTest {
        val api = mockk<ProductvideoApi>()
        val repo = mockk<WritableUserRepository>(relaxed = true)
        val initialUser = User(
            id = "guest-local",
            image = "https://example.com/pic.png",
            name = "Local Name",
            custom = mapOf("locale" to "en_US"),
            type = UserType.Guest,
        )
        val captured = slot<CreateGuestRequest>()
        coEvery { api.createGuest(capture(captured)) } returns CreateGuestResponse(
            accessToken = "fake-jwt",
            duration = "5ms",
            user = serverIssuedUser(),
        )
        val subject = GuestStreamTokenProvider(api, initialUser, repo, onTokenIssued = {})

        subject.loadToken(StreamUserId.fromString("guest-1"))

        assertEquals("guest-local", captured.captured.user.id)
        assertEquals("https://example.com/pic.png", captured.captured.user.image)
        assertEquals("Local Name", captured.captured.user.name)
        assertEquals("en_US", captured.captured.user.custom?.get("locale"))
    }

    @Test
    fun `loadToken reuses an unexpired guest token`() = runTest {
        val api = mockk<ProductvideoApi>()
        val repo = mockk<WritableUserRepository>(relaxed = true)
        val token = jwt(expEpochSeconds = 2_000_000_000)
        coEvery { api.createGuest(any()) } returns CreateGuestResponse(
            accessToken = token,
            duration = "10ms",
            user = serverIssuedUser(),
        )
        val subject = GuestStreamTokenProvider(
            api = api,
            initialUser = User(id = "guest-local", type = UserType.Guest),
            userRepository = repo,
            onTokenIssued = {},
            clockMs = { 1_700_000_000_000 },
        )

        val first = subject.loadToken(StreamUserId.fromString("guest-1"))
        val second = subject.loadToken(StreamUserId.fromString("guest-1"))

        assertEquals(token, first.rawValue)
        assertEquals(token, second.rawValue)
        coVerify(exactly = 1) { api.createGuest(any()) }
    }

    @Test
    fun `loadToken creates a new guest after the cached token expires`() = runTest {
        val api = mockk<ProductvideoApi>()
        val repo = mockk<WritableUserRepository>(relaxed = true)
        val expired = jwt(expEpochSeconds = 1_000)
        val renewed = jwt(expEpochSeconds = 2_000_000_000)
        coEvery { api.createGuest(any()) } returnsMany listOf(
            CreateGuestResponse(accessToken = expired, duration = "10ms", user = serverIssuedUser()),
            CreateGuestResponse(accessToken = renewed, duration = "10ms", user = serverIssuedUser()),
        )
        var nowMs = 0L
        val subject = GuestStreamTokenProvider(
            api = api,
            initialUser = User(id = "guest-local", type = UserType.Guest),
            userRepository = repo,
            onTokenIssued = {},
            clockMs = { nowMs },
        )

        assertEquals(expired, subject.loadToken(StreamUserId.fromString("guest-1")).rawValue)
        nowMs = 2_000_000L
        assertEquals(renewed, subject.loadToken(StreamUserId.fromString("guest-1")).rawValue)
        coVerify(exactly = 2) { api.createGuest(any()) }
    }

    @Test
    fun `concurrent loadToken calls share one createGuest`() = runTest {
        val api = mockk<ProductvideoApi>()
        val repo = mockk<WritableUserRepository>(relaxed = true)
        val gate = CompletableDeferred<CreateGuestResponse>()
        coEvery { api.createGuest(any()) } coAnswers { gate.await() }
        val subject = GuestStreamTokenProvider(
            api = api,
            initialUser = User(id = "guest-local", type = UserType.Guest),
            userRepository = repo,
            onTokenIssued = {},
        )

        val first = async { subject.loadToken(StreamUserId.fromString("guest-1")) }
        val second = async { subject.loadToken(StreamUserId.fromString("guest-1")) }
        runCurrent()
        coVerify(exactly = 1) { api.createGuest(any()) }

        gate.complete(
            CreateGuestResponse(
                accessToken = "fake-jwt",
                duration = "10ms",
                user = serverIssuedUser(),
            ),
        )
        assertEquals("fake-jwt", first.await().rawValue)
        assertEquals("fake-jwt", second.await().rawValue)
        coVerify(exactly = 1) { api.createGuest(any()) }
    }

    private fun serverIssuedUser(name: String? = null): UserResponse = UserResponse(
        createdAt = FIXED_TIME,
        id = "server-issued-id",
        language = "en",
        role = "user",
        updatedAt = FIXED_TIME,
        name = name,
    )

    @OptIn(ExperimentalEncodingApi::class)
    private fun jwt(expEpochSeconds: Long): String {
        val header = Base64.UrlSafe.encode("""{"alg":"none"}""".encodeToByteArray()).trimEnd('=')
        val payload = Base64.UrlSafe.encode(
            """{"exp":$expEpochSeconds}""".encodeToByteArray(),
        ).trimEnd('=')
        return "$header.$payload.sig"
    }

    private companion object {
        val FIXED_TIME: Instant =
            Instant.parse("2026-01-01T00:00:00Z")
    }
}
