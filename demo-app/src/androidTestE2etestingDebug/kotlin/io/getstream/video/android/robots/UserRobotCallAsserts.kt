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

import android.app.Notification
import android.app.NotificationManager
import androidx.test.uiautomator.BySelector
import io.getstream.video.android.pages.CallPage
import io.getstream.video.android.pages.CallPage.SettingsMenu
import io.getstream.video.android.pages.RingPage
import io.getstream.video.android.robots.UserControls.DISABLE
import io.getstream.video.android.robots.UserControls.ENABLE
import io.getstream.video.android.uiautomator.appContext
import io.getstream.video.android.uiautomator.defaultTimeout
import io.getstream.video.android.uiautomator.device
import io.getstream.video.android.uiautomator.findObject
import io.getstream.video.android.uiautomator.findObjects
import io.getstream.video.android.uiautomator.isDisplayed
import io.getstream.video.android.uiautomator.retryOnStaleObjectException
import io.getstream.video.android.uiautomator.seconds
import io.getstream.video.android.uiautomator.wait
import io.getstream.video.android.uiautomator.waitDisplayed
import io.getstream.video.android.uiautomator.waitForCount
import io.getstream.video.android.uiautomator.waitForText
import io.getstream.video.android.uiautomator.waitToAppear
import io.getstream.video.android.uiautomator.waitToDisappear
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue

fun UserRobot.assertVideoCallControls(microphone: Boolean, camera: Boolean): UserRobot {
    device.retryOnStaleObjectException {
        assertTrue(CallPage.callSettingsClosedToggle.waitToAppear().isDisplayed())
    }
    assertTrue(CallPage.hangUpButton.isDisplayed())
    assertTrue(CallPage.chatButton.isDisplayed())
    assertTrue(CallPage.connectionQualityIndicator.waitToAppear().isDisplayed())
    assertUserFrontCamera(isEnabled = true)
    assertUserMicrophone(isEnabled = microphone)
    assertUserCamera(isEnabled = camera)
    return this
}

fun UserRobot.assertAudioCallControls(microphone: Boolean): UserRobot {
    assertTrue(CallPage.hangUpButton.waitToAppear().isDisplayed())
    assertTrue(CallPage.AudioCall.durationLabel.waitToAppear().isDisplayed())
    assertTrue(CallPage.AudioCall.participantName.isDisplayed())
    assertTrue(CallPage.AudioCall.participantAvatar.isDisplayed())
    assertUserMicrophone(isEnabled = microphone, videoCall = false)
    assertFalse(CallPage.chatButton.isDisplayed())
    assertFalse(CallPage.connectionQualityIndicator.isDisplayed())
    assertFalse(CallPage.cameraEnabledToggle.isDisplayed())
    assertFalse(CallPage.cameraDisabledToggle.isDisplayed())
    return this
}

fun UserRobot.assertThatCallIsEnded(): UserRobot {
    assertFalse(CallPage.hangUpButton.waitToDisappear().isDisplayed())
    return this
}

fun UserRobot.assertUserMicrophone(isEnabled: Boolean, videoCall: Boolean = true): UserRobot {
    // The participant view icon updates slightly after the control toggle, so both
    // checks poll instead of asserting the icon at the instant the toggle appears.
    if (isEnabled) {
        assertTrue("Microphone enabled toggle", CallPage.microphoneEnabledToggle.waitDisplayed())
        if (videoCall) {
            assertTrue(
                "Participant microphone enabled icon",
                CallPage.ParticipantView.microphoneEnabledIcon.waitDisplayed(),
            )
        }
    } else {
        assertTrue("Microphone disabled toggle", CallPage.microphoneDisabledToggle.waitDisplayed())
        if (videoCall) {
            assertTrue(
                "Participant microphone disabled icon",
                CallPage.ParticipantView.microphoneDisabledIcon.waitDisplayed(),
            )
        }
    }
    return this
}

fun UserRobot.assertUserCamera(isEnabled: Boolean): UserRobot {
    if (isEnabled) {
        assertTrue(CallPage.cameraEnabledToggle.waitToAppear().isDisplayed())
    } else {
        assertTrue(CallPage.cameraDisabledToggle.waitToAppear().isDisplayed())
    }
    return this
}

fun UserRobot.assertUserFrontCamera(isEnabled: Boolean): UserRobot {
    if (isEnabled) {
        assertTrue(CallPage.cameraPositionToggleFront.waitToAppear().isDisplayed())
    } else {
        assertTrue(CallPage.cameraPositionToggleBack.waitToDisappear().isDisplayed())
    }
    return this
}

fun UserRobot.assertHand(isRaised: Boolean): UserRobot {
    if (isRaised) {
        assertTrue(CallPage.raisedHand.waitToAppear().isDisplayed())
    } else {
        assertTrue(CallPage.raisedHand.waitToDisappear().isDisplayed())
    }
    return this
}

fun UserRobot.assertBackground(background: Background, isEnabled: Boolean): UserRobot {
    settings(ENABLE)
    val locator = when (background) {
        Background.DEFAULT -> SettingsMenu.defaultBackgroundEnabledToggle
        Background.IMAGE -> SettingsMenu.imageBackgroundEnabledToggle
        Background.BLUR -> SettingsMenu.blurBackgroundEnabledToggle
    }
    // The menu items land in the accessibility tree a moment after the sheet opens, so an
    // instant count right after settings(ENABLE) can read 0 for a toggle that is there.
    val toggles = if (isEnabled) locator.wait().findObjects() else locator.waitToDisappear().findObjects()
    assertEquals(if (isEnabled) 1 else 0, toggles.size)
    return this
}

fun UserRobot.assertTranscription(isEnabled: Boolean): UserRobot {
    settings(ENABLE)
    val locator = if (isEnabled) SettingsMenu.stopTranscriptionButton else SettingsMenu.startTranscriptionButton
    assertEquals(1, locator.waitForCount(1).size)
    settings(DISABLE)
    return this
}

fun UserRobot.assertClosedCaption(isEnabled: Boolean): UserRobot {
    settings(ENABLE)
    val locator = if (isEnabled) SettingsMenu.stopClosedCaptionButton else SettingsMenu.startClosedCaptionButton
    assertEquals(1, locator.waitForCount(1).size)
    settings(DISABLE)
    return this
}

fun UserRobot.assertParticipantsCountOnCall(
    count: Int,
    timeOutMillis: Long = defaultTimeout,
): UserRobot {
    val user = 1
    val participants = (user + count).toString()
    val actualCount = CallPage.participantsCountBadge.waitForText(
        expectedText = participants,
        timeOutMillis = timeOutMillis,
    )
    assertEquals(participants, actualCount)
    return this
}

fun UserRobot.assertParticipantMicrophone(isEnabled: Boolean): UserRobot {
    if (isEnabled) {
        assertTrue(CallPage.ParticipantView.microphoneEnabledIcon.waitToAppear().isDisplayed())
    } else {
        assertTrue(CallPage.ParticipantView.microphoneDisabledIcon.waitToAppear().isDisplayed())
    }
    return this
}

fun UserRobot.assertMediaTracks(count: Int, view: VideoView): UserRobot {
    val locator = CallPage.ParticipantView.videoViewWithMediaTrack
    return assertViews(count, view, locator)
}

fun UserRobot.assertParticipantsViews(count: Int, view: VideoView): UserRobot {
    val locator = CallPage.ParticipantView.videoView
    return assertViews(count, view, locator)
}

private fun UserRobot.assertViews(count: Int, view: VideoView, locator: BySelector): UserRobot {
    if (count > 0) {
        val expectedCount = when {
            count > 6 && view == VideoView.GRID -> 6
            count > 4 && view == VideoView.SPOTLIGHT -> 4
            else -> count
        }
        val viewsCount = locator.waitForCount(expectedCount).size
        assertEquals(expectedCount, viewsCount)
    } else {
        assertEquals(count, locator.waitToDisappear().findObjects().size)
    }
    return this
}

fun UserRobot.assertConnectionQualityIndicator(): UserRobot {
    assertTrue(CallPage.ParticipantView.networkQualityIndicator.waitToAppear().isDisplayed())
    return this
}

fun UserRobot.assertRecordingView(isDisplayed: Boolean): UserRobot {
    val label = "Recording"
    if (isDisplayed) {
        // The backend composite recorder can take 20-30s to actually start and emit
        // call.recording_started, so the icon needs a longer window than the 5s default.
        // waitDisplayed also absorbs stale reads: the node returned by waitToAppear could
        // go stale before isDisplayed() and leak a StaleObjectException.
        assertTrue(
            "Recording icon",
            CallPage.recordingIcon.waitDisplayed(timeOutMillis = 30.seconds),
        )
        // After a network drop the label can briefly read "Reconnecting.." before it settles
        // back to "Recording", so poll instead of asserting on the first read.
        val callInfoText = CallPage.callInfoView.waitForText(
            expectedText = label,
            timeOutMillis = 15.seconds,
        )
        assertEquals(label, callInfoText)
    } else {
        // The buddy records for ~60s, so the icon stays visible until the backend emits
        // call.recording_stopped. waitToDisappear returns as soon as the icon is gone, so
        // this longer timeout is only fully spent if the recording is still running.
        assertFalse(
            CallPage.recordingIcon.waitToDisappear(timeOutMillis = 70.seconds).isDisplayed(),
        )
        assertNotEquals(label, CallPage.callInfoView.findObject().text)
    }
    return this
}

fun UserRobot.assertCallDurationView(isDisplayed: Boolean): UserRobot {
    val callDurationViewText = CallPage.callInfoView.waitToAppear().text
    assertEquals(isDisplayed, Regex("\\d+s").containsMatchIn(callDurationViewText))
    return this
}

fun UserRobot.assertLocalScreenShareService(running: Boolean): UserRobot {
    val endTime = System.currentTimeMillis() + 15.seconds
    var lastDump = ""
    while (System.currentTimeMillis() < endTime) {
        lastDump = device.executeShellCommand(
            "dumpsys activity services StreamScreenShareService",
        )
        if (isMediaProjectionForeground(lastDump) == running) return this
        io.getstream.video.android.uiautomator.sleep(500)
    }
    assertEquals(lastDump, running, isMediaProjectionForeground(lastDump))
    return this
}

private fun isMediaProjectionForeground(dump: String): Boolean {
    if (!dump.contains("StreamScreenShareService")) return false
    if (!dump.contains("isForeground=true")) return false
    // API 34 prints types=00000020. Newer releases print types=0x00000020.
    return dump.contains("00000020") ||
        dump.contains("mediaProjection", ignoreCase = true) ||
        dump.contains("foregroundServiceType=32")
}

fun UserRobot.assertParticipantScreenSharingView(isDisplayed: Boolean): UserRobot {
    val screenSharingView = CallPage.ParticipantView.screenSharingView
    if (isDisplayed) {
        assertTrue(screenSharingView.waitToAppear(timeOutMillis = 15.seconds).isDisplayed())
        assertTrue(CallPage.ParticipantView.screenSharingLabel.waitToAppear().isDisplayed())
    } else {
        assertFalse(screenSharingView.waitToDisappear(timeOutMillis = 10.seconds).isDisplayed())
        assertFalse(CallPage.ParticipantView.screenSharingLabel.waitToDisappear().isDisplayed())
    }
    return this
}

fun UserRobot.assertGridView(participants: Int): UserRobot {
    if (participants >= 3) {
        assertFalse(CallPage.cornerDraggableView.waitToDisappear().isDisplayed())
    } else {
        assertTrue(CallPage.cornerDraggableView.waitToAppear().isDisplayed())
    }
    assertTrue(CallPage.ParticipantView.gridView.waitToAppear().isDisplayed())
    return this
}

fun UserRobot.assertSpotlightView(): UserRobot {
    assertTrue(CallPage.ParticipantView.spotlightView.waitToAppear().isDisplayed())
    assertFalse(CallPage.cornerDraggableView.waitToDisappear().isDisplayed())
    return this
}

fun UserRobot.assertIncomingCall(isDisplayed: Boolean): UserRobot {
    if (isDisplayed) {
        // Often the first wait after the participant rings, so it carries the whole ring
        // delivery latency. Same budget as waitForIncomingCall.
        assertTrue(
            "Accept call button",
            RingPage.acceptCallButton.waitToAppear(timeOutMillis = 30.seconds).isDisplayed(),
        )
        assertTrue("Decline call button", RingPage.declineCallButton.isDisplayed())
        assertTrue("Call label", RingPage.incomingCallLabel.isDisplayed())
        assertTrue("Avatar", RingPage.callParticipantAvatar.isDisplayed())
    } else {
        assertFalse("Accept call button", RingPage.acceptCallButton.waitToDisappear().isDisplayed())
    }
    return this
}

fun UserRobot.assertOutgoingCall(audioOnly: Boolean = true, isDisplayed: Boolean): UserRobot {
    if (isDisplayed) {
        // The outgoing ringing screen only renders after the call create/ring network
        // round-trip completes, which can exceed 20s on the slower CI emulators (API 28).
        assertTrue(
            "Decline call button",
            RingPage.declineCallButton.waitToAppear(timeOutMillis = 30.seconds).isDisplayed(),
        )
        // The control toggles reflect async call state (the microphone can still show the
        // muted state right after the screen renders), so poll instead of instant asserts.
        assertTrue("Call label", RingPage.outgoingCallLabel.waitDisplayed())
        assertTrue("Avatar", RingPage.callParticipantAvatar.waitDisplayed())
        assertTrue(
            "Microphone",
            RingPage.microphoneEnabledToggle.waitDisplayed() ||
                RingPage.microphoneDisabledToggle.waitDisplayed(),
        )
        if (audioOnly) {
            assertFalse("Camera enabled toggle", RingPage.cameraEnabledToggle.isDisplayed())
            assertFalse("Camera disabled toggle", RingPage.cameraDisabledToggle.isDisplayed())
        } else {
            assertTrue(
                "Camera",
                RingPage.cameraEnabledToggle.waitDisplayed() ||
                    RingPage.cameraDisabledToggle.waitDisplayed(),
            )
        }
    } else {
        assertFalse(
            "Decline call button",
            RingPage.declineCallButton.waitToDisappear().isDisplayed(),
        )
    }
    return this
}

/**
 * Asserts the presence of the outgoing call notification, which the outgoing call foreground
 * service posts with the "Calling..." title (on the ongoing calls channel, see
 * getSimpleOngoingCallNotification). The instrumentation runs inside the app process, so the
 * check reads NotificationManager.activeNotifications directly instead of matching text in
 * the notification shade, where the outgoing screen shows the same "Calling..." text.
 * The service start and stop are asynchronous, so both directions poll.
 */
fun UserRobot.assertOutgoingCallNotification(isDisplayed: Boolean): UserRobot {
    val title = appContext.getString(
        io.getstream.video.android.core.R.string.stream_video_outgoing_call_notification_title,
    )
    val notificationManager = appContext.getSystemService(NotificationManager::class.java)
    fun displayed() = notificationManager.activeNotifications.any {
        it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == title
    }
    val endTime = System.currentTimeMillis() + defaultTimeout
    while (displayed() != isDisplayed && System.currentTimeMillis() < endTime) {
        Thread.sleep(250)
    }
    assertEquals("Outgoing call notification displayed", isDisplayed, displayed())
    return this
}

fun UserRobot.assertConnectingView(): UserRobot {
    assertEquals("Connecting...", RingPage.callProgressBar.waitToAppear().text)
    // Connecting covers the same call join round-trip as waitForCallToStart, which can
    // exceed 10s on a loaded CI emulator, so both use the same 30s window.
    assertFalse(
        "Connecting screen should disappear",
        RingPage.callProgressBar.waitToDisappear(timeOutMillis = 30.seconds).isDisplayed(),
    )
    return this
}
