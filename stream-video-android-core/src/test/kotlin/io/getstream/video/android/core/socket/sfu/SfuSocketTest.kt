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
import io.getstream.result.Error
import io.getstream.result.Result
import io.getstream.video.android.core.analytics.call.observer.SfuAnalytics
import io.getstream.video.android.core.errors.VideoErrorCode
import io.getstream.video.android.core.events.JoinCallResponseEvent
import io.getstream.video.android.core.events.SfuDataRequest
import io.getstream.video.android.core.internal.network.NetworkStateProvider
import io.getstream.video.android.core.lifecycle.StreamLifecycleObserver
import io.getstream.video.android.core.socket.common.ConnectionConf
import io.getstream.video.android.core.socket.common.DISPOSE_SOCKET_REASON
import io.getstream.video.android.core.socket.common.DISPOSE_SOCKET_RECONNECT
import io.getstream.video.android.core.socket.common.SfuParser
import io.getstream.video.android.core.socket.common.SocketFactory
import io.getstream.video.android.core.socket.common.StreamWebSocketEvent
import io.getstream.video.android.core.socket.common.fromVideoErrorCode
import io.getstream.video.android.core.socket.common.scope.UserScope
import io.getstream.video.android.core.socket.common.scope.user.UserId
import io.getstream.video.android.core.socket.common.scope.user.UserIdentifier
import io.getstream.video.android.core.socket.common.token.TokenManager
import io.getstream.video.android.core.socket.sfu.state.SfuSocketState
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.junit.Test
import stream.video.sfu.event.JoinRequest
import stream.video.sfu.models.WebsocketReconnectStrategy
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class SfuSocketTest {

    private companion object {
        const val CONNECTED_PAYLOAD = "join_response"
        const val CLOSE_NORMAL = 1000
        const val CLOSE_GOING_AWAY = 1001
    }

    private class TestUserScope(
        delegate: CoroutineScope,
    ) : UserScope, CoroutineScope by delegate {
        override val userId: UserIdentifier = UserIdentifier()
        override fun cancelChildren(userId: UserId?) = Unit
        override fun plus(context: CoroutineContext): UserScope = this
    }

    private class FakeSfuParser(
        private val onDecode: (ByteArray) -> Result<StreamWebSocketEvent>,
    ) : SfuParser {
        override fun encode(event: SfuDataRequest): ByteString = ByteString.EMPTY
        override fun decodeOrError(raw: ByteArray): Result<StreamWebSocketEvent> = onDecode(raw)
    }

    private data class Fixture(
        val socket: SfuSocket,
        val webSocket: WebSocket,
        val listenerSlot: io.mockk.CapturingSlot<WebSocketListener>,
        val networkStateProvider: NetworkStateProvider,
    )

    private fun TestScope.createFixture(
        networkConnected: Boolean = true,
        parser: SfuParser = FakeSfuParser { raw ->
            val key = raw.decodeToString()
            when {
                key == CONNECTED_PAYLOAD -> Result.Success(
                    StreamWebSocketEvent.SfuMessage(mockk<JoinCallResponseEvent>(relaxed = true)),
                )

                key.startsWith("error:") -> {
                    val code = key.removePrefix("error:").toInt()
                    val videoCode = VideoErrorCode.entries.first { it.code == code }
                    Result.Success(
                        StreamWebSocketEvent.Error(
                            Error.NetworkError.fromVideoErrorCode(videoCode),
                        ),
                    )
                }

                else -> error("Unexpected payload in test: $key")
            }
        },
    ): Fixture {
        val listenerSlot = slot<WebSocketListener>()
        val mockWebSocket = mockk<WebSocket>(relaxed = true)
        val mockHttpClient = mockk<OkHttpClient>()
        every { mockHttpClient.newWebSocket(any(), capture(listenerSlot)) } returns mockWebSocket

        val tokenManager = mockk<TokenManager>(relaxed = true)
        every { tokenManager.getToken() } returns "sfu-token"

        val networkStateProvider = mockk<NetworkStateProvider>(relaxed = true)
        every { networkStateProvider.isConnected() } returns networkConnected

        val socket = SfuSocket(
            wssUrl = "wss://sfu.stream.test/ws",
            apiKey = "test-api-key",
            tokenManager = tokenManager,
            socketFactory = SocketFactory<SfuDataRequest, SfuParser, ConnectionConf.SfuConnectionConf>(
                parser = parser,
                httpClient = mockHttpClient,
            ),
            userScope = TestUserScope(backgroundScope),
            lifecycleObserver = mockk<StreamLifecycleObserver>(relaxed = true),
            networkStateProvider = networkStateProvider,
            sfuAnalytics = SfuAnalytics.getFakeSfuAnalytics(),
        )
        return Fixture(
            socket = socket,
            webSocket = mockWebSocket,
            listenerSlot = listenerSlot,
            networkStateProvider = networkStateProvider,
        )
    }

    private suspend fun TestScope.connectAndEstablish(fixture: Fixture) {
        fixture.socket.connect(JoinRequest())
        runCurrent()
        fixture.listenerSlot.captured.onOpen(fixture.webSocket, mockk<Response>(relaxed = true))
        runCurrent()
        fixture.listenerSlot.captured.onMessage(fixture.webSocket, CONNECTED_PAYLOAD.encodeUtf8())
        runCurrent()
        assertThat(fixture.socket.state().value).isInstanceOf(SfuSocketState.Connected::class.java)
    }

    @Test
    fun `unexpected server close transitions Connected socket to DisconnectedTemporarily with SOCKET_CLOSED`() =
        runTest {
            val fixture = createFixture()
            connectAndEstablish(fixture)

            fixture.listenerSlot.captured.onClosed(
                fixture.webSocket,
                CLOSE_GOING_AWAY,
                "Going Away",
            )
            runCurrent()

            val state = fixture.socket.state().value
            assertThat(state)
                .isInstanceOf(SfuSocketState.Disconnected.DisconnectedTemporarily::class.java)
            val temporary = state as SfuSocketState.Disconnected.DisconnectedTemporarily
            assertThat(temporary.error.serverErrorCode).isEqualTo(VideoErrorCode.SOCKET_CLOSED.code)
            assertThat(temporary.reconnectStrategy)
                .isEqualTo(WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_UNSPECIFIED)
        }

    @Test
    fun `unexpected server close during handshake transitions to DisconnectedTemporarily with SOCKET_CLOSED`() =
        runTest {
            val fixture = createFixture()
            fixture.socket.connect(JoinRequest())
            runCurrent()
            fixture.listenerSlot.captured.onOpen(fixture.webSocket, mockk<Response>(relaxed = true))
            runCurrent()
            assertThat(fixture.socket.state().value).isEqualTo(SfuSocketState.WebSocketConnected)

            fixture.listenerSlot.captured.onClosed(
                fixture.webSocket,
                CLOSE_GOING_AWAY,
                "Going Away",
            )
            runCurrent()

            val state = fixture.socket.state().value
            assertThat(state)
                .isInstanceOf(SfuSocketState.Disconnected.DisconnectedTemporarily::class.java)
            assertThat(
                (state as SfuSocketState.Disconnected.DisconnectedTemporarily).error.serverErrorCode,
            )
                .isEqualTo(VideoErrorCode.SOCKET_CLOSED.code)
        }

    @Test
    fun `client-initiated close code 1000 does not emit an error`() = runTest {
        val fixture = createFixture()
        connectAndEstablish(fixture)

        fixture.listenerSlot.captured.onClosed(
            fixture.webSocket,
            CLOSE_NORMAL,
            "Connection close by client",
        )
        runCurrent()

        assertThat(fixture.socket.state().value).isInstanceOf(SfuSocketState.Connected::class.java)
    }

    @Test
    fun `unrecoverable auth and validation errors still transition to DisconnectedPermanently`() =
        runTest {
            val unrecoverableCodes = listOf(
                VideoErrorCode.INVALID_TOKEN,
                VideoErrorCode.API_KEY_NOT_FOUND,
                VideoErrorCode.VALIDATION_ERROR,
                VideoErrorCode.UNDEFINED_TOKEN,
            )

            for (videoErrorCode in unrecoverableCodes) {
                val fixture = createFixture()
                connectAndEstablish(fixture)

                fixture.listenerSlot.captured.onMessage(
                    fixture.webSocket,
                    "error:${videoErrorCode.code}".encodeUtf8(),
                )
                runCurrent()

                val state = fixture.socket.state().value
                assertThat(state)
                    .isInstanceOf(SfuSocketState.Disconnected.DisconnectedPermanently::class.java)
                val permanent = state as SfuSocketState.Disconnected.DisconnectedPermanently
                assertThat(permanent.error.serverErrorCode).isEqualTo(videoErrorCode.code)
            }
        }

    @Test
    fun `onClosed with DISPOSE_SOCKET_RECONNECT after disconnect stays in DisconnectedByRequest`() =
        runTest {
            val fixture = createFixture()
            connectAndEstablish(fixture)

            fixture.socket.disconnect()
            runCurrent()
            assertThat(fixture.socket.state().value)
                .isEqualTo(SfuSocketState.Disconnected.DisconnectedByRequest)

            fixture.listenerSlot.captured.onClosed(
                fixture.webSocket,
                DISPOSE_SOCKET_RECONNECT,
                DISPOSE_SOCKET_REASON,
            )
            runCurrent()

            assertThat(fixture.socket.state().value)
                .isEqualTo(SfuSocketState.Disconnected.DisconnectedByRequest)
        }

    @Test
    fun `disconnect closes the websocket and stays disconnected by request`() = runTest {
        val fixture = createFixture()
        connectAndEstablish(fixture)

        fixture.socket.disconnect()
        runCurrent()

        io.mockk.verify { fixture.webSocket.close(DISPOSE_SOCKET_RECONNECT, any()) }
        assertThat(fixture.socket.state().value)
            .isEqualTo(SfuSocketState.Disconnected.DisconnectedByRequest)
    }

    @Test
    fun `unexpected close after disconnect stays in DisconnectedByRequest`() = runTest {
        val fixture = createFixture()
        connectAndEstablish(fixture)

        fixture.socket.disconnect()
        runCurrent()
        assertThat(fixture.socket.state().value)
            .isEqualTo(SfuSocketState.Disconnected.DisconnectedByRequest)

        fixture.listenerSlot.captured.onClosed(fixture.webSocket, CLOSE_GOING_AWAY, "Going Away")
        runCurrent()

        assertThat(fixture.socket.state().value)
            .isEqualTo(SfuSocketState.Disconnected.DisconnectedByRequest)
    }

    @Test
    fun `onClosed with DISPOSE_SOCKET_RECONNECT does not emit an error or drop Connected state`() =
        runTest {
            val fixture = createFixture()
            connectAndEstablish(fixture)

            fixture.listenerSlot.captured.onClosed(
                fixture.webSocket,
                DISPOSE_SOCKET_RECONNECT,
                DISPOSE_SOCKET_REASON,
            )
            runCurrent()

            assertThat(fixture.socket.state().value)
                .isInstanceOf(SfuSocketState.Connected::class.java)
        }
}
