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

import io.getstream.android.core.api.authentication.StreamTokenProvider
import io.getstream.android.core.api.model.value.StreamToken
import io.getstream.android.core.api.model.value.StreamUserId
import io.getstream.android.video.api.generated.models.CreateGuestRequest
import io.getstream.android.video.api.generated.models.UserRequest
import io.getstream.android.video.internal.generated.apis.ProductvideoApi
import io.getstream.video.android.core.utils.toUser
import io.getstream.video.android.model.User
import io.getstream.video.android.model.UserType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Writable sink for the SDK's currently active [User]. Introduced here as a minimal seam so the
 * guest flow can adopt the server-issued identity (id, role, image, custom) returned by the
 * `createGuest` REST call. A follow-up PR connects this to the concrete SDK-wide user store.
 */
internal interface WritableUserRepository {
    /** Persists [user] as the SDK's active user. */
    fun setUser(user: User)
}

/**
 * [StreamTokenProvider] implementation for guest users.
 *
 * Mirrors the iOS SDK's guest flow (`StreamVideo.loadGuestUserInfo`): on invocation, calls the
 * coordinator's `POST /video/guest` endpoint via [ProductvideoApi], adopts the server-issued
 * user identity through [userRepository], publishes the JWT to the SDK's REST auth path via
 * [onTokenIssued], and returns the token wrapped in a [StreamToken] for core's WS auth path.
 *
 * The video SDK keeps two auth surfaces until HTTP is unified through core: the coordinator
 * WS (core's `StreamTokenManager`, fed by this provider's return value) and the legacy Retrofit
 * `CoordinatorAuthInterceptor` (fed by [onTokenIssued]). Both must observe the guest JWT —
 * iOS expresses the same invariant through its single `tokenSubject`.
 *
 * Token refresh matches iOS: an expired guest token is renewed by calling `createGuest` again
 * (`StreamTokenManager` re-invokes this provider). An unexpired token is reused so the guest
 * setup that runs at builder time and the later socket connect share one `createGuest` call.
 *
 * Concurrent [loadToken] callers share one in-flight `createGuest`. `StreamTokenManager` also
 * single-flights its own loads; this provider still coalesces because guest setup and REST
 * waits can call [loadToken] before the socket connects.
 */
internal class GuestStreamTokenProvider(
    private val api: ProductvideoApi,
    private val initialUser: User,
    private val userRepository: WritableUserRepository,
    private val onTokenIssued: (String) -> Unit,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : StreamTokenProvider {

    private companion object {
        @OptIn(ExperimentalEncodingApi::class)
        fun jwtExpiryMs(token: String): Long? {
            val payload = token.split('.').getOrNull(1) ?: return null
            val decoded = runCatching {
                Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)
                    .decode(payload)
                    .decodeToString()
            }.getOrNull() ?: return null
            val expSeconds = EXP_CLAIM.find(decoded)?.groupValues?.getOrNull(1)?.toLongOrNull()
            return expSeconds?.times(1_000L)
        }

        val EXP_CLAIM = Regex("\"exp\"\\s*:\\s*(\\d+)")
    }

    private val mutex = Mutex()
    private var inFlight: CompletableDeferred<StreamToken>? = null

    @Volatile
    private var cachedToken: StreamToken? = null

    override suspend fun loadToken(userId: StreamUserId): StreamToken {
        cachedUnexpiredToken()?.let { return it }

        val (deferred, owner) = mutex.withLock {
            cachedUnexpiredToken()?.let { return it }
            inFlight?.let { existing ->
                return@withLock existing to false
            }
            CompletableDeferred<StreamToken>().also { created ->
                inFlight = created
            } to true
        }

        if (!owner) {
            return deferred.await()
        }

        return try {
            val token = createGuestToken()
            deferred.complete(token)
            token
        } catch (cancelled: CancellationException) {
            deferred.completeExceptionally(cancelled)
            throw cancelled
        } catch (error: Throwable) {
            deferred.completeExceptionally(error)
            throw error
        } finally {
            mutex.withLock {
                if (inFlight === deferred) {
                    inFlight = null
                }
            }
        }
    }

    private suspend fun createGuestToken(): StreamToken {
        val response = api.createGuest(
            createGuestRequest = CreateGuestRequest(
                user = UserRequest(
                    id = initialUser.id,
                    image = initialUser.image,
                    name = initialUser.name,
                    custom = initialUser.custom,
                ),
            ),
        )
        // Adopt the server-issued user identity so downstream SDK components observe the
        // canonical id/role instead of the placeholder used at builder time (AND-1202).
        userRepository.setUser(adoptServerUser(response.user.toUser()))
        // Sync the JWT into the legacy REST auth path before core proceeds to WS auth.
        onTokenIssued(response.accessToken)
        val token = StreamToken.fromString(response.accessToken)
        mutex.withLock {
            cachedToken = token
        }
        return token
    }

    private fun cachedUnexpiredToken(): StreamToken? {
        val token = cachedToken ?: return null
        val expiresAtMs = jwtExpiryMs(token.rawValue) ?: return null
        return token.takeIf { expiresAtMs > clockMs() }
    }

    /**
     * Ports iOS's name-preservation quirk (`StreamVideo.loadGuestUserInfo`): the server decorates
     * guest display names (e.g. `guest-<id>-<name>`); when the decorated name's last `-` component
     * equals the locally supplied name, keep the local name.
     */
    private fun adoptServerUser(serverUser: User): User {
        val localName = initialUser.name
        val lastNameComponent = serverUser.name?.split("-")?.lastOrNull()
        val resolvedName = if (!localName.isNullOrBlank() && lastNameComponent == localName) {
            localName
        } else {
            serverUser.name
        }
        return serverUser.copy(type = UserType.Guest, name = resolvedName)
    }
}
