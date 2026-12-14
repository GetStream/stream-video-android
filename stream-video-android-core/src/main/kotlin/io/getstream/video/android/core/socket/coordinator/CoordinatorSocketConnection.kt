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
import com.squareup.moshi.JsonAdapter
import io.getstream.android.video.generated.infrastructure.Serializer
import io.getstream.android.video.generated.models.ConnectUserDetailsRequest
import io.getstream.android.video.generated.models.ConnectedEvent
import io.getstream.android.video.generated.models.VideoEvent
import io.getstream.android.video.generated.models.WSAuthMessageRequest
import io.getstream.log.taggedLogger
import io.getstream.video.android.core.errors.DisconnectCause
import io.getstream.video.android.core.internal.network.NetworkStateProvider
import io.getstream.video.android.core.lifecycle.StreamLifecycleObserver
import io.getstream.video.android.core.socket.common.SocketActions
import io.getstream.video.android.core.socket.common.SocketFactory
import io.getstream.video.android.core.socket.common.SocketListener
import io.getstream.video.android.core.socket.common.StreamWebSocketEvent
import io.getstream.video.android.core.socket.common.VideoParser
import io.getstream.video.android.core.socket.common.parser2.MoshiVideoParser
import io.getstream.video.android.core.socket.common.scope.ClientScope
import io.getstream.video.android.core.socket.common.scope.UserScope
import io.getstream.video.android.core.socket.common.token.PersistingTokenProvider
import io.getstream.video.android.core.socket.common.token.TokenManagerImpl
import io.getstream.video.android.core.socket.common.token.TokenProvider
import io.getstream.video.android.core.socket.common.token.TokenRepository
import io.getstream.video.android.core.socket.coordinator.state.VideoSocketState
import io.getstream.video.android.core.user.StreamUserRepositoryImpl
import io.getstream.video.android.core.user.UserRepository
import io.getstream.video.android.core.utils.isWhitespaceOnly
import io.getstream.video.android.core.utils.mapState
import io.getstream.video.android.model.ApiKey
import io.getstream.video.android.model.User
import io.getstream.video.android.model.User.Companion.isAnonymous
import io.getstream.video.android.model.UserToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/**
 * PersistentSocket architecture
 *
 * - Health monitor that sends a ping every 30 seconds
 * - Automatically reconnects if it encounters a temp failure
 * - Raises the error if there is a permanent failure
 * - Flow to avoid concurrency related bugs
 * - Ability to wait till the socket is connected (important to prevent race conditions)
 *
 * This should be internal
 */
public open class CoordinatorSocketConnection internal constructor(
    private val apiKey: ApiKey,
    /** The URL to connect to */
    private val url: String,
    /** Single source of truth for the current user. The WS auth payload (built in
     *  [onCreated]) reads through this, so a guest user replaced mid-flight by
     *  `setupGuestUser` is reflected automatically without any local copy to keep
     *  in sync. */
    private val userRepository: UserRepository,
    /** The initial token. */
    @Deprecated(
        "token is not used",
        ReplaceWith("Use tokenManager or tokenRepository.getToken() instead"),
    )
    private val token: String,
    /** Inject your http client */
    private val httpClient: OkHttpClient,
    /** Inject your network state provider */
    private val networkStateProvider: NetworkStateProvider,
    /** Set the scope everything should run in */
    private val scope: CoroutineScope = UserScope(ClientScope()),
    /** Lifecycle */
    private val lifecycle: Lifecycle,
    /** Token provider */
    private val tokenProvider: TokenProvider,
    private val tokenRepository: TokenRepository,
) : SocketListener<VideoEvent, ConnectedEvent>(),
    SocketActions<VideoEvent, VideoEvent, StreamWebSocketEvent.Error, VideoSocketState, UserToken, User> {

    /**
     * Backwards-compatible constructor for callers that still pass a fixed [User].
     * Internally wraps [user] in a fresh repository — identity updates made elsewhere
     * (e.g. `setupGuestUser`) will NOT propagate to this socket. Prefer the
     * [UserRepository]-based primary constructor for that.
     */
    @Deprecated(
        message = "Pass a UserRepository so the WS auth payload picks up identity updates " +
            "(e.g. an adopted guest user).",
        level = DeprecationLevel.WARNING,
    )
    public constructor(
        apiKey: ApiKey,
        url: String,
        user: User,
        token: String,
        httpClient: OkHttpClient,
        networkStateProvider: NetworkStateProvider,
        scope: CoroutineScope = UserScope(ClientScope()),
        lifecycle: Lifecycle,
        tokenProvider: TokenProvider,
        tokenRepository: TokenRepository,
    ) : this(
        apiKey = apiKey,
        url = url,
        userRepository = StreamUserRepositoryImpl(user),
        token = token,
        httpClient = httpClient,
        networkStateProvider = networkStateProvider,
        scope = scope,
        lifecycle = lifecycle,
        tokenProvider = tokenProvider,
        tokenRepository = tokenRepository,
    )

    // Private state
    private val parser: VideoParser = MoshiVideoParser()
    private val tokenManager = TokenManagerImpl(tokenRepository)

    // Internal state
    private val logger by taggedLogger("Video:Socket")
    private val errors: MutableSharedFlow<StreamWebSocketEvent.Error> = MutableSharedFlow(
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
        replay = 1,
        extraBufferCapacity = 100,
    )
    private val events: MutableSharedFlow<VideoEvent> = MutableSharedFlow(
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
        replay = 1,
        extraBufferCapacity = 100,
    )
    private val connectionId: MutableStateFlow<String?> = MutableStateFlow(null)
    private val internalSocket = CoordinatorSocket(
        apiKey,
        url,
        tokenManager,
        SocketFactory(
            parser,
            httpClient,
        ),
        scope as? UserScope ?: UserScope(ClientScope(), Dispatchers.IO.limitedParallelism(1)),
        StreamLifecycleObserver(scope, lifecycle),
        networkStateProvider,
    ).also {
        it.addListener(this)
    }

    private val state: StateFlow<VideoSocketState> = internalSocket.state()

    // Init
    init {
        tokenManager.setTokenProvider(PersistingTokenProvider(tokenProvider, tokenRepository))
    }

    // Extension opportunity for subclasses
    override fun onCreated() {
        super.onCreated()
        logger.d { "[onCreated] Socket is created" }
        scope.launch {
            val currentUser = userRepository.user
            logger.d { "[onConnected] Video socket created, user: $currentUser" }
            if (tokenManager.getToken().isEmpty()) {
                logger.e { "[onConnected] Token is empty. Disconnecting." }
                disconnect()
            } else {
                val authRequest = WSAuthMessageRequest(
                    token = tokenManager.getToken().ifEmpty { tokenRepository.getToken() },
                    userDetails = ConnectUserDetailsRequest(
                        id = currentUser.id,
                        name = currentUser.name.takeUnless { it.isWhitespaceOnly() },
                        image = currentUser.image.takeUnless { it.isWhitespaceOnly() },
                        custom = currentUser.custom,
                    ),
                )

                val adapter: JsonAdapter<WSAuthMessageRequest> =
                    Serializer.moshi.adapter(WSAuthMessageRequest::class.java)
                val data = adapter.toJson(authRequest)
                // The auth request carries the user token, so log its size only.
                logger.d {
                    "[onConnected] Sending auth request for user: ${currentUser.id}, " +
                        "${data.encodeToByteArray().size} bytes"
                }
                sendData(data)
            }
        }
    }

    override fun onConnecting() {
        super.onConnecting()
        connectionId.value = null
        logger.d { "[onConnecting] Socket is connecting" }
    }

    override fun onConnected(event: ConnectedEvent) {
        super.onConnected(event)
        whenConnected {
            connectionId.value = it
        }
        logger.d { "[onConnected] Socket connected with event: $event" }
    }

    override fun onEvent(event: VideoEvent) {
        super.onEvent(event)
        logger.d { "[onEvent] Received event: $event" }
        val emit = events.tryEmit(event)
        if (!emit) {
            logger.e { "[onEvent] Failed to emit event: $event" }
        }
    }

    override fun onError(error: StreamWebSocketEvent.Error) {
        super.onError(error)
        logger.e { "[onError] Socket error: $error" }
        val emit = errors.tryEmit(error)
        if (!emit) {
            logger.e { "[onError] Failed to emit error: $error" }
        }
    }

    override fun onDisconnected(cause: DisconnectCause) {
        super.onDisconnected(cause)
        connectionId.value = null
        logger.d {
            "[onDisconnected] Socket disconnected. Cause: ${(cause as? DisconnectCause.Error)?.error}"
        }
    }

    // API
    override fun connectionId(): StateFlow<String?> = connectionId.mapState {
        it
    }
    override fun whenConnected(
        connectionTimeout: Long,
        connectionFailed: suspend (throwable: Throwable) -> Unit,
        connected: suspend (connectionId: String) -> Unit,
    ) {
        scope.launch {
            try {
                internalSocket.awaitConnection(connectionTimeout)
                internalSocket.connectionIdOrError().also {
                    connected(it)
                }
            } catch (e: Throwable) {
                connectionFailed(e)
            }
        }
    }
    override fun state(): StateFlow<VideoSocketState> = state

    override fun events(): Flow<VideoEvent> = events

    override fun errors(): Flow<StreamWebSocketEvent.Error> = errors

    override fun sendData(data: String) = internalSocket.senRawData(data)

    override suspend fun sendEvent(event: VideoEvent): Boolean = internalSocket.sendEvent(event)

    override suspend fun connect(connectData: User) {
        internalSocket.connectUser(connectData, connectData.isAnonymous())
    }

    override suspend fun reconnect(data: User, force: Boolean) {
        internalSocket.reconnectUser(data, data.isAnonymous(), force)
    }

    override suspend fun disconnect() = internalSocket.disconnect()

    override fun updateToken(token: UserToken) {
        tokenManager.updateToken(token)
    }
}
