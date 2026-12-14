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

package io.getstream.video.android.core.call.components

import com.google.common.truth.Truth.assertThat
import io.getstream.video.android.core.BackendCause
import io.getstream.video.android.core.CallLeaveReason
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.RealtimeConnection
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.internal.module.CoordinatorConnectionModule
import io.getstream.video.android.core.internal.network.NetworkStateProvider
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import stream.video.sfu.models.WebsocketReconnectStrategy

/**
 * Tests [CallConnectivityMonitor]: network subscription forwarding, and the actions it
 * drives directly on its sibling components — a fast/rejoin reconnect via [CallReconnector]
 * when connectivity returns, and a leave via [CallLifecycleManager] when the device stays
 * offline past the deadline.
 */
class CallConnectivityMonitorTest {

    private val testDispatcher = StandardTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    private lateinit var network: NetworkStateProvider
    private lateinit var clientImpl: StreamVideoClient
    private lateinit var state: CallState
    private lateinit var connectionFlow: MutableStateFlow<RealtimeConnection>
    private lateinit var reconnector: CallReconnector
    private lateinit var lifecycle: CallLifecycleManager

    @Before
    fun setup() {
        network = mockk(relaxed = true)
        clientImpl = mockk(relaxed = true)
        state = mockk(relaxed = true)
        reconnector = mockk(relaxed = true)
        lifecycle = mockk(relaxed = true)
        connectionFlow = MutableStateFlow(RealtimeConnection.Reconnecting)

        val coordinatorModule = mockk<CoordinatorConnectionModule>(relaxed = true)
        every { coordinatorModule.networkStateProvider } returns network
        every { clientImpl.coordinatorConnectionModule } returns coordinatorModule
        every { clientImpl.leaveAfterDisconnectSeconds } returns 1L
        every { network.isConnected() } returns true

        every { state.connection } returns connectionFlow
    }

    private fun monitor() = CallConnectivityMonitor(
        type = "default",
        id = "call-id",
        clientImpl = clientImpl,
        scope = testScope,
        state = state,
        reconnector = reconnector,
        lifecycle = lifecycle,
        reconnectDeadlineMillis = { 10_000 },
    )

    private fun listenerOf(monitor: CallConnectivityMonitor): NetworkStateProvider.NetworkStateListener {
        val field = CallConnectivityMonitor::class.java.getDeclaredField("listener")
        field.isAccessible = true
        return field.get(monitor) as NetworkStateProvider.NetworkStateListener
    }

    @Test
    fun `subscribe unsubscribe and isConnected forward to the network provider`() {
        val monitor = monitor()

        monitor.subscribe()
        monitor.unsubscribe()
        val connected = monitor.isConnected()

        verify { network.subscribe(any()) }
        verify { network.unsubscribe(any()) }
        assertThat(connected).isTrue()
    }

    @Test
    fun `first connection with no prior disconnect triggers a rejoin`() = runTest(
        testDispatcher,
    ) {
        val listener = listenerOf(monitor())

        listener.onConnected()
        advanceUntilIdle()

        coVerify {
            reconnector.reconnect(
                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN,
                any(),
            )
        }
    }

    @Test
    fun `reconnection soon after a disconnect triggers a fast reconnect`() = runTest(
        testDispatcher,
    ) {
        val listener = listenerOf(monitor())

        listener.onDisconnected()
        listener.onConnected()
        advanceUntilIdle()

        coVerify {
            reconnector.reconnect(
                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
                any(),
            )
        }
    }

    @Test
    fun `staying offline past the timeout leaves the call`() = runTest(testDispatcher) {
        val listener = listenerOf(monitor())

        listener.onDisconnected()
        advanceTimeBy(2_000)
        advanceUntilIdle()

        verify { lifecycle.leave(any<CallLeaveReason>()) }
    }

    @Test
    fun `reconnecting before the timeout does not leave the call`() = runTest(testDispatcher) {
        val listener = listenerOf(monitor())

        listener.onDisconnected()
        connectionFlow.value = RealtimeConnection.Connected
        advanceTimeBy(2_000)
        advanceUntilIdle()

        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
    }

    @Test
    fun `repeated disconnects then reconnect while still reconnecting never leaves`() = runTest(
        testDispatcher,
    ) {
        val listener = listenerOf(monitor())

        // Disconnect at t=0 (deadline t=1000ms), then again at t=500ms (deadline t=1500ms).
        listener.onDisconnected()
        advanceTimeBy(500)
        listener.onDisconnected()
        advanceTimeBy(250)

        // Network returns at t=750ms while call state is still Reconnecting.
        listener.onConnected()
        advanceTimeBy(2_000)
        advanceUntilIdle()

        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
        coVerify(exactly = 1) {
            reconnector.reconnect(
                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
                any(),
            )
        }
    }

    @Test
    fun `repeated disconnects without reconnect leave once at the second deadline`() = runTest(
        testDispatcher,
    ) {
        val listener = listenerOf(monitor())

        // Disconnect at t=0 (would expire at t=1000ms), then again at t=500ms (expires at t=1500ms).
        listener.onDisconnected()
        advanceTimeBy(500)
        listener.onDisconnected()

        // Past the superseded first deadline (t=1000ms), before the second deadline (t=1500ms).
        advanceTimeBy(700)
        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }

        // Past the second deadline (t=1500ms).
        advanceTimeBy(400)
        advanceUntilIdle()

        val reasonSlot = slot<CallLeaveReason>()
        verify(exactly = 1) { lifecycle.leave(capture(reasonSlot)) }
        val backendReason = reasonSlot.captured as CallLeaveReason.Backend
        assertThat(backendReason.cause).isEqualTo(BackendCause.LEAVE_TIMEOUT_AFTER_DISCONNECT)
    }

    @Test
    fun `cancelLeaveTimeout cancels active timer even after repeated disconnects`() = runTest(
        testDispatcher,
    ) {
        val monitor = monitor()
        val listener = listenerOf(monitor)

        listener.onDisconnected()
        advanceTimeBy(500)
        listener.onDisconnected()
        monitor.cancelLeaveTimeout()
        advanceTimeBy(2_000)
        advanceUntilIdle()

        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
    }

    @Test
    fun `rapid disconnect then immediate connect cancels timer before it starts`() = runTest(
        testDispatcher,
    ) {
        val listener = listenerOf(monitor())

        listener.onDisconnected()
        listener.onDisconnected()
        listener.onConnected()
        advanceTimeBy(2_000)
        advanceUntilIdle()

        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
    }

    @Test
    fun `unsubscribe cancels active timer and ignores late callbacks until resubscribed`() = runTest(
        testDispatcher,
    ) {
        val monitor = monitor()
        val listener = listenerOf(monitor)

        monitor.subscribe()
        listener.onDisconnected()
        advanceTimeBy(500)
        monitor.unsubscribe()

        // Late in-flight callbacks arriving after unsubscribe must be ignored.
        listener.onDisconnected()
        listener.onConnected()
        advanceTimeBy(2_000)
        advanceUntilIdle()

        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
        coVerify(exactly = 0) { reconnector.reconnect(any(), any()) }

        // Re-subscribing on a subsequent join re-enables disconnect handling.
        monitor.subscribe()
        listener.onDisconnected()
        advanceTimeBy(2_000)
        advanceUntilIdle()

        verify(exactly = 1) { lifecycle.leave(any<CallLeaveReason>()) }
    }

    @Test
    fun `concurrent disconnects followed by connect leave no orphaned timer`() {
        val monitor = monitor()
        val listener = listenerOf(monitor)

        runBlocking {
            List(16) {
                async(Dispatchers.Default) { listener.onDisconnected() }
            }.awaitAll()
            listener.onConnected()
        }

        testScope.advanceTimeBy(5_000)
        testScope.advanceUntilIdle()

        verify(exactly = 0) { lifecycle.leave(any<CallLeaveReason>()) }
    }
}
