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

package io.getstream.video.android.core.notifications.internal.service

import io.getstream.android.video.generated.models.CallResponse
import io.getstream.android.video.generated.models.CallSessionResponse
import io.getstream.android.video.generated.models.GetCallResponse
import io.getstream.android.video.generated.models.UserResponse
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.CallState
import io.getstream.video.android.model.User
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.threeten.bp.OffsetDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HandledRingCallResolverTest {

    private val timestamp = OffsetDateTime.parse("2026-01-01T00:00:00Z")

    private fun stubCall(
        endedAt: OffsetDateTime? = null,
        sessionEndedAt: OffsetDateTime? = null,
        createdById: String? = "caller",
        acceptedBy: Set<String> = emptySet(),
        rejectedBy: Set<String> = emptySet(),
        missedBy: Map<String, OffsetDateTime> = emptyMap(),
        acceptedOnThisDevice: Boolean = false,
    ): Call {
        val session = if (sessionEndedAt != null || missedBy.isNotEmpty()) {
            CallSessionResponse(
                anonymousParticipantCount = 0,
                id = "session-1",
                endedAt = sessionEndedAt,
                missedBy = missedBy,
            )
        } else {
            null
        }
        val state = mockk<CallState> {
            every { this@mockk.endedAt } returns MutableStateFlow(endedAt)
            every { this@mockk.session } returns MutableStateFlow(session)
            every { this@mockk.createdBy } returns MutableStateFlow(createdById?.let { User(id = it) })
            every { this@mockk.acceptedBy } returns MutableStateFlow(acceptedBy)
            every { this@mockk.rejectedBy } returns MutableStateFlow(rejectedBy)
            every { this@mockk.acceptedOnThisDevice } returns acceptedOnThisDevice
        }
        return mockk {
            every { this@mockk.state } returns state
        }
    }

    @Test
    fun `call endedAt resolves to CALL_HAS_ENDED`() {
        val call = stubCall(endedAt = timestamp)

        assertEquals(HandledRingReason.CALL_HAS_ENDED, HandledRingCallResolver.resolve(call, "me"))
        assertTrue(HandledRingCallResolver.isRejectRedundant(call, "me"))
    }

    @Test
    fun `session endedAt resolves to CALL_HAS_ENDED`() {
        val call = stubCall(sessionEndedAt = timestamp)

        assertEquals(HandledRingReason.CALL_HAS_ENDED, HandledRingCallResolver.resolve(call, "me"))
        assertTrue(HandledRingCallResolver.isRejectRedundant(call, "me"))
    }

    @Test
    fun `accepted on another device resolves to USER_RESPONDED_ELSEWHERE`() {
        val call = stubCall(acceptedBy = setOf("me"), acceptedOnThisDevice = false)

        assertEquals(
            HandledRingReason.USER_RESPONDED_ELSEWHERE,
            HandledRingCallResolver.resolve(call, "me"),
        )
        assertTrue(HandledRingCallResolver.isRejectRedundant(call, "me"))
    }

    @Test
    fun `accepted on this device does not resolve as handled elsewhere`() {
        val call = stubCall(acceptedBy = setOf("me"), acceptedOnThisDevice = true)

        assertNull(HandledRingCallResolver.resolve(call, "me"))
        assertFalse(HandledRingCallResolver.isRejectRedundant(call, "me"))
    }

    @Test
    fun `rejected by current user resolves to USER_RESPONDED_ELSEWHERE`() {
        val call = stubCall(rejectedBy = setOf("me"))

        assertEquals(
            HandledRingReason.USER_RESPONDED_ELSEWHERE,
            HandledRingCallResolver.resolve(call, "me"),
        )
        assertTrue(HandledRingCallResolver.isRejectRedundant(call, "me"))
    }

    @Test
    fun `missed by current user resolves to USER_RESPONDED_ELSEWHERE`() {
        val call = stubCall(missedBy = mapOf("me" to timestamp))

        assertEquals(
            HandledRingReason.USER_RESPONDED_ELSEWHERE,
            HandledRingCallResolver.resolve(call, "me"),
        )
        assertTrue(HandledRingCallResolver.isRejectRedundant(call, "me"))
    }

    @Test
    fun `creator rejected before anyone else accepted resolves to CREATOR_REJECTED`() {
        val call = stubCall(createdById = "caller", rejectedBy = setOf("caller"))

        assertEquals(
            HandledRingReason.CREATOR_REJECTED,
            HandledRingCallResolver.resolve(call, "me"),
        )
        assertTrue(HandledRingCallResolver.isRejectRedundant(call, "me"))
    }

    @Test
    fun `creator rejected after another participant accepted stays live`() {
        val call = stubCall(
            createdById = "caller",
            rejectedBy = setOf("caller"),
            acceptedBy = setOf("other-callee"),
        )

        assertNull(HandledRingCallResolver.resolve(call, "me"))
        assertFalse(HandledRingCallResolver.isRejectRedundant(call, "me"))
    }

    @Test
    fun `live unanswered incoming call resolves to null`() {
        val call = stubCall()

        assertNull(HandledRingCallResolver.resolve(call, "me"))
        assertFalse(HandledRingCallResolver.isRejectRedundant(call, "me"))
    }

    @Test
    fun `isRejectRedundant is always false for the caller`() {
        val endedOutgoing = stubCall(createdById = "me", endedAt = timestamp)
        val cancelledOutgoing = stubCall(createdById = "me", rejectedBy = setOf("me"))

        assertFalse(HandledRingCallResolver.isRejectRedundant(endedOutgoing, "me"))
        assertFalse(HandledRingCallResolver.isRejectRedundant(cancelledOutgoing, "me"))
    }

    @Test
    fun `resolve from GetCallResponse reads fresh session fields directly`() {
        val creator = mockk<UserResponse>(relaxed = true) {
            every { id } returns "caller"
        }
        val endedCall = mockk<CallResponse>(relaxed = true) {
            every { endedAt } returns timestamp
            every { session } returns null
            every { createdBy } returns creator
        }
        val endedResponse = mockk<GetCallResponse>(relaxed = true) {
            every { call } returns endedCall
        }
        assertEquals(
            HandledRingReason.CALL_HAS_ENDED,
            HandledRingCallResolver.resolve(
                endedResponse,
                acceptedOnThisDevice = false,
                currentUserId = "me",
            ),
        )

        val liveCall = mockk<CallResponse>(relaxed = true) {
            every { endedAt } returns null
            every { session } returns CallSessionResponse(
                anonymousParticipantCount = 0,
                id = "session-2",
            )
            every { createdBy } returns creator
        }
        val liveResponse = mockk<GetCallResponse>(relaxed = true) {
            every { call } returns liveCall
        }
        assertNull(
            HandledRingCallResolver.resolve(
                liveResponse,
                acceptedOnThisDevice = false,
                currentUserId = "me",
            ),
        )
    }
}
