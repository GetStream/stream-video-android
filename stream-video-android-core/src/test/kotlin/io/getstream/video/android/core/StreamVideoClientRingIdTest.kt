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
import androidx.lifecycle.Lifecycle
import io.getstream.android.core.api.StreamClient
import io.getstream.android.core.api.model.connection.StreamConnectionState
import io.getstream.android.video.api.generated.models.AcceptCallRequest
import io.getstream.android.video.api.generated.models.CallRingEvent
import io.getstream.android.video.api.generated.models.JoinCallRequest
import io.getstream.android.video.api.generated.models.RejectCallRequest
import io.getstream.android.video.internal.generated.apis.ProductvideoApi
import io.getstream.video.android.core.call.CallBusyHandler
import io.getstream.video.android.core.internal.module.CoordinatorConnectionModule
import io.getstream.video.android.core.model.RejectReason
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Where the client learns a ring id from the coordinator socket, and how it puts one on the
 * accept, reject and join requests.
 */
class StreamVideoClientRingIdTest {

    private lateinit var client: StreamVideoClient
    private lateinit var api: ProductvideoApi
    private lateinit var busyHandler: CallBusyHandler
    private lateinit var call: Call
    private lateinit var callState: CallState

    @Before
    fun setup() {
        api = mockk(relaxed = true)
        val coordinator = mockk<CoordinatorConnectionModule>(relaxed = true) {
            every { api } returns this@StreamVideoClientRingIdTest.api
        }
        val streamClient = mockk<StreamClient>(relaxed = true)
        every { streamClient.subscribe(any()) } returns Result.success(mockk(relaxed = true))
        every { streamClient.connectionState } returns MutableStateFlow(StreamConnectionState.Idle)
        client = spyk(
            StreamVideoClient(
                context = mockk<Context>(relaxed = true),
                initialUser = mockk(relaxed = true),
                apiKey = "apikey",
                token = "token",
                lifecycle = mockk<Lifecycle>(relaxed = true),
                coordinatorConnectionModule = coordinator,
                streamClient = streamClient,
                tokenRepository = mockk(relaxed = true),
                streamNotificationManager = mockk(relaxed = true),
                enableCallNotificationUpdates = false,
                ringingConfig = mockk(relaxed = true),
                vibrationConfig = mockk(relaxed = true),
                analytics = mockk(relaxed = true),
            ),
            recordPrivateCalls = true,
        )
        client::class.java.getDeclaredField("state").apply {
            isAccessible = true
            set(client, mockk<ClientState>(relaxed = true))
        }
        busyHandler = mockk(relaxed = true)
        client::class.java.getDeclaredField("callBusyHandler").apply {
            isAccessible = true
            set(client, busyHandler)
        }
        callState = mockk(relaxed = true)
        call = mockk(relaxed = true) {
            every { state } returns callState
        }
        every { client.call("default", "123") } returns call
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private fun ringEvent(ringId: String?): CallRingEvent = mockk(relaxed = true) {
        every { callCid } returns "default:123"
        every { this@mockk.ringId } returns ringId
    }

    @Test
    fun `a ring event keeps its ring id on the call`() {
        val event = ringEvent("ring-1")
        every { busyHandler.shouldPropagateEvent(event) } returns true

        client.fireEvent(event)

        verify { callState.onRingReceived("ring-1") }
    }

    @Test
    fun `a ring dropped as busy still keeps its ring id for the busy reject`() {
        val event = ringEvent("ring-1")
        every { busyHandler.shouldPropagateEvent(event) } returns false

        client.fireEvent(event)

        verify { callState.onRingReceived("ring-1") }
    }

    @Test
    fun `a ring event without a ring id clears the id of an older ring`() {
        client::class.java.getDeclaredField("calls").apply {
            isAccessible = true
            set(client, mutableMapOf("default:123" to call))
        }
        val event = ringEvent(null)
        every { busyHandler.shouldPropagateEvent(event) } returns true

        client.fireEvent(event)

        verify { callState.onRingReceived(null) }
    }

    @Test
    fun `a ring without a ring id creates no call to clear`() {
        client.recordRingId("default:123", null)

        verify(exactly = 0) { client.call(any(), any()) }
    }

    @Test
    fun `accept with a ring id sends it in the body`() = runTest {
        client.accept("default", "123", ringId = "ring-1")

        coVerify { api.acceptCall("default", "123", AcceptCallRequest(ringId = "ring-1")) }
        coVerify(exactly = 0) { api.acceptCall("default", "123") }
    }

    @Test
    fun `accept without a ring id sends no body, as before`() = runTest {
        client.accept("default", "123")

        coVerify { api.acceptCall("default", "123") }
        coVerify(exactly = 0) { api.acceptCall(any(), any(), any<AcceptCallRequest>()) }
    }

    @Test
    fun `reject sends the ring id next to the reason`() = runTest {
        client.reject("default", "123", RejectReason.Decline, ringId = "ring-1")

        coVerify {
            api.rejectCall(
                "default",
                "123",
                RejectCallRequest(reason = RejectReason.Decline.alias, ringId = "ring-1"),
            )
        }
    }

    @Test
    fun `reject without a ring id sends the same request as before`() = runTest {
        client.reject("default", "123", RejectReason.Decline)

        coVerify {
            api.rejectCall("default", "123", RejectCallRequest(reason = RejectReason.Decline.alias))
        }
    }

    @Test
    fun `join puts the ring id on the join request`() = runTest {
        val request = slot<JoinCallRequest>()

        client.joinCall("default", "123", location = "AMS", ringId = "ring-1")

        coVerify { api.joinCall("default", "123", any(), capture(request)) }
        assertEquals("ring-1", request.captured.ringId)
    }

    @Test
    fun `join without a ring id leaves it off the join request`() = runTest {
        val request = slot<JoinCallRequest>()

        client.joinCall("default", "123", location = "AMS")

        coVerify { api.joinCall("default", "123", any(), capture(request)) }
        assertNull(request.captured.ringId)
    }
}
