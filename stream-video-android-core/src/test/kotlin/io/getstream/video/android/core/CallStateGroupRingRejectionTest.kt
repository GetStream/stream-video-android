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
import io.getstream.android.video.generated.models.CallSessionResponse
import io.getstream.android.video.generated.models.GetCallResponse
import io.getstream.android.video.generated.models.MemberResponse
import io.getstream.android.video.generated.models.VideoEvent
import io.getstream.video.android.core.base.TestBase
import io.getstream.video.android.core.base.toResponse
import io.getstream.video.android.core.utils.toResponse
import io.getstream.video.android.model.User
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.threeten.bp.OffsetDateTime
import org.threeten.bp.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
internal class CallStateGroupRingRejectionTest : TestBase() {

    private val uncaughtExceptions = CopyOnWriteArrayList<Throwable>()
    private val scope = CoroutineScope(
        SupervisorJob() +
            dispatcherRule.testDispatcher +
            CoroutineExceptionHandler { _, e -> uncaughtExceptions += e },
    )

    private val creator = User(id = "creator", createdAt = nowUtc, updatedAt = nowUtc)
    private val alice = User(id = "alice", createdAt = nowUtc, updatedAt = nowUtc)
    private val callee = User(id = "callee", createdAt = nowUtc, updatedAt = nowUtc)

    private val activeCall = MutableStateFlow<Call?>(null)
    private val ringingCall = MutableStateFlow<Call?>(null)

    private val clientState = mockk<ClientState>(relaxed = true) {
        every { activeCall } returns this@CallStateGroupRingRejectionTest.activeCall
        every { ringingCall } returns this@CallStateGroupRingRejectionTest.ringingCall
    }

    private val call = mockk<Call>(relaxed = true) {
        every { type } returns "default"
        every { id } returns "group-ring-test"
        every { cid } returns "default:group-ring-test"
        every { events } returns MutableSharedFlow<VideoEvent>()
    }

    private val at: OffsetDateTime = OffsetDateTime.of(2026, 9, 16, 12, 0, 0, 0, ZoneOffset.UTC)

    @After
    fun tearDownScope() {
        scope.cancel()
        assertTrue(
            uncaughtExceptions.isEmpty(),
            "CallState coroutines threw: $uncaughtExceptions",
        )
    }

    private fun clientFor(user: User): StreamVideoClient = mockk(relaxed = true) {
        every { userId } returns user.id
        every { state } returns clientState
    }

    private fun member(user: User) = MemberResponse(
        createdAt = at,
        updatedAt = at,
        userId = user.id,
        user = user.toResponse(),
    )

    private fun getCallResponse(
        members: List<User>,
        rejectedBy: Map<String, OffsetDateTime> = emptyMap(),
        acceptedBy: Map<String, OffsetDateTime> = emptyMap(),
        endedAt: OffsetDateTime? = null,
    ): GetCallResponse {
        val baseCall = call.toResponse(creator.toResponse())
        val session = CallSessionResponse(
            anonymousParticipantCount = 0,
            id = "session-1",
            acceptedBy = acceptedBy,
            rejectedBy = rejectedBy,
        )
        return GetCallResponse(
            duration = "0ms",
            members = members.map(::member),
            call = baseCall.copy(session = session, endedAt = endedAt),
        )
    }

    @Test
    fun `cold start GetCallResponse keeps ringing for callee when another invitee declined`() {
        ringingCall.value = call
        val callState = CallState(clientFor(callee), call, callee, scope)

        callState.updateFromResponse(
            getCallResponse(
                members = listOf(creator, alice, callee),
                rejectedBy = mapOf(alice.id to at),
            ),
        )

        assertThat(callState.ringingState.value)
            .isEqualTo(RingingState.Incoming(acceptedByMe = false))
        verify(exactly = 0) { call.leave(any<CallLeaveReason>()) }
    }

    @Test
    fun `cold start GetCallResponse for creator cancelled call does not emit transient Incoming state`() {
        ringingCall.value = call
        val callState = CallState(clientFor(callee), call, callee, scope)
        val observedStates = mutableListOf<RingingState>()
        val job = scope.launch {
            callState.ringingState.collect { observedStates += it }
        }
        dispatcherRule.testDispatcher.scheduler.runCurrent()

        callState.updateFromResponse(
            getCallResponse(
                members = listOf(creator, callee),
                rejectedBy = mapOf(creator.id to at),
            ),
        )
        dispatcherRule.testDispatcher.scheduler.runCurrent()

        assertThat(callState.ringingState.value).isEqualTo(RingingState.RejectedByAll)
        assertThat(observedStates.filterIsInstance<RingingState.Incoming>()).isEmpty()
        job.cancel()
    }

    @Test
    fun `caller stays Outgoing when only one of two invitees declined and rejects once all declined`() {
        ringingCall.value = call
        val callState = CallState(clientFor(creator), call, creator, scope)

        callState.updateFromResponse(
            getCallResponse(
                members = listOf(creator, alice, callee),
                rejectedBy = mapOf(alice.id to at),
            ),
        )
        assertThat(callState.ringingState.value)
            .isEqualTo(RingingState.Outgoing(acceptedByCallee = false))
        verify(exactly = 0) { call.leave(any<CallLeaveReason>()) }

        callState.updateFromResponse(
            getCallResponse(
                members = listOf(creator, alice, callee),
                rejectedBy = mapOf(alice.id to at, callee.id to at),
            ),
        )
        assertThat(callState.ringingState.value).isEqualTo(RingingState.RejectedByAll)
    }

    @Test
    fun `caller does not transition to RejectedByAll when members list is empty`() {
        ringingCall.value = call
        val callState = CallState(clientFor(creator), call, creator, scope)

        callState.updateFromResponse(
            getCallResponse(
                members = emptyList(),
                rejectedBy = mapOf(alice.id to at),
            ),
        )

        assertThat(callState.ringingState.value)
            .isEqualTo(RingingState.Outgoing(acceptedByCallee = false))
        verify(exactly = 0) { call.leave(any<CallLeaveReason>()) }
    }

    @Test
    fun `caller does not transition to RejectedByAll when someone has accepted`() {
        ringingCall.value = call
        val callState = CallState(clientFor(creator), call, creator, scope)

        callState.updateFromResponse(
            getCallResponse(
                members = listOf(creator, alice, callee),
                acceptedBy = mapOf(alice.id to at),
                rejectedBy = mapOf(alice.id to at, callee.id to at),
            ),
        )

        assertThat(callState.ringingState.value)
            .isEqualTo(RingingState.Outgoing(acceptedByCallee = true))
        verify(exactly = 0) { call.leave(any<CallLeaveReason>()) }
    }
}
