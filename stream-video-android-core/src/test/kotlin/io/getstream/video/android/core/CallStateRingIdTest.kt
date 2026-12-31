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

import com.google.common.truth.Truth.assertThat
import io.getstream.android.video.api.generated.models.GetOrCreateCallResponse
import io.getstream.android.video.api.generated.models.JoinCallResponse
import io.getstream.android.video.api.generated.models.RingCallResponse
import io.getstream.android.video.api.generated.models.VideoEvent
import io.getstream.video.android.core.base.TestBase
import io.getstream.video.android.core.base.toResponse
import io.getstream.video.android.core.utils.toResponse
import io.getstream.video.android.model.User
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The ring id a call keeps so that accept, reject and join can name the ring they answer.
 */
@RunWith(RobolectricTestRunner::class)
internal class CallStateRingIdTest : TestBase() {

    private val scope = CoroutineScope(SupervisorJob() + dispatcherRule.testDispatcher)

    private val user = User(id = "callee", createdAt = nowUtc, updatedAt = nowUtc)

    private val clientState = mockk<ClientState>(relaxed = true) {
        every { activeCall } returns MutableStateFlow(null)
        every { ringingCall } returns MutableStateFlow(null)
    }
    private val client = mockk<StreamVideoClient>(relaxed = true) {
        every { userId } returns this@CallStateRingIdTest.user.id
        every { state } returns clientState
    }
    private val call = mockk<Call>(relaxed = true) {
        every { type } returns "default"
        every { id } returns "ring-id-test"
        every { cid } returns "default:ring-id-test"
        every { events } returns MutableSharedFlow<VideoEvent>()
    }

    @After
    fun tearDownScope() {
        scope.cancel()
    }

    @Test
    fun `no ring id is known until a ring is seen`() {
        val callState = CallState(client, call, user, scope)

        assertThat(callState.ringId()).isNull()
    }

    @Test
    fun `a newer ring replaces the ring id`() {
        val callState = CallState(client, call, user, scope)

        callState.updateRingId("ring-1")
        callState.updateRingId("ring-2")

        assertThat(callState.ringId()).isEqualTo("ring-2")
    }

    @Test
    fun `a response without a ring id keeps the known one`() {
        val callState = CallState(client, call, user, scope)
        callState.updateRingId("ring-1")

        callState.updateRingId(null)
        callState.updateRingId("")
        callState.updateRingId("  ")

        assertThat(callState.ringId()).isEqualTo("ring-1")
    }

    @Test
    fun `a newer ring replaces the id and a ring without an id clears it`() {
        val callState = CallState(client, call, user, scope)

        callState.onRingReceived("ring-1")
        callState.onRingReceived("ring-2")
        assertThat(callState.ringId()).isEqualTo("ring-2")

        callState.onRingReceived(null)
        assertThat(callState.ringId()).isNull()

        callState.onRingReceived("ring-3")
        callState.onRingReceived(" ")
        assertThat(callState.ringId()).isNull()
    }

    @Test
    fun `a ring response keeps its ring id and one without an id keeps the known one`() {
        val callState = CallState(client, call, user, scope)

        callState.updateFromResponse(RingCallResponse(duration = "1ms", ringId = "ring-1"))
        assertThat(callState.ringId()).isEqualTo("ring-1")

        callState.updateFromResponse(RingCallResponse(duration = "1ms"))
        assertThat(callState.ringId()).isEqualTo("ring-1")
    }

    @Test
    fun `a create response keeps its ring id and one without an id keeps the known one`() {
        val callState = CallState(client, call, user, scope)

        callState.updateFromResponse(getOrCreateResponse(ringId = "ring-1"))
        assertThat(callState.ringId()).isEqualTo("ring-1")

        callState.updateFromResponse(getOrCreateResponse(ringId = null))
        assertThat(callState.ringId()).isEqualTo("ring-1")
    }

    @Test
    fun `a join response keeps its ring id and one without an id keeps the known one`() {
        val callState = CallState(client, call, user, scope)

        callState.updateFromResponse(joinResponse(ringId = "ring-1"))
        assertThat(callState.ringId()).isEqualTo("ring-1")

        callState.updateFromResponse(joinResponse(ringId = null))
        assertThat(callState.ringId()).isEqualTo("ring-1")
    }

    private fun callResponse() = call.toResponse(user.toResponse())

    private fun getOrCreateResponse(ringId: String?) = GetOrCreateCallResponse(
        created = false,
        duration = "1ms",
        members = emptyList(),
        ownCapabilities = emptyList(),
        call = callResponse(),
        ringId = ringId,
    )

    private fun joinResponse(ringId: String?) = JoinCallResponse(
        created = false,
        duration = "1ms",
        members = emptyList(),
        ownCapabilities = emptyList(),
        call = callResponse(),
        credentials = mockk(relaxed = true),
        statsOptions = mockk(relaxed = true),
        ringId = ringId,
    )

    @Test
    fun `clearing forgets the ring id`() {
        val callState = CallState(client, call, user, scope)
        callState.updateRingId("ring-1")

        callState.clearRingId()

        assertThat(callState.ringId()).isNull()
    }
}
