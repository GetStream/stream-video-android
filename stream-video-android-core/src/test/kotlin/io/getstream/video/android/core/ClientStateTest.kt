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

import io.getstream.android.core.api.model.connection.StreamConnectedUser
import io.getstream.android.core.api.model.connection.StreamConnectionState
import io.getstream.video.android.core.notifications.internal.service.CallServiceConfig
import io.getstream.video.android.core.notifications.internal.service.CallServiceConfigRegistry
import io.getstream.video.android.core.sounds.CallSoundAndVibrationPlayer
import io.getstream.video.android.model.User
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test
import java.util.Date
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * Direct unit test for [ClientState.handleStreamState] — core's [StreamConnectionState] is the
 * SDK's public connection state (same pattern as the Feeds SDK), so every reported state must be
 * published on [ClientState.connection] unchanged.
 *
 * The test constructs a bare [ClientState] against a mocked [StreamVideoClient] to avoid pulling
 * in the full client dependency graph.
 */
internal class ClientStateTest {

    @Test
    fun `initial connection state is Idle`() {
        val state = clientState()

        assertEquals(StreamConnectionState.Idle, state.connection.value)
    }

    @Test
    fun `handleStreamState publishes every reported state unchanged`() {
        val state = clientState()
        val reportedStates = listOf(
            StreamConnectionState.Idle,
            StreamConnectionState.Connecting.Opening("user-1"),
            StreamConnectionState.Connecting.Authenticating("user-1"),
            StreamConnectionState.Connected(connectedUserFixture(), "connection-id"),
            StreamConnectionState.Disconnected(cause = null),
            StreamConnectionState.Disconnected(cause = RuntimeException("boom")),
        )

        reportedStates.forEach { reported ->
            state.handleStreamState(reported)

            assertSame(reported, state.connection.value)
        }
    }

    @Test
    fun `removeActiveCall ignores a different instance with the same cid`() {
        val (state, _) = clientStateWithSoundPlayer()
        val staleCall = mockCall(type = "default", id = "same-id")
        val currentCall = mockCall(type = "default", id = "same-id")
        state.setActiveCall(currentCall)

        state.removeActiveCall(staleCall)

        assertSame(currentCall, state.activeCall.value)

        state.removeActiveCall(currentCall)

        assertNull(state.activeCall.value)
    }

    @Test
    fun `removeRingingCall ignores a different instance with the same cid`() {
        val (state, soundPlayer) = clientStateWithSoundPlayer()
        val staleCall = mockCall(type = "default", id = "same-id")
        val currentCall = mockCall(type = "default", id = "same-id")
        state.addRingingCall(currentCall, RingingState.Incoming())

        state.removeRingingCall(staleCall)

        assertSame(currentCall, state.ringingCall.value)
        verify(exactly = 0) { soundPlayer.stopCallSound() }

        state.removeRingingCall(currentCall)

        assertNull(state.ringingCall.value)
        verify(exactly = 1) { soundPlayer.stopCallSound() }
    }

    @Test
    fun `transitionToAcceptCall ignores a different instance with the same cid`() {
        val (state, soundPlayer) = clientStateWithSoundPlayer()
        val staleCall = mockCall(type = "default", id = "same-id")
        val currentCall = mockCall(type = "default", id = "same-id")
        state.addRingingCall(currentCall, RingingState.Incoming())

        state.transitionToAcceptCall(staleCall)

        assertSame(currentCall, state.ringingCall.value)
        verify(exactly = 0) { soundPlayer.stopCallSound() }

        state.transitionToAcceptCall(currentCall)

        assertNull(state.ringingCall.value)
        verify(exactly = 1) { soundPlayer.stopCallSound() }
    }

    private fun clientState(): ClientState = clientStateWithSoundPlayer().first

    private fun clientStateWithSoundPlayer(): Pair<ClientState, CallSoundAndVibrationPlayer> {
        val soundPlayer = mockk<CallSoundAndVibrationPlayer>(relaxed = true)
        val configRegistry = mockk<CallServiceConfigRegistry>(relaxed = true)
        every { configRegistry.get(any()) } returns CallServiceConfig(
            runCallServiceInForeground = false,
        )
        val streamVideo = mockk<StreamVideoClient>(relaxed = true)
        every { streamVideo.user } returns User(id = "user-1")
        every { streamVideo.callSoundAndVibrationPlayer } returns soundPlayer
        every { streamVideo.callServiceConfigRegistry } returns configRegistry
        return ClientState(streamVideo) to soundPlayer
    }

    private fun mockCall(type: String, id: String): Call {
        val callState = mockk<CallState>(relaxed = true) {
            every { ringingState } returns kotlinx.coroutines.flow.MutableStateFlow<RingingState>(
                RingingState.Idle,
            )
        }
        return mockk(relaxed = true) {
            every { this@mockk.type } returns type
            every { this@mockk.id } returns id
            every { this@mockk.cid } returns "$type:$id"
            every { this@mockk.state } returns callState
        }
    }

    private fun connectedUserFixture(): StreamConnectedUser = StreamConnectedUser(
        createdAt = Date(0),
        id = "user-1",
        language = "en",
        role = "user",
        updatedAt = Date(0),
        blockedUserIds = emptyList(),
        teams = emptyList(),
    )
}
