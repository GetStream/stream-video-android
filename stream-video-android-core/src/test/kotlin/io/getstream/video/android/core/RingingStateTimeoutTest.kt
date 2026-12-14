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

import io.getstream.android.video.api.generated.models.CallEndedEvent
import io.getstream.android.video.api.generated.models.CallRejectedEvent
import io.getstream.android.video.api.generated.models.RejectCallResponse
import io.getstream.android.video.api.generated.models.VideoEvent
import io.getstream.log.Priority
import io.getstream.result.Result
import io.getstream.video.android.core.base.TestBase
import io.getstream.video.android.core.base.toResponse
import io.getstream.video.android.core.model.RejectReason
import io.getstream.video.android.core.utils.toResponse
import io.getstream.video.android.model.User
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A ring that times out rejects as the local user with reason "timeout", and that reject is
 * [RingingState.TimeoutNoAnswer]. [CallEndedEvent] carries no reason. If it is applied first it
 * is [RingingState.RejectedByAll] until the timeout reject arrives and replaces it. A decline
 * stays [RingingState.RejectedByAll].
 */
@RunWith(RobolectricTestRunner::class)
internal class RingingStateTimeoutTest : TestBase() {

    private val uncaughtExceptions = CopyOnWriteArrayList<Throwable>()
    private val scope = CoroutineScope(
        SupervisorJob() +
            dispatcherRule.testDispatcher +
            CoroutineExceptionHandler { _, e -> uncaughtExceptions += e },
    )

    private val caller = User(id = "caller", createdAt = nowUtc, updatedAt = nowUtc)
    private val callee = User(id = "callee", createdAt = nowUtc, updatedAt = nowUtc)

    private val activeCall = MutableStateFlow<Call?>(null)
    private val ringingCall = MutableStateFlow<Call?>(null)

    private val clientState = mockk<ClientState>(relaxed = true) {
        every { activeCall } returns this@RingingStateTimeoutTest.activeCall
        every { ringingCall } returns this@RingingStateTimeoutTest.ringingCall
    }

    @After
    fun tearDownScope() {
        scope.cancel()
        assertTrue(
            uncaughtExceptions.isEmpty(),
            "CallState coroutines threw: $uncaughtExceptions",
        )
    }

    @Test
    fun `an outgoing timeout reject is TimeoutNoAnswer`() {
        val callState = ringingCall(localUser = caller, createdBy = caller)
        assertTrue(callState.ringingState.value is RingingState.Outgoing)

        callState.handleEvent(rejectedBy(caller, reason = "timeout", createdBy = caller))

        assertEquals(RingingState.TimeoutNoAnswer, callState.ringingState.value)
    }

    @Test
    fun `an incoming timeout reject is TimeoutNoAnswer`() {
        val callState = ringingCall(localUser = callee, createdBy = caller)
        assertTrue(callState.ringingState.value is RingingState.Incoming)

        callState.handleEvent(rejectedBy(callee, reason = "timeout", createdBy = caller))

        assertEquals(RingingState.TimeoutNoAnswer, callState.ringingState.value)
    }

    @Test
    fun `call ended before the timeout reject becomes TimeoutNoAnswer`() {
        val callState = ringingCall(localUser = caller, createdBy = caller)

        callState.handleEvent(ended(createdBy = caller))
        assertEquals(RingingState.RejectedByAll, callState.ringingState.value)

        callState.handleEvent(rejectedBy(caller, reason = "timeout", createdBy = caller))

        assertEquals(RingingState.TimeoutNoAnswer, callState.ringingState.value)
    }

    @Test
    fun `a decline by the local user is RejectedByAll`() {
        val callState = ringingCall(localUser = callee, createdBy = caller)

        callState.handleEvent(rejectedBy(callee, reason = "decline", createdBy = caller))

        assertEquals(RingingState.RejectedByAll, callState.ringingState.value)
    }

    @Test
    fun `a reject by everyone stays RejectedByAll when the call has not ended`() {
        val callState = ringingCall(localUser = caller, createdBy = caller)
        callState.setRingingState(RingingState.RejectedByAll)

        callState.handleEvent(rejectedBy(callee, reason = "timeout", createdBy = caller))

        assertEquals(RingingState.RejectedByAll, callState.ringingState.value)
    }

    @Test
    fun `a decline stays RejectedByAll when a timeout reject follows`() {
        val callState = ringingCall(localUser = callee, createdBy = caller)

        callState.handleEvent(rejectedBy(callee, reason = "decline", createdBy = caller))
        callState.handleEvent(rejectedBy(callee, reason = "timeout", createdBy = caller))

        assertEquals(RingingState.RejectedByAll, callState.ringingState.value)
    }

    @Test
    fun `the ring timer publishes TimeoutNoAnswer while the call is still ringing`() {
        val callState =
            ringingCall(localUser = callee, createdBy = caller, autoCancelTimeoutMs = 30)
        val call = ringingCall.value!!
        coEvery {
            call.reject(any<RejectReason>())
        } returns Result.Success(RejectCallResponse(duration = "0"))
        assertTrue(callState.ringingState.value is RingingState.Incoming)

        advanceRingTimer()

        assertEquals(RingingState.TimeoutNoAnswer, callState.ringingState.value)
        coVerify(exactly = 1) { call.reject(any<RejectReason>()) }
        callState.cancelTimeout()
    }

    @Test
    fun `the ring timer does not publish TimeoutNoAnswer after the state leaves ringing`() {
        val callState =
            ringingCall(localUser = callee, createdBy = caller, autoCancelTimeoutMs = 30)
        val call = ringingCall.value!!
        coEvery {
            call.reject(any<RejectReason>())
        } returns Result.Success(RejectCallResponse(duration = "0"))
        assertTrue(callState.ringingState.value is RingingState.Incoming)

        // The timer has already read Incoming by the time activeCall is checked. Publishing
        // Active from that read is the window between the snapshot and the timeout write.
        val active = mockk<StateFlow<Call?>>()
        every { active.value } answers {
            callState.setRingingState(RingingState.Active)
            null
        }
        every { clientState.activeCall } returns active

        advanceRingTimer()

        assertEquals(RingingState.Active, callState.ringingState.value)
        coVerify(exactly = 0) { call.reject(any<RejectReason>()) }
        verify(exactly = 0) { call.leave(any<CallLeaveReason>()) }
        callState.cancelTimeout()
    }

    @Test
    fun `a timeout that lands during a ringing recompute is not replaced`() {
        val callState = ringingCall(localUser = caller, createdBy = caller)
        val call = ringingCall.value!!
        assertTrue(callState.ringingState.value is RingingState.Outgoing)

        // updateRingingState has already passed its terminal-state return when it reads the
        // ringing call. Publishing TimeoutNoAnswer from that read is an in-flight timer win.
        var published = false
        val hookedRingingCall = mockk<StateFlow<Call?>>()
        every { hookedRingingCall.value } answers {
            if (!published) {
                published = true
                callState.setRingingState(RingingState.TimeoutNoAnswer)
            }
            call
        }
        every { clientState.ringingCall } returns hookedRingingCall

        callState.updateRingingState()

        assertTrue(published)
        assertEquals(RingingState.TimeoutNoAnswer, callState.ringingState.value)
        verify(exactly = 1) { call.ringStatePoller.start(any(), any()) }
        callState.cancelTimeout()
    }

    @Test
    fun `a timeout that lands after the terminal check does not arm another timer`() {
        val callState = ringingCall(localUser = caller, createdBy = caller)
        val call = ringingCall.value!!
        val outgoing = callState.ringingState.value
        assertTrue(outgoing is RingingState.Outgoing)
        verify(exactly = 1) { call.ringStatePoller.start(any(), any()) }

        // Debug logs read _ringingState before the terminal check. Silence them so that read
        // cannot observe the timeout ahead of currentRingingState().
        setLogLevel(Priority.DEBUG)
        val flow = TimeoutAfterSnapshotFlow(outgoing)
        setInstanceField(callState, "_ringingState", flow)
        try {
            callState.updateRingingState()

            assertEquals(outgoing, flow.terminalValue, "reads=${flow.reads}")
            assertEquals(1, flow.terminalReads, "reads=${flow.reads}")
            assertEquals(RingingState.TimeoutNoAnswer, flow.value)
            verify(exactly = 1) { call.ringStatePoller.start(any(), any()) }
        } finally {
            callState.cancelTimeout()
            setLogLevel(Priority.VERBOSE)
        }
    }

    private fun advanceRingTimer() {
        val scheduler = dispatcherRule.testDispatcher.scheduler
        scheduler.advanceTimeBy(31)
        scheduler.runCurrent()
    }

    private fun CallState.setRingingState(state: RingingState) {
        val field = javaClass.getDeclaredField("_ringingState")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (field.get(this) as MutableStateFlow<RingingState>).value = state
    }

    private fun setInstanceField(target: Any, fieldName: String, value: Any) {
        val field = target.javaClass.getDeclaredField(fieldName)
        field.isAccessible = true
        try {
            field.set(target, value)
        } catch (exception: IllegalAccessException) {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafeField = unsafeClass.getDeclaredField("theUnsafe")
            unsafeField.isAccessible = true
            val unsafe = unsafeField.get(null)
            val offset = unsafeClass
                .getMethod("objectFieldOffset", java.lang.reflect.Field::class.java)
                .invoke(unsafe, field) as Long
            val put = unsafeClass.getMethod(
                "putObject",
                Any::class.java,
                java.lang.Long.TYPE,
                Any::class.java,
            )
            try {
                put.invoke(unsafe, target, offset, value)
            } catch (failure: ReflectiveOperationException) {
                failure.addSuppressed(exception)
                throw failure
            }
        }
    }

    private fun ringingCall(
        localUser: User,
        createdBy: User,
        autoCancelTimeoutMs: Int = 10_000,
    ): CallState {
        val client = mockk<StreamVideoClient>(relaxed = true) {
            every { userId } returns localUser.id
            every { state } returns clientState
        }
        val call = mockk<Call>(relaxed = true) {
            every { type } returns "default"
            every { id } returns "ring-timeout"
            every { cid } returns "default:ring-timeout"
            every { events } returns MutableSharedFlow<VideoEvent>()
        }
        val callState = CallState(client, call, localUser, scope)
        val response = call.toResponse(createdBy.toResponse())
        callState.updateFromResponse(
            response.copy(
                settings = response.settings.copy(
                    ring = response.settings.ring.copy(autoCancelTimeoutMs = autoCancelTimeoutMs),
                ),
            ),
        )
        ringingCall.value = call
        callState.updateRingingState()
        return callState
    }

    private fun rejectedBy(user: User, reason: String, createdBy: User): CallRejectedEvent {
        return CallRejectedEvent(
            callCid = "default:ring-timeout",
            createdAt = nowUtc,
            call = mockk<Call>(relaxed = true).toResponse(createdBy.toResponse()),
            user = user.toResponse(),
            type = "call.rejected",
            reason = reason,
        )
    }

    private fun ended(createdBy: User): CallEndedEvent {
        return CallEndedEvent(
            callCid = "default:ring-timeout",
            createdAt = nowUtc,
            call = mockk<Call>(relaxed = true).toResponse(createdBy.toResponse()),
            type = "call.ended",
        )
    }
}

/**
 * Returns its initial state from `currentRingingState`, then [RingingState.TimeoutNoAnswer].
 * That is the timer committing in the gap between the terminal check and a second read.
 */
private class TimeoutAfterSnapshotFlow(
    initial: RingingState,
) : MutableStateFlow<RingingState> {
    private val backing = MutableStateFlow(initial)
    val reads = mutableListOf<String>()
    var terminalReads: Int = 0
    var terminalValue: RingingState? = null

    override var value: RingingState
        get() {
            val caller = Throwable().stackTrace.firstOrNull { element ->
                element.className.startsWith("io.getstream.video.android.core.CallState")
            }
            reads += "${caller?.className?.substringAfterLast('.')}:${caller?.methodName}"
            val current = backing.value
            if (caller?.methodName == "currentRingingState") {
                if (terminalReads == 0) {
                    terminalValue = current
                }
                terminalReads++
                backing.value = RingingState.TimeoutNoAnswer
            }
            return current
        }
        set(newValue) {
            backing.value = newValue
        }

    override fun compareAndSet(expect: RingingState, update: RingingState): Boolean {
        return backing.compareAndSet(expect, update)
    }

    override val replayCache: List<RingingState>
        get() = backing.replayCache

    override val subscriptionCount: StateFlow<Int>
        get() = backing.subscriptionCount

    override suspend fun collect(collector: FlowCollector<RingingState>): Nothing {
        backing.collect(collector)
    }

    override suspend fun emit(value: RingingState) {
        backing.emit(value)
    }

    override fun tryEmit(value: RingingState): Boolean = backing.tryEmit(value)

    override fun resetReplayCache() {
        backing.resetReplayCache()
    }
}
