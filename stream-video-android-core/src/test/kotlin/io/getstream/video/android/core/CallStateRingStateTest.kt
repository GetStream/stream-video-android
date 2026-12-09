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
import io.getstream.android.video.generated.models.CallAcceptedEvent
import io.getstream.android.video.generated.models.CallCreatedEvent
import io.getstream.android.video.generated.models.CallRejectedEvent
import io.getstream.android.video.generated.models.CallRingEvent
import io.getstream.android.video.generated.models.CallSessionResponse
import io.getstream.android.video.generated.models.GetCallRingStateResponse
import io.getstream.video.android.core.base.IntegrationTestBase
import io.getstream.video.android.core.base.toResponse
import io.getstream.video.android.core.utils.toResponse
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.threeten.bp.OffsetDateTime
import org.threeten.bp.ZoneOffset

/**
 * Covers how polled ring states and full call-state refreshes are folded into [CallState]
 * with session-scoped `acceptedBy`, `rejectedBy`, and `missedBy` semantics.
 */
@RunWith(RobolectricTestRunner::class)
class CallStateRingStateTest : IntegrationTestBase(connectCoordinatorWS = false) {

    // A fixed instant on a plain UTC offset: ThreeTenBP has no time-zone data registered in
    // unit tests, so anything resolving a zone id throws.
    private val now: OffsetDateTime =
        OffsetDateTime.of(2026, 9, 15, 12, 0, 0, 0, ZoneOffset.UTC)

    private fun session(
        id: String = "session-1",
        acceptedBy: Map<String, OffsetDateTime> = emptyMap(),
        rejectedBy: Map<String, OffsetDateTime> = emptyMap(),
        missedBy: Map<String, OffsetDateTime> = emptyMap(),
        endedAt: OffsetDateTime? = null,
    ) = CallSessionResponse(
        anonymousParticipantCount = 0,
        id = id,
        acceptedBy = acceptedBy,
        rejectedBy = rejectedBy,
        missedBy = missedBy,
        endedAt = endedAt,
    )

    private fun callWithSession(
        session: CallSessionResponse? = session(),
    ): Call {
        val call = client.call("default", randomUUID())
        val response = call.toResponse(client.user.toResponse()).copy(
            createdAt = now,
            session = session,
        )
        call.state.updateFromResponse(response)
        return call
    }

    private fun ringState(
        sessionId: String = "session-1",
        acceptedBy: Map<String, OffsetDateTime> = emptyMap(),
        rejectedBy: Map<String, OffsetDateTime> = emptyMap(),
        missedBy: Map<String, OffsetDateTime> = emptyMap(),
        sessionEndedAt: OffsetDateTime? = null,
        callEndedAt: OffsetDateTime? = null,
    ) = GetCallRingStateResponse(
        callCid = "default:ring-state",
        createdByUserId = "caller",
        duration = "0ms",
        sessionId = sessionId,
        acceptedBy = acceptedBy,
        rejectedBy = rejectedBy,
        missedBy = missedBy,
        sessionEndedAt = sessionEndedAt,
        callEndedAt = callEndedAt,
    )

    @Test
    fun `a polled accept lands in acceptedBy and session`() = runTest {
        val call = callWithSession()

        call.state.updateFromRingState(ringState(acceptedBy = mapOf("callee" to now)))

        assertThat(call.state.acceptedBy.value).containsExactly("callee")
        assertThat(call.state.session.value?.acceptedBy).containsExactly("callee", now)
    }

    @Test
    fun `a polled reject lands in rejectedBy and session`() = runTest {
        val call = callWithSession()

        call.state.updateFromRingState(ringState(rejectedBy = mapOf("callee" to now)))

        assertThat(call.state.rejectedBy.value).containsExactly("callee")
        assertThat(call.state.session.value?.rejectedBy).containsExactly("callee", now)
    }

    @Test
    fun `a polled miss merges into session missedBy`() = runTest {
        val call = callWithSession()

        call.state.updateFromRingState(ringState(missedBy = mapOf("callee" to now)))

        assertThat(call.state.session.value?.missedBy).containsExactly("callee", now)
    }

    /**
     * The failure mode AND-1413 describes: merging one map while replacing another drops
     * rejections. Polling every few seconds would otherwise erase them repeatedly.
     */
    @Test
    fun `polling one map does not erase the other`() = runTest {
        val call = callWithSession()

        call.state.updateFromRingState(ringState(rejectedBy = mapOf("first" to now)))
        call.state.updateFromRingState(ringState(acceptedBy = mapOf("second" to now)))

        assertThat(call.state.rejectedBy.value).containsExactly("first")
        assertThat(call.state.acceptedBy.value).containsExactly("second")
        assertThat(call.state.session.value?.rejectedBy).containsExactly("first", now)
        assertThat(call.state.session.value?.acceptedBy).containsExactly("second", now)
    }

    @Test
    fun `an empty read does not narrow what is already known`() = runTest {
        val call = callWithSession()

        call.state.updateFromRingState(ringState(acceptedBy = mapOf("callee" to now)))
        call.state.updateFromRingState(ringState())

        assertThat(call.state.acceptedBy.value).containsExactly("callee")
        assertThat(call.state.session.value?.acceptedBy).containsExactly("callee", now)
    }

    @Test
    fun `polling preserves existing websocket timestamps when both sides know a user`() = runTest {
        val wsTime = now.minusSeconds(10)
        val pollTime = now
        val call = callWithSession(
            session(
                acceptedBy = mapOf("u1" to wsTime),
                rejectedBy = mapOf("u2" to wsTime),
                missedBy = mapOf("u3" to wsTime),
            ),
        )

        call.state.updateFromRingState(
            ringState(
                acceptedBy = mapOf("u1" to pollTime, "u4" to pollTime),
                rejectedBy = mapOf("u2" to pollTime),
                missedBy = mapOf("u3" to pollTime),
            ),
        )

        val updated = call.state.session.value!!
        assertThat(updated.acceptedBy).containsExactly("u1", wsTime, "u4", pollTime)
        assertThat(updated.rejectedBy).containsExactly("u2", wsTime)
        assertThat(updated.missedBy).containsExactly("u3", wsTime)
    }

    @Test
    fun `a polled ring state when session is null records endedAt without resurrecting accept or reject sets`() =
        runTest {
            val call = client.call("default", randomUUID())

            call.state.updateFromRingState(
                ringState(
                    acceptedBy = mapOf("callee" to now),
                    rejectedBy = mapOf("other" to now),
                    callEndedAt = now,
                ),
            )

            assertThat(call.state.acceptedBy.value).isEmpty()
            assertThat(call.state.rejectedBy.value).isEmpty()
            assertThat(call.state.endedAt.value).isEqualTo(now)
        }

    @Test
    fun `a non-ended polled ring state is ignored when session is null`() = runTest {
        val call = client.call("default", randomUUID())

        call.state.updateFromRingState(
            ringState(
                acceptedBy = mapOf("callee" to now),
                rejectedBy = mapOf("other" to now),
            ),
        )

        assertThat(call.state.acceptedBy.value).isEmpty()
        assertThat(call.state.rejectedBy.value).isEmpty()
        assertThat(call.state.endedAt.value).isNull()
    }

    @Test
    fun `a polled ring state for another session is ignored`() = runTest {
        val call = callWithSession(session(id = "session-2"))

        call.state.updateFromRingState(
            ringState(
                sessionId = "session-1",
                acceptedBy = mapOf("callee" to now),
                rejectedBy = mapOf("other" to now),
                missedBy = mapOf("third" to now),
                callEndedAt = now,
            ),
        )

        assertThat(call.state.acceptedBy.value).isEmpty()
        assertThat(call.state.rejectedBy.value).isEmpty()
        assertThat(call.state.session.value?.missedBy).isEmpty()
        assertThat(call.state.endedAt.value).isNull()
    }

    @Test
    fun `an ended session is recorded even when the same read carries an accept`() = runTest {
        val call = callWithSession()

        call.state.updateFromRingState(
            ringState(acceptedBy = mapOf("callee" to now), sessionEndedAt = now),
        )

        // endedAt is what updateRingingState reads to refuse the join, so it must be set by the
        // same read that reports the accept, not by a later one.
        assertThat(call.state.endedAt.value).isEqualTo(now)
        assertThat(call.state.session.value?.endedAt).isEqualTo(now)
    }

    @Test
    fun `a call end is recorded`() = runTest {
        val call = callWithSession()

        call.state.updateFromRingState(ringState(callEndedAt = now))

        assertThat(call.state.endedAt.value).isEqualTo(now)
        assertThat(call.state.session.value?.endedAt).isEqualTo(now)
    }

    @Test
    fun `an already known end is not overwritten by a later read`() = runTest {
        val call = callWithSession()
        val earlier = now.minusSeconds(30)

        call.state.updateFromRingState(ringState(callEndedAt = earlier))
        call.state.updateFromRingState(ringState(callEndedAt = now))

        assertThat(call.state.endedAt.value).isEqualTo(earlier)
        assertThat(call.state.session.value?.endedAt).isEqualTo(earlier)
    }

    @Test
    fun `full call response replaces acceptedBy and rejectedBy symmetrically`() = runTest {
        val call = callWithSession(
            session(
                id = "session-1",
                acceptedBy = mapOf("u1" to now),
                rejectedBy = mapOf("u2" to now),
            ),
        )
        assertThat(call.state.acceptedBy.value).containsExactly("u1")
        assertThat(call.state.rejectedBy.value).containsExactly("u2")

        // Server snapshot for a new ring attempt / reset replaces both maps symmetrically.
        val refreshed = call.toResponse(client.user.toResponse()).copy(
            createdAt = now,
            session = session(
                id = "session-2",
                acceptedBy = emptyMap(),
                rejectedBy = mapOf("u3" to now),
            ),
        )
        call.state.updateFromResponse(refreshed)

        assertThat(call.state.acceptedBy.value).isEmpty()
        assertThat(call.state.rejectedBy.value).containsExactly("u3")

        // A null session clears both maps symmetrically.
        call.state.updateFromResponse(refreshed.copy(session = null))

        assertThat(call.state.acceptedBy.value).isEmpty()
        assertThat(call.state.rejectedBy.value).isEmpty()
    }

    @Test
    fun `in-flight full call response for the same session preserves websocket accept and reject`() =
        runTest {
            val call = callWithSession(
                session(
                    id = "session-1",
                    acceptedBy = mapOf("ws-accepter" to now),
                    rejectedBy = mapOf("ws-rejecter" to now),
                ),
            )

            // Snapshot requested before the WebSocket events arrived for the same session.
            val staleSameSessionSnapshot = call.toResponse(client.user.toResponse()).copy(
                createdAt = now,
                session = session(
                    id = "session-1",
                    acceptedBy = emptyMap(),
                    rejectedBy = emptyMap(),
                ),
            )
            call.state.updateFromResponse(staleSameSessionSnapshot)

            assertThat(call.state.acceptedBy.value).containsExactly("ws-accepter")
            assertThat(call.state.rejectedBy.value).containsExactly("ws-rejecter")
        }

    @Test
    fun `delayed CallCreatedEvent with null session does not clear hydrated session`() = runTest {
        val hydrated = session(
            id = "session-1",
            acceptedBy = mapOf("u1" to now),
            rejectedBy = mapOf("u2" to now),
        )
        val call = callWithSession(hydrated)
        val userResponse = client.user.toResponse()

        val delayedCreated = CallCreatedEvent(
            call = call.toResponse(userResponse).copy(createdAt = now, session = null),
            callCid = call.cid,
            createdAt = now,
            members = emptyList(),
            type = "call.created",
        )
        call.state.handleEvent(delayedCreated)

        assertThat(call.state.session.value).isEqualTo(hydrated)
        assertThat(call.state.acceptedBy.value).containsExactly("u1")
        assertThat(call.state.rejectedBy.value).containsExactly("u2")
    }

    @Test
    fun `CallAcceptedEvent and CallRejectedEvent ignore a different session and preserve same-session state symmetrically`() =
        runTest {
            val call = callWithSession(
                session(
                    id = "session-1",
                    acceptedBy = mapOf("stale-user" to now),
                    rejectedBy = mapOf("stale-reject" to now),
                ),
            )
            val callee = testData.users["tommaso"]!!.toResponse()

            // An accept for a different session must not wipe the session we already have.
            call.state.handleEvent(
                CallAcceptedEvent(
                    call = call.toResponse(client.user.toResponse()).copy(
                        createdAt = now,
                        session = session(
                            id = "session-2",
                            acceptedBy = mapOf(callee.id to now),
                            rejectedBy = emptyMap(),
                        ),
                    ),
                    callCid = call.cid,
                    createdAt = now,
                    user = callee,
                    type = "call.accepted",
                ),
            )

            assertThat(call.state.session.value?.id).isEqualTo("session-1")
            assertThat(call.state.acceptedBy.value).containsExactly("stale-user")
            assertThat(call.state.rejectedBy.value).containsExactly("stale-reject")

            // Another event for the same session merges symmetrically so the accept is not dropped.
            val otherCallee = testData.users["thierry"]!!.toResponse()
            val sameSessionReject = session(
                id = "session-1",
                acceptedBy = emptyMap(),
                rejectedBy = mapOf(otherCallee.id to now),
            )
            call.state.handleEvent(
                CallRejectedEvent(
                    call = call.toResponse(client.user.toResponse()).copy(
                        createdAt = now,
                        session = sameSessionReject,
                    ),
                    callCid = call.cid,
                    createdAt = now,
                    user = otherCallee,
                    type = "call.rejected",
                ),
            )

            assertThat(call.state.acceptedBy.value).containsExactly("stale-user")
            assertThat(call.state.rejectedBy.value).containsExactly("stale-reject", otherCallee.id)
            assertThat(call.state.session.value?.acceptedBy?.keys).containsExactly("stale-user")
            assertThat(call.state.session.value?.rejectedBy?.keys)
                .containsExactly("stale-reject", otherCallee.id)

            // If the same user accepts after rejecting in the same session, they leave rejectedBy.
            call.state.handleEvent(
                CallAcceptedEvent(
                    call = call.toResponse(client.user.toResponse()).copy(
                        createdAt = now,
                        session = session(
                            id = "session-1",
                            acceptedBy = mapOf(otherCallee.id to now),
                            rejectedBy = emptyMap(),
                        ),
                    ),
                    callCid = call.cid,
                    createdAt = now,
                    user = otherCallee,
                    type = "call.accepted",
                ),
            )
            assertThat(call.state.acceptedBy.value).containsExactly("stale-user", otherCallee.id)
            assertThat(call.state.rejectedBy.value).containsExactly("stale-reject")
            assertThat(call.state.session.value?.acceptedBy?.keys)
                .containsExactly("stale-user", otherCallee.id)
            assertThat(call.state.session.value?.rejectedBy?.keys).containsExactly("stale-reject")

            // A reject for yet another session still leaves the current session in place.
            call.state.handleEvent(
                CallRejectedEvent(
                    call = call.toResponse(client.user.toResponse()).copy(
                        createdAt = now,
                        session = session(
                            id = "session-3",
                            acceptedBy = emptyMap(),
                            rejectedBy = mapOf(callee.id to now),
                        ),
                    ),
                    callCid = call.cid,
                    createdAt = now,
                    user = callee,
                    type = "call.rejected",
                ),
            )

            assertThat(call.state.session.value?.id).isEqualTo("session-1")
            assertThat(call.state.acceptedBy.value).containsExactly("stale-user", otherCallee.id)
            assertThat(call.state.rejectedBy.value).containsExactly("stale-reject")
        }

    @Test
    fun `same-session snapshot removes a user listed on only one side`() = runTest {
        val call = callWithSession(
            session(
                id = "session-1",
                acceptedBy = mapOf("other" to now, "kept" to now),
                rejectedBy = mapOf("callee" to now),
            ),
        )

        call.state.updateFromResponse(
            call.toResponse(client.user.toResponse()).copy(
                createdAt = now,
                session = session(
                    id = "session-1",
                    acceptedBy = mapOf("callee" to now),
                    rejectedBy = mapOf("other" to now),
                ),
            ),
        )

        assertThat(call.state.acceptedBy.value).containsExactly("callee", "kept")
        assertThat(call.state.rejectedBy.value).containsExactly("other")
        assertThat(call.state.session.value?.acceptedBy?.keys).containsExactly("callee", "kept")
        assertThat(call.state.session.value?.rejectedBy?.keys).containsExactly("other")
    }

    @Test
    fun `CallRingEvent on a call with prior ended session resets stale state before evaluating ringingState`() =
        runTest {
            val caller = testData.users["tommaso"]!!.toResponse()
            val call = client.call("default", randomUUID())
            // Seed a prior ended session where the local user had accepted.
            call.state.updateFromResponse(
                call.toResponse(caller).copy(
                    createdAt = now,
                    endedAt = now,
                    session = session(
                        id = "session-1",
                        acceptedBy = mapOf(client.user.id to now),
                    ),
                ),
            )
            assertThat(call.state.acceptedBy.value).containsExactly(client.user.id)
            assertThat(call.state.endedAt.value).isEqualTo(now)

            // Re-ring the same call in a new session while registered as ringingCall.
            client.state._ringingCall.value = call
            val newSession = session(id = "session-2")
            call.state.handleEvent(
                CallRingEvent(
                    call = call.toResponse(caller).copy(
                        createdAt = now,
                        endedAt = null,
                        session = newSession,
                    ),
                    callCid = call.cid,
                    createdAt = now,
                    members = emptyList(),
                    sessionId = newSession.id,
                    type = "call.ring",
                    user = caller,
                    video = true,
                ),
            )

            assertThat(call.state.session.value).isEqualTo(newSession)
            assertThat(call.state.acceptedBy.value).isEmpty()
            assertThat(call.state.endedAt.value).isNull()
            assertThat(call.state.ringingState.value)
                .isEqualTo(RingingState.Incoming(acceptedByMe = false))
        }
}
