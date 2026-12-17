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

package io.getstream.video.android.tests

import io.getstream.android.video.api.generated.models.CallEndedEvent
import io.getstream.android.video.api.generated.models.CallRejectedEvent
import io.getstream.android.video.api.generated.models.CallRingEvent
import io.getstream.android.video.api.generated.models.VideoEvent
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.RingingState
import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.pages.CallDetailsPage
import io.getstream.video.android.robots.RingingPeer
import io.getstream.video.android.robots.assertCallStillActive
import io.getstream.video.android.robots.assertIncomingCallScreen
import io.getstream.video.android.robots.assertOutgoingCallScreen
import io.getstream.video.android.robots.assertThatCallIsEnded
import io.getstream.video.android.robots.leaveAllCallsQuietly
import io.getstream.video.android.robots.startOutgoingCall
import io.getstream.video.android.robots.waitForActiveCall
import io.getstream.video.android.robots.waitForLoggedInUser
import io.getstream.video.android.robots.waitForRingToEnd
import io.getstream.video.android.robots.waitForRingingCall
import io.getstream.video.android.robots.waitForRingingState
import io.getstream.video.android.robots.waitUntil
import io.getstream.video.android.uiautomator.seconds
import io.getstream.video.android.uiautomator.waitToAppear
import io.qameta.allure.kotlin.Allure.step
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Ignore
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Ringing scenarios driven end to end against the real coordinator, with the remote side played
 * by [RingingPeer] over REST. Unlike [RingingTests], these tests do not need the video buddy.
 *
 * Every test uses fresh users and call ids, and [tearDownRinging] ends every call it created, so
 * an interrupted test cannot ring the next one.
 */
class RingingScenariosTests : StreamTestCase() {

    companion object {
        /** Short ring timeout for the timeout tests, applied per call through settings_override. */
        private const val RING_TIMEOUT_MS = 10_000L

        /** How long an undisturbed call must stay undisturbed after a foreign ring ends. */
        private const val UNDISTURBED_WINDOW_MS = 5_000L
    }

    private lateinit var deviceUserId: String
    private val callOwners = mutableMapOf<String, RingingPeer>()
    private val events = CopyOnWriteArrayList<VideoEvent>()
    private val eventScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var eventCollection: Job? = null
    private val devicePeer: RingingPeer by lazy { RingingPeer.forUser(deviceUserId) }

    @Before
    fun setUpRinging() {
        deviceUserId = userRobot.waitForLoggedInUser()
        // Undispatched, so the collector is subscribed before the test sends its first ring.
        eventCollection = eventScope.launch(start = CoroutineStart.UNDISPATCHED) {
            StreamVideo.instance().events.collect { event ->
                if (event is CallRingEvent || event is CallRejectedEvent || event is CallEndedEvent) {
                    events.add(event)
                }
            }
        }
    }

    @After
    fun tearDownRinging() {
        eventCollection?.cancel()
        eventScope.cancel()
        userRobot.leaveAllCallsQuietly()
        callOwners.forEach { (callId, owner) -> owner.endCallQuietly(callId) }
    }

    // region Incoming

    @Test
    fun testIncomingRingCancelledByTheCallerDismissesTheIncomingCallScreen() {
        val caller = RingingPeer.create("e2e_caller")
        val callId = newCallId(owner = caller)
        lateinit var call: Call

        step("GIVEN a remote caller rings the user") {
            caller.ring(callId, listOf(deviceUserId))
        }
        step("THEN the user sees the incoming call") {
            userRobot.assertIncomingCallScreen(isDisplayed = true)
            call = userRobot.waitForRingingCall(callId)
            userRobot.waitForRingingState(call, "incoming") { it is RingingState.Incoming }
        }
        step("WHEN the caller cancels the ring") {
            caller.cancel(callId)
        }
        step("THEN the incoming call screen is dismissed") {
            userRobot
                .assertIncomingCallScreen(isDisplayed = false)
                .waitForRingToEnd(call)
        }
        step("AND the user is back on the call details screen") {
            CallDetailsPage.callIdInputField.waitToAppear(timeOutMillis = 30.seconds)
        }
    }

    @Test
    fun testDecliningAnIncomingRingRejectsItForTheCaller() {
        val caller = RingingPeer.create("e2e_caller")
        val callId = newCallId(owner = caller)
        lateinit var call: Call

        step("GIVEN a remote caller rings the user") {
            caller.ring(callId, listOf(deviceUserId))
            userRobot.assertIncomingCallScreen(isDisplayed = true)
            call = userRobot.waitForRingingCall(callId)
        }
        step("WHEN the user declines the incoming call") {
            userRobot.declineIncomingCall()
        }
        step("THEN the incoming call screen is dismissed") {
            userRobot
                .assertIncomingCallScreen(isDisplayed = false)
                .waitForRingToEnd(call)
        }
        step("AND the caller sees the ring rejected by the user") {
            waitForBackendReject(observer = caller, callId = callId, userId = deviceUserId)
            assertFalse(deviceUserId in caller.acceptedBy(callId))
        }
    }

    @Test
    fun testUnansweredIncomingRingTimesOutAndDismissesTheIncomingCallScreen() {
        val caller = RingingPeer.create("e2e_caller")
        val callId = newCallId(owner = caller)
        lateinit var call: Call

        step("GIVEN a remote caller rings the user with a short ring timeout") {
            caller.ring(callId, listOf(deviceUserId), ringTimeoutMs = RING_TIMEOUT_MS)
            userRobot.assertIncomingCallScreen(isDisplayed = true)
            call = userRobot.waitForRingingCall(callId)
        }
        step("WHEN nobody answers within the ring timeout") {
            // The wait below is the timeout itself: the ring is left alone until it expires.
        }
        step("THEN the incoming call screen is dismissed") {
            userRobot
                .waitForRingingState(
                    call,
                    RingingState.TimeoutNoAnswer,
                    timeOutMillis = RING_TIMEOUT_MS + 30.seconds,
                )
                .assertIncomingCallScreen(isDisplayed = false)
                .waitForRingToEnd(call, timeOutMillis = RING_TIMEOUT_MS + 30.seconds)
        }
        step("AND the caller sees the ring as not answered") {
            waitForBackendReject(observer = caller, callId = callId, userId = deviceUserId)
            assertFalse(deviceUserId in caller.acceptedBy(callId))
        }
    }

    /**
     * The re-ring starts a new session on a call id the device already accepted once. The fresh
     * Incoming state relies on the device having dropped its cached call when it left; resetting
     * a reused call's stale acceptedBy on a new session is what PR #1971 adds in CallState.
     *
     * The backend keeps a session open for about 30 seconds after its last participant leaves,
     * and a ring sent before then joins the old session, where the user already accepted, so it
     * is not delivered. The test waits for the session to end, as a real re-ring would follow.
     */
    @Test
    fun testReRingOfTheSameCallIdAfterThePreviousSessionEndedShowsAFreshIncomingCall() {
        val caller = RingingPeer.create("e2e_caller")
        val callId = newCallId(owner = caller)
        lateinit var firstSessionId: String

        step("GIVEN the user accepted and then left a ringing call") {
            caller.ring(callId, listOf(deviceUserId))
            userRobot.assertIncomingCallScreen(isDisplayed = true).acceptIncomingCall()
            val first = userRobot.waitForActiveCall(callId)
            firstSessionId = first.state.session.value?.id.orEmpty()
            assertTrue(deviceUserId in first.state.acceptedBy.value)
            userRobot.endCall().assertThatCallIsEnded()
        }
        step("AND the backend ended that session") {
            waitForBackend("the first session to end", timeOutMillis = 90.seconds) {
                caller.isSessionEnded(callId)
            }
        }
        lateinit var second: Call
        step("WHEN the caller rings the same call id again") {
            caller.ring(callId, listOf(deviceUserId))
        }
        step("THEN the user sees a fresh incoming call that is not accepted yet") {
            userRobot.assertIncomingCallScreen(isDisplayed = true)
            second = userRobot.waitForRingingCall(callId)
            userRobot.waitForRingingState(second, "incoming and not accepted") {
                it is RingingState.Incoming && !it.acceptedByMe
            }
            assertNotEquals("Session id", firstSessionId, caller.currentSessionId(callId))
            assertFalse(deviceUserId in second.state.acceptedBy.value)
        }
        step("AND the user can accept it again") {
            userRobot.acceptIncomingCall()
            userRobot.waitForActiveCall(callId)
            userRobot.endCall().assertThatCallIsEnded()
        }
    }

    /**
     * An ended call can be rung again with getOrCreate(ring = true): the backend starts a new
     * session and sends call.ring, but keeps the call's ended_at. CallState.updateRingingState
     * reads `hasRingingCall && endedAt != null` as RejectedByAll, so the device drops the ring
     * (Idle -> Incoming -> RejectedByAll within milliseconds; PR #1971 goes straight to
     * RejectedByAll) and keeps the dead call as ClientState.ringingCall. The ring endpoint refuses
     * the same re-ring ("call has already been ended"), so whether it should ring is open.
     */
    @Ignore(
        "AND-2156: suspected bug, needs a product decision — a re-ring of an ended call id is " +
            "delivered by the backend with ended_at still set, and CallState.updateRingingState " +
            "drops it as RejectedByAll while leaving the call as ClientState.ringingCall.",
    )
    @Test
    fun testReRingOfAnEndedCallShowsTheIncomingCall() {
        val caller = RingingPeer.create("e2e_caller")
        val callId = newCallId(owner = caller)

        step("GIVEN a remote caller rang the user and then ended the call") {
            caller.ring(callId, listOf(deviceUserId))
            userRobot.assertIncomingCallScreen(isDisplayed = true)
            val first = userRobot.waitForRingingCall(callId)
            caller.endCall(callId)
            userRobot
                .assertIncomingCallScreen(isDisplayed = false)
                .waitForRingToEnd(first)
        }
        step("WHEN the caller rings the same call id again") {
            caller.ring(callId, listOf(deviceUserId))
        }
        step("THEN the user sees the incoming call") {
            userRobot.assertIncomingCallScreen(isDisplayed = true)
            val second = userRobot.waitForRingingCall(callId)
            userRobot.waitForRingingState(second, "incoming") { it is RingingState.Incoming }
        }
    }

    @Test
    fun testIncomingGroupRingStaysIncomingWhenAnotherCalleeRejects() {
        val caller = RingingPeer.create("e2e_caller")
        val otherCallee = RingingPeer.create("e2e_callee")
        val callId = newCallId(owner = caller)
        lateinit var call: Call

        step("GIVEN a remote caller rings the user and another callee") {
            caller.ring(callId, listOf(deviceUserId, otherCallee.userId))
            userRobot.assertIncomingCallScreen(isDisplayed = true)
            call = userRobot.waitForRingingCall(callId)
        }
        step("WHEN the other callee rejects") {
            otherCallee.reject(callId)
            waitForDeviceReject(call, otherCallee.userId)
        }
        step("THEN the user still sees the incoming call") {
            assertTrue(call.state.ringingState.value is RingingState.Incoming)
            userRobot.assertIncomingCallScreen(isDisplayed = true)
        }
        step("AND the user can accept it") {
            userRobot.acceptIncomingCall()
            userRobot.waitForActiveCall(callId)
        }
    }

    // endregion

    // region Outgoing

    @Test
    fun testOutgoingRingAcceptedByTheCalleeJoinsTheCall() {
        assertOutgoingRingAcceptedByTheCalleeJoinsTheCall(joinAndRing = false)
    }

    @Test
    fun testJoinAndRingAcceptedByTheCalleeBecomesActive() {
        assertOutgoingRingAcceptedByTheCalleeJoinsTheCall(joinAndRing = true)
    }

    private fun assertOutgoingRingAcceptedByTheCalleeJoinsTheCall(joinAndRing: Boolean) {
        val callee = RingingPeer.create("e2e_callee")
        val callId = newCallId(owner = devicePeer)
        lateinit var call: Call

        step("GIVEN the user rings a callee (join and ring: $joinAndRing)") {
            userRobot.startOutgoingCall(callId, listOf(callee.userId), joinAndRing = joinAndRing)
            userRobot.assertOutgoingCallScreen(isDisplayed = true)
            call = userRobot.waitForRingingCall(callId)
            userRobot.waitForRingingState(call, "outgoing") {
                it is RingingState.Outgoing && !it.acceptedByCallee
            }
        }
        step("WHEN the callee accepts") {
            callee.accept(callId)
        }
        step("THEN the call becomes active for the user") {
            userRobot.waitForActiveCall(callId)
            userRobot.assertOutgoingCallScreen(isDisplayed = false)
            waitForBackend("the user to join", state = { callee.participants(callId) }) {
                deviceUserId in callee.participants(callId)
            }
        }
        step("WHEN the user ends the call") {
            userRobot.endCall()
        }
        step("THEN the call ends") {
            userRobot.assertThatCallIsEnded()
        }
    }

    @Test
    fun testOutgoingRingRejectedByTheCalleeDismissesTheOutgoingCallScreen() {
        val callee = RingingPeer.create("e2e_callee")
        val callId = newCallId(owner = devicePeer)
        lateinit var call: Call

        step("GIVEN the user rings a callee") {
            userRobot.startOutgoingCall(callId, listOf(callee.userId))
            userRobot.assertOutgoingCallScreen(isDisplayed = true)
            call = userRobot.waitForRingingCall(callId)
            userRobot.waitForRingingState(call, "outgoing") { it is RingingState.Outgoing }
        }
        step("WHEN the callee rejects") {
            callee.reject(callId)
        }
        step("THEN the ring is rejected by all and the outgoing call screen is dismissed") {
            userRobot.waitForRingingState(call, RingingState.RejectedByAll)
            userRobot
                .assertOutgoingCallScreen(isDisplayed = false)
                .waitForRingToEnd(call)
            assertEquals(null, StreamVideo.instance().state.activeCall.value)
        }
    }

    @Test
    fun testCancellingAnOutgoingRingCancelsItForTheCallee() {
        val callee = RingingPeer.create("e2e_callee")
        val callId = newCallId(owner = devicePeer)
        lateinit var call: Call

        step("GIVEN the user rings a callee") {
            userRobot.startOutgoingCall(callId, listOf(callee.userId))
            userRobot.assertOutgoingCallScreen(isDisplayed = true)
            call = userRobot.waitForRingingCall(callId)
            userRobot.waitForRingingState(call, "outgoing") { it is RingingState.Outgoing }
        }
        step("WHEN the user cancels the outgoing call before it is answered") {
            userRobot.declineOutgoingCall()
        }
        step("THEN the outgoing call screen is dismissed") {
            userRobot
                .assertOutgoingCallScreen(isDisplayed = false)
                .waitForRingToEnd(call)
        }
        step("AND the backend records the ring as cancelled by the caller") {
            waitForBackendReject(observer = callee, callId = callId, userId = deviceUserId)
            assertTrue(callee.acceptedBy(callId).isEmpty())
        }
    }

    @Test
    fun testUnansweredOutgoingRingIsCancelledAfterTheRingTimeout() {
        val callee = RingingPeer.create("e2e_callee")
        val callId = newCallId(owner = devicePeer)
        lateinit var call: Call

        step("GIVEN the user rings a callee with a short ring timeout") {
            // Created as the device user, so the app rings its own call with the short timeout.
            devicePeer.getOrCreateCall(
                callId,
                listOf(callee.userId),
                ring = false,
                ringTimeoutMs = RING_TIMEOUT_MS,
            )
            userRobot.startOutgoingCall(callId, listOf(callee.userId))
            userRobot.assertOutgoingCallScreen(isDisplayed = true)
            call = userRobot.waitForRingingCall(callId)
            userRobot.waitForRingingState(call, "outgoing") { it is RingingState.Outgoing }
        }
        step("WHEN nobody answers within the ring timeout") {
            // The wait below is the timeout itself: the ring is left alone until it expires.
        }
        step("THEN the ring is cancelled and the outgoing call screen is dismissed") {
            userRobot
                .waitForRingingState(
                    call,
                    RingingState.TimeoutNoAnswer,
                    timeOutMillis = RING_TIMEOUT_MS + 30.seconds,
                )
                .waitForRingToEnd(call, timeOutMillis = RING_TIMEOUT_MS + 30.seconds)
            userRobot.assertOutgoingCallScreen(isDisplayed = false)
            assertEquals(null, StreamVideo.instance().state.activeCall.value)
        }
        step("AND the backend records the ring as cancelled by the caller") {
            waitForBackendReject(observer = callee, callId = callId, userId = deviceUserId)
        }
    }

    @Test
    fun testOutgoingGroupRingStaysOutgoingWhenOneCalleeRejectsAndJoinsWhenAnotherAccepts() {
        val accepting = RingingPeer.create("e2e_callee")
        val rejecting = RingingPeer.create("e2e_callee")
        val callId = newCallId(owner = devicePeer)
        lateinit var call: Call

        step("GIVEN the user rings two callees") {
            userRobot.startOutgoingCall(callId, listOf(accepting.userId, rejecting.userId))
            userRobot.assertOutgoingCallScreen(isDisplayed = true)
            call = userRobot.waitForRingingCall(callId)
            userRobot.waitForRingingState(call, "outgoing") { it is RingingState.Outgoing }
        }
        step("WHEN one callee rejects") {
            rejecting.reject(callId)
            waitForDeviceReject(call, rejecting.userId)
        }
        step("THEN the call is still ringing the other callee") {
            assertTrue(
                "Ringing state ${call.state.ringingState.value}",
                call.state.ringingState.value is RingingState.Outgoing,
            )
            userRobot.assertOutgoingCallScreen(isDisplayed = true)
        }
        step("WHEN the other callee accepts") {
            accepting.accept(callId)
        }
        step("THEN the call becomes active for the user") {
            userRobot.waitForActiveCall(callId)
        }
    }

    @Test
    fun testOutgoingGroupRingIsRejectedByAllWhenEveryCalleeRejects() {
        val first = RingingPeer.create("e2e_callee")
        val second = RingingPeer.create("e2e_callee")
        val callId = newCallId(owner = devicePeer)
        lateinit var call: Call

        step("GIVEN the user rings two callees") {
            userRobot.startOutgoingCall(callId, listOf(first.userId, second.userId))
            userRobot.assertOutgoingCallScreen(isDisplayed = true)
            call = userRobot.waitForRingingCall(callId)
            userRobot.waitForRingingState(call, "outgoing") { it is RingingState.Outgoing }
        }
        step("WHEN both callees reject") {
            first.reject(callId)
            second.reject(callId)
        }
        step("THEN the ring is rejected by all and the outgoing call screen is dismissed") {
            userRobot.waitForRingingState(call, RingingState.RejectedByAll)
            userRobot
                .assertOutgoingCallScreen(isDisplayed = false)
                .waitForRingToEnd(call)
        }
    }

    @Test
    fun testOutgoingGroupRingStaysActiveWhenOneCalleeAcceptsAndAnotherRejects() {
        val accepting = RingingPeer.create("e2e_callee")
        val rejecting = RingingPeer.create("e2e_callee")
        val callId = newCallId(owner = devicePeer)
        lateinit var call: Call

        step("GIVEN the user rings two callees and one accepts") {
            userRobot.startOutgoingCall(callId, listOf(accepting.userId, rejecting.userId))
            userRobot.assertOutgoingCallScreen(isDisplayed = true)
            userRobot.waitForRingingState(userRobot.waitForRingingCall(callId), "outgoing") {
                it is RingingState.Outgoing
            }
            accepting.accept(callId)
            call = userRobot.waitForActiveCall(callId)
        }
        step("WHEN the other callee rejects") {
            rejecting.reject(callId)
            waitForDeviceReject(call, rejecting.userId)
        }
        step("THEN the call stays active") {
            assertCallUndisturbed(call)
        }
    }

    // endregion

    // region Overlapping rings

    @Test
    fun testRingForAnotherCallCancelledDuringAnActiveCallLeavesTheActiveCallUntouched() {
        assertForeignRingDuringAnActiveCallLeavesItUntouched(endForeignRing = RingingPeer::cancel)
    }

    @Test
    fun testRingForAnotherCallEndedDuringAnActiveCallLeavesTheActiveCallUntouched() {
        assertForeignRingDuringAnActiveCallLeavesItUntouched(endForeignRing = RingingPeer::endCall)
    }

    private fun assertForeignRingDuringAnActiveCallLeavesItUntouched(
        endForeignRing: (caller: RingingPeer, callId: String) -> Any,
    ) {
        val firstCaller = RingingPeer.create("e2e_caller")
        val secondCaller = RingingPeer.create("e2e_caller")
        val activeCallId = newCallId(owner = firstCaller)
        val foreignCallId = newCallId(owner = secondCaller)
        lateinit var active: Call

        step("GIVEN the user is in an active call") {
            firstCaller.ring(activeCallId, listOf(deviceUserId))
            userRobot.assertIncomingCallScreen(isDisplayed = true).acceptIncomingCall()
            active = userRobot.waitForActiveCall(activeCallId)
        }
        step("WHEN a ring for another call arrives") {
            secondCaller.ring(foreignCallId, listOf(deviceUserId))
            waitForEvent<CallRingEvent>(foreignCallId)
        }
        step("AND the other caller ends that ring") {
            endForeignRing(secondCaller, foreignCallId)
            waitForRingToSettle(foreignCallId)
        }
        step("THEN the active call is not disturbed") {
            assertCallUndisturbed(active)
            assertTrue(deviceUserId in firstCaller.participants(activeCallId))
        }
    }

    /**
     * With rejectCallWhenBusy off (the demo app default), ClientState.handleEvent(CallRingEvent)
     * makes the foreign call the ringing call, and ending that ring clears ringingCall. The
     * outgoing call is no longer the ringing call, so the callee's CallAcceptedEvent computes
     * hasRingingCall = false and CallState.updateRingingState moves it Outgoing -> Idle: the
     * caller never joins, and the outgoing screen stays up with no ring timer.
     */
    @Ignore(
        "AND-2155: SDK bug — a ring for another call that ends during an outgoing ring leaves " +
            "the outgoing call orphaned. CallRingEvent overwrites ClientState.ringingCall, and " +
            "the callee's accept then drives the outgoing call Outgoing -> Idle instead of " +
            "joining it.",
    )
    @Test
    fun testRingForAnotherCallCancelledDuringAnOutgoingRingKeepsTheOutgoingRing() {
        val callee = RingingPeer.create("e2e_callee")
        val foreignCaller = RingingPeer.create("e2e_caller")
        val outgoingCallId = newCallId(owner = devicePeer)
        val foreignCallId = newCallId(owner = foreignCaller)
        lateinit var outgoing: Call

        step("GIVEN the user is ringing a callee") {
            userRobot.startOutgoingCall(outgoingCallId, listOf(callee.userId))
            userRobot.assertOutgoingCallScreen(isDisplayed = true)
            outgoing = userRobot.waitForRingingCall(outgoingCallId)
            userRobot.waitForRingingState(outgoing, "outgoing") { it is RingingState.Outgoing }
        }
        step("WHEN a ring for another call arrives and its caller cancels it") {
            foreignCaller.ring(foreignCallId, listOf(deviceUserId))
            waitForEvent<CallRingEvent>(foreignCallId)
            foreignCaller.cancel(foreignCallId)
            waitForRingToSettle(foreignCallId)
        }
        step("THEN the user is still ringing the callee") {
            assertTrue(
                "Ringing state ${outgoing.state.ringingState.value}",
                outgoing.state.ringingState.value is RingingState.Outgoing,
            )
            userRobot.assertOutgoingCallScreen(isDisplayed = true)
        }
        step("WHEN the callee accepts") {
            callee.accept(outgoingCallId)
        }
        step("THEN the call becomes active for the user") {
            userRobot.waitForActiveCall(outgoingCallId)
        }
    }

    @Test
    fun testRingForAnotherCallCancelledDuringAnIncomingRingKeepsTheFirstIncomingRing() {
        val firstCaller = RingingPeer.create("e2e_caller")
        val secondCaller = RingingPeer.create("e2e_caller")
        val firstCallId = newCallId(owner = firstCaller)
        val secondCallId = newCallId(owner = secondCaller)
        lateinit var first: Call

        step("GIVEN the user sees an incoming call") {
            firstCaller.ring(firstCallId, listOf(deviceUserId))
            userRobot.assertIncomingCallScreen(isDisplayed = true)
            first = userRobot.waitForRingingCall(firstCallId)
            userRobot.waitForRingingState(first, "incoming") { it is RingingState.Incoming }
        }
        step("WHEN a ring for another call arrives and its caller cancels it") {
            secondCaller.ring(secondCallId, listOf(deviceUserId))
            waitForEvent<CallRingEvent>(secondCallId)
            secondCaller.cancel(secondCallId)
            waitForRingToSettle(secondCallId)
        }
        step("THEN the user still sees the first incoming call") {
            assertTrue(
                "Ringing state ${first.state.ringingState.value}",
                first.state.ringingState.value is RingingState.Incoming,
            )
            userRobot.assertIncomingCallScreen(isDisplayed = true)
        }
        step("AND the user can accept the first call") {
            userRobot.acceptIncomingCall()
            userRobot.waitForActiveCall(firstCallId)
        }
    }

    // endregion

    private fun newCallId(owner: RingingPeer): String {
        val callId = "e2e_ring_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        callOwners[callId] = owner
        return callId
    }

    private inline fun <reified T : VideoEvent> waitForEvent(callId: String) {
        waitForEvent("${T::class.simpleName} for $callId", callId) { it is T }
    }

    /** Waits until the device has processed the end of a ring for another call. */
    private fun waitForRingToSettle(callId: String) {
        waitForEvent("the end of the ring for $callId", callId) {
            it is CallRejectedEvent || it is CallEndedEvent
        }
        waitUntil("the ring for $callId to stop", 30.seconds) {
            StreamVideo.instance().state.ringingCall.value?.id != callId
        }
    }

    private fun waitForEvent(
        description: String,
        callId: String,
        matches: (VideoEvent) -> Boolean,
    ) {
        val cid = "${RingingPeer.CALL_TYPE}:$callId"
        waitUntil(description, 30.seconds, state = { events.map { it.getEventType() } }) {
            events.any { matches(it) && it.callCidOrNull() == cid }
        }
    }

    /** Waits until the device's copy of [call] has the reject of [userId]. */
    private fun waitForDeviceReject(call: Call, userId: String) {
        val rejectedBy = { call.state.rejectedBy.value }
        waitUntil("the reject of $userId to reach the device", 15.seconds, rejectedBy) {
            userId in rejectedBy()
        }
    }

    /** Waits until [observer] reads the reject of [userId] from the backend. */
    private fun waitForBackendReject(observer: RingingPeer, callId: String, userId: String) {
        val rejectedBy = { observer.rejectedBy(callId) }
        waitForBackend("${observer.userId} to see the reject of $userId", rejectedBy) {
            userId in rejectedBy()
        }
    }

    private fun waitForBackend(
        description: String,
        state: () -> Any? = { null },
        timeOutMillis: Long = 30.seconds,
        condition: () -> Boolean,
    ) {
        val interval = RingingPeer.BACKEND_POLL_INTERVAL_MS
        waitUntil(description, timeOutMillis, state, interval, condition)
    }

    /** Asserts [call] stays active, connected and on screen for [UNDISTURBED_WINDOW_MS]. */
    private fun assertCallUndisturbed(call: Call) {
        val deadline = System.currentTimeMillis() + UNDISTURBED_WINDOW_MS
        do {
            userRobot.assertCallStillActive(call)
            Thread.sleep(500)
        } while (System.currentTimeMillis() < deadline)
    }

    private fun VideoEvent.callCidOrNull(): String? = when (this) {
        is CallRingEvent -> callCid
        is CallRejectedEvent -> callCid
        is CallEndedEvent -> callCid
        else -> null
    }
}
