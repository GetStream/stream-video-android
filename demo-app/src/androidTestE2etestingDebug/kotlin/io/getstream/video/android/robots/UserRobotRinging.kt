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

package io.getstream.video.android.robots

import android.content.Intent
import io.getstream.android.core.api.model.connection.StreamConnectionState
import io.getstream.video.android.CallActivity
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.RealtimeConnection
import io.getstream.video.android.core.RingingState
import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.core.notifications.NotificationHandler
import io.getstream.video.android.model.StreamCallId
import io.getstream.video.android.pages.CallDetailsPage
import io.getstream.video.android.pages.CallPage
import io.getstream.video.android.pages.RingPage
import io.getstream.video.android.ui.common.StreamCallActivity
import io.getstream.video.android.ui.common.StreamCallActivityConfiguration
import io.getstream.video.android.uiautomator.appContext
import io.getstream.video.android.uiautomator.defaultTimeout
import io.getstream.video.android.uiautomator.isDisplayed
import io.getstream.video.android.uiautomator.seconds
import io.getstream.video.android.uiautomator.waitToAppear
import io.getstream.video.android.uiautomator.waitToDisappear
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail

private const val POLL_INTERVAL_MS = 250L

/**
 * Polls [condition] until it holds or [timeOutMillis] passes, then fails with [description] and
 * the last value of [state], so a timeout says what was observed instead of only what was not.
 *
 * Conditions that call the backend should pass [RingingPeer.BACKEND_POLL_INTERVAL_MS]: the
 * coordinator rate limits reads per user.
 */
public fun waitUntil(
    description: String,
    timeOutMillis: Long = defaultTimeout,
    state: () -> Any? = { null },
    pollIntervalMillis: Long = POLL_INTERVAL_MS,
    condition: () -> Boolean,
) {
    val deadline = System.currentTimeMillis() + timeOutMillis
    while (!condition()) {
        if (System.currentTimeMillis() > deadline) {
            fail(
                "Timed out after ${timeOutMillis}ms waiting for $description, last state: ${state()}",
            )
        }
        Thread.sleep(pollIntervalMillis)
    }
}

/** The SDK's ringing call, if it is the call with [callId]. */
public fun ringingCallOrNull(callId: String): Call? =
    StreamVideo.instanceOrNull()?.state?.ringingCall?.value?.takeIf { it.id == callId }

/** The SDK's active call, if it is the call with [callId]. */
public fun activeCallOrNull(callId: String): Call? =
    StreamVideo.instanceOrNull()?.state?.activeCall?.value?.takeIf { it.id == callId }

private fun describeClientState(): String {
    val state = StreamVideo.instanceOrNull()?.state ?: return "SDK not installed"
    val ringing = state.ringingCall.value
    val active = state.activeCall.value
    return "ringingCall=${ringing?.id}(${ringing?.state?.ringingState?.value}), " +
        "activeCall=${active?.id}(${active?.state?.ringingState?.value})"
}

/**
 * Waits for the call details screen and a connected SDK, and returns the id of the user the app
 * logged in with. Rings are delivered over the socket in the E2E build, so a ring sent before
 * the socket is connected would be lost.
 */
public fun UserRobot.waitForLoggedInUser(): String {
    CallDetailsPage.callIdInputField.waitToAppear(timeOutMillis = 30.seconds)
    waitUntil(
        description = "the SDK to connect",
        timeOutMillis = 30.seconds,
        state = { StreamVideo.instanceOrNull()?.state?.connection?.value },
    ) {
        StreamVideo.instanceOrNull()?.state?.connection?.value is StreamConnectionState.Connected
    }
    return StreamVideo.instance().userId
}

/**
 * Rings [memberIds] from the device the same way the direct call screen does, which in the E2E
 * build only offers the user the app first logged in with.
 */
public fun UserRobot.startOutgoingCall(
    callId: String,
    memberIds: List<String>,
    joinAndRing: Boolean = false,
): UserRobot {
    val intent = StreamCallActivity.callIntent(
        context = appContext,
        cid = StreamCallId(RingingPeer.CALL_TYPE, callId),
        members = memberIds,
        leaveWhenLastInCall = true,
        action = NotificationHandler.ACTION_OUTGOING_CALL,
        clazz = CallActivity::class.java,
        configuration = StreamCallActivityConfiguration(closeScreenOnCallEnded = true),
        joinAndRing = joinAndRing,
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    appContext.startActivity(intent)
    return this
}

/** Waits until the call with [callId] is the SDK's ringing call, and returns it. */
public fun UserRobot.waitForRingingCall(callId: String, timeOutMillis: Long = 30.seconds): Call {
    var call: Call? = null
    waitUntil("call $callId to ring", timeOutMillis, ::describeClientState) {
        call = ringingCallOrNull(callId)
        call != null
    }
    return call!!
}

public fun UserRobot.waitForRingingState(
    call: Call,
    description: String,
    timeOutMillis: Long = 30.seconds,
    predicate: (RingingState) -> Boolean,
): UserRobot {
    waitUntil(
        description = "call ${call.id} to be $description",
        timeOutMillis = timeOutMillis,
        state = { "ringingState=${call.state.ringingState.value}, ${describeClientState()}" },
    ) {
        predicate(call.state.ringingState.value)
    }
    return this
}

public fun UserRobot.waitForRingingState(
    call: Call,
    expected: RingingState,
    timeOutMillis: Long = 30.seconds,
): UserRobot = waitForRingingState(call, "$expected", timeOutMillis) { it == expected }

private val ringEndedStates = setOf(
    RingingState.RejectedByAll,
    RingingState.TimeoutNoAnswer,
    RingingState.Idle,
)

/** Waits until a ringing call has ended and no longer counts as ringing. */
public fun UserRobot.waitForRingToEnd(call: Call, timeOutMillis: Long = 30.seconds): UserRobot {
    waitForRingingState(call, "one of $ringEndedStates", timeOutMillis) { it in ringEndedStates }
    waitUntil("call ${call.id} to stop ringing", timeOutMillis, ::describeClientState) {
        ringingCallOrNull(call.id) == null
    }
    return this
}

/** Waits until the call with [callId] is active in the SDK and the call screen shows it. */
public fun UserRobot.waitForActiveCall(callId: String, timeOutMillis: Long = 30.seconds): Call {
    var call: Call? = null
    waitUntil("call $callId to become active", timeOutMillis, ::describeClientState) {
        call = activeCallOrNull(callId)
        call?.state?.ringingState?.value == RingingState.Active
    }
    assertTrue("Hang up button", CallPage.hangUpButton.waitToAppear(timeOutMillis).isDisplayed())
    return call!!
}

/** Asserts that [call] is still the active, connected call and its screen is still shown. */
public fun UserRobot.assertCallStillActive(call: Call): UserRobot {
    assertEquals(
        "Active call, ${describeClientState()}",
        call.id,
        StreamVideo.instance().state.activeCall.value?.id,
    )
    assertEquals(RingingState.Active, call.state.ringingState.value)
    assertEquals(RealtimeConnection.Connected, call.state.connection.value)
    assertTrue("Hang up button", CallPage.hangUpButton.isDisplayed())
    return this
}

public fun UserRobot.assertIncomingCallScreen(isDisplayed: Boolean): UserRobot {
    if (isDisplayed) {
        assertTrue(
            "Accept call button",
            RingPage.acceptCallButton.waitToAppear(30.seconds).isDisplayed(),
        )
        assertTrue("Incoming call label", RingPage.incomingCallLabel.isDisplayed())
    } else {
        assertFalse(
            "Accept call button",
            RingPage.acceptCallButton.waitToDisappear(30.seconds).isDisplayed(),
        )
    }
    return this
}

public fun UserRobot.assertOutgoingCallScreen(isDisplayed: Boolean): UserRobot {
    if (isDisplayed) {
        assertTrue(
            "Outgoing call label",
            RingPage.outgoingCallLabel.waitToAppear(30.seconds).isDisplayed(),
        )
    } else {
        assertFalse(
            "Outgoing call label",
            RingPage.outgoingCallLabel.waitToDisappear(30.seconds).isDisplayed(),
        )
    }
    return this
}

/** Leaves every call the SDK still holds, so a failed test cannot leave the app in a call. */
public fun UserRobot.leaveAllCallsQuietly(): UserRobot {
    runCatching {
        val state = StreamVideo.instanceOrNull()?.state ?: return@runCatching
        listOfNotNull(state.activeCall.value, state.ringingCall.value).distinct().forEach { call ->
            runCatching {
                runBlocking { withTimeoutOrNull(5.seconds) { call.reject() } }
                call.leave()
            }
        }
    }
    return this
}
