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

import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import io.getstream.video.android.pages.CallDetailsPage
import io.getstream.video.android.pages.CallPage
import io.getstream.video.android.pages.CallPage.ScreenShareConsent
import io.getstream.video.android.pages.CallPage.SettingsMenu
import io.getstream.video.android.pages.DirectCallPage
import io.getstream.video.android.pages.DirectCallPage.Companion.audioCallButton
import io.getstream.video.android.pages.DirectCallPage.Companion.videoCallButton
import io.getstream.video.android.pages.LobbyPage
import io.getstream.video.android.pages.LoginPage
import io.getstream.video.android.pages.RingPage
import io.getstream.video.android.uiautomator.defaultTimeout
import io.getstream.video.android.uiautomator.device
import io.getstream.video.android.uiautomator.findObject
import io.getstream.video.android.uiautomator.findObjects
import io.getstream.video.android.uiautomator.isDisplayed
import io.getstream.video.android.uiautomator.seconds
import io.getstream.video.android.uiautomator.typeText
import io.getstream.video.android.uiautomator.waitDisplayed
import io.getstream.video.android.uiautomator.waitToAppear
import io.getstream.video.android.uiautomator.waitToAppearAndClick

class UserRobot {

    // Common actions

    fun sleep(timeOutMillis: Long = defaultTimeout): UserRobot {
        io.getstream.video.android.uiautomator.sleep(timeOutMillis)
        return this
    }

    fun pressBack(): UserRobot {
        device.pressBack()
        return this
    }

    // LoginPage actions

    fun loginWithEmail(email: String): UserRobot {
        LoginPage.emailSignIn.waitToAppearAndClick()
        device.typeText(email) // using shell because UIAutomator does not see the input field
        LoginPage.loginButton.waitToAppearAndClick()
        return this
    }

    fun loginAsRandomUser(): UserRobot {
        LoginPage.randomUserSignInButton.waitToAppearAndClick()
        return this
    }

    // CallDetailsPage actions

    fun logout(): UserRobot {
        CallDetailsPage.wheelIcon.waitToAppearAndClick(timeOutMillis = 20.seconds)
        CallDetailsPage.signOutButton.waitToAppearAndClick()
        return this
    }

    fun directCall(audioOnly: Boolean, joinAndRing: Boolean = false): UserRobot {
        CallDetailsPage.wheelIcon.waitToAppearAndClick()
        CallDetailsPage.directCallButton.waitToAppearAndClick()
        DirectCallPage.joinAndRingCheckbox.waitToAppear().let { checkbox ->
            if (checkbox.isChecked != joinAndRing) {
                checkbox.click()
            }
        }
        DirectCallPage.participantName.waitToAppearAndClick()
        val callButton = if (audioOnly) audioCallButton else videoCallButton
        callButton.waitToAppearAndClick()
        return this
    }

    fun joinCall(
        callId: String? = null,
        camera: UserControls? = null,
        microphone: UserControls? = null,
    ): UserRobot {
        enterLobby(callId)
        if (camera != null) {
            camera(camera, hard = true)
        }
        if (microphone != null) {
            microphone(microphone, hard = true)
        }
        joinCallFromLobby()
        return this
    }

    fun enterLobby(callId: String? = null): UserRobot {
        if (callId != null) {
            CallDetailsPage.callIdInputField.waitToAppear().typeText(callId)
        }
        // The call details screen is the first screen after launch or login, so this wait
        // overlaps app startup on an emulator that is still settling. The 5s default was the
        // single most common nightly failure, so the window is deliberately wider.
        CallDetailsPage.joinCallButton.waitToAppearAndClick(timeOutMillis = 15.seconds)
        waitForLobbyToOpen()
        return this
    }

    fun getUsername(): String {
        CallDetailsPage.callIdInputField.waitToAppear()
        return CallDetailsPage.userName.findObject().text
    }

    // LobbyPage actions

    fun joinCallFromLobby(): UserRobot {
        LobbyPage.joinCallButton.waitToAppearAndClick()
        waitForCallToStart()
        return this
    }

    private fun waitForLobbyToOpen(): UserRobot {
        // Reached right after a login, so the lobby composes while the app is still starting
        // up. At the 5s default this failed about half the time locally on the re-enter tests.
        LobbyPage.closeButton.waitToAppear(timeOutMillis = 15.seconds)
        return this
    }

    // RingPage actions

    fun acceptIncomingCall(): UserRobot {
        RingPage.acceptCallButton.waitToAppearAndClick()
        return this
    }

    fun declineIncomingCall(): UserRobot {
        RingPage.declineCallButton.waitToAppearAndClick()
        return this
    }

    fun declineIncomingCallIfExists(): UserRobot {
        if (RingPage.declineCallButton.isDisplayed()) {
            RingPage.declineCallButton.waitToAppearAndClick()
        }
        return this
    }

    fun declineOutgoingCall(): UserRobot {
        return declineIncomingCall()
    }

    fun waitForIncomingCall(): UserRobot {
        // Ring delivery goes through the coordinator and the push or socket path before the
        // incoming screen renders, and 15s timed out on the nightlies.
        RingPage.acceptCallButton.waitToAppear(timeOutMillis = 30.seconds)
        return this
    }

    // CallPage actions

    fun camera(position: CameraPosition): UserRobot {
        CallPage.callInfoView.waitToAppear()
        val isFrontCamera = CallPage.cameraPositionToggleFront.findObjects().isNotEmpty()

        if (position == CameraPosition.BACK && isFrontCamera) {
            CallPage.cameraPositionToggleFront.waitToAppearAndClick()
        } else if (position == CameraPosition.FRONT && !isFrontCamera) {
            CallPage.cameraPositionToggleBack.waitToAppearAndClick()
        }

        return this
    }

    fun camera(
        action: UserControls,
        hard: Boolean = false, // When true, hard-toggles to ensure server state syncs properly
    ): UserRobot {
        val isEnabled = CallPage.cameraEnabledToggle.findObjects().isNotEmpty()

        when {
            hard -> when (action) {
                UserControls.ENABLE -> {
                    if (isEnabled) {
                        CallPage.cameraEnabledToggle.waitToAppearAndClick()
                        CallPage.cameraDisabledToggle.waitToAppearAndClick()
                    } else {
                        CallPage.cameraDisabledToggle.waitToAppearAndClick()
                    }
                }
                UserControls.DISABLE -> {
                    if (isEnabled) {
                        CallPage.cameraEnabledToggle.waitToAppearAndClick()
                    } else {
                        CallPage.cameraDisabledToggle.waitToAppearAndClick()
                        CallPage.cameraEnabledToggle.waitToAppearAndClick()
                    }
                }
            }
            action == UserControls.ENABLE && !isEnabled -> {
                CallPage.cameraDisabledToggle.waitToAppearAndClick()
            }
            action == UserControls.DISABLE && isEnabled -> {
                CallPage.cameraEnabledToggle.waitToAppearAndClick()
            }
        }

        return this
    }

    fun microphone(
        action: UserControls,
        hard: Boolean = false, // When true, hard-toggles to ensure server state syncs properly
    ): UserRobot {
        val isEnabled = CallPage.microphoneEnabledToggle.findObjects().isNotEmpty()

        when {
            hard -> when (action) {
                UserControls.ENABLE -> {
                    if (isEnabled) {
                        CallPage.microphoneEnabledToggle.waitToAppearAndClick()
                        CallPage.microphoneDisabledToggle.waitToAppearAndClick()
                    } else {
                        CallPage.microphoneDisabledToggle.waitToAppearAndClick()
                    }
                }
                UserControls.DISABLE -> {
                    if (isEnabled) {
                        CallPage.microphoneEnabledToggle.waitToAppearAndClick()
                    } else {
                        CallPage.microphoneDisabledToggle.waitToAppearAndClick()
                        CallPage.microphoneEnabledToggle.waitToAppearAndClick()
                    }
                }
            }
            action == UserControls.ENABLE && !isEnabled -> {
                CallPage.microphoneDisabledToggle.waitToAppearAndClick()
            }
            action == UserControls.DISABLE && isEnabled -> {
                CallPage.microphoneEnabledToggle.waitToAppearAndClick()
            }
        }

        return this
    }

    fun settings(action: UserControls): UserRobot {
        val isEnabled = CallPage.callSettingsOpenToggle.findObjects().isNotEmpty()

        if (action == UserControls.ENABLE && !isEnabled) {
            CallPage.callSettingsClosedToggle.waitToAppearAndClick()
            CallPage.callSettingsOpenToggle.waitToAppear()
        } else if (action == UserControls.DISABLE && isEnabled) {
            CallPage.callSettingsOpenToggle.waitToAppearAndClick()
        }

        return this
    }

    fun closedCaption(action: UserControls): UserRobot {
        settings(UserControls.ENABLE)

        val locator = when (action) {
            UserControls.ENABLE -> SettingsMenu.startClosedCaptionButton
            UserControls.DISABLE -> SettingsMenu.stopClosedCaptionButton
        }

        if (locator.waitDisplayed()) {
            locator.waitToAppearAndClick()
        }

        settings(UserControls.DISABLE)
        return this
    }

    fun transcription(action: UserControls): UserRobot {
        settings(UserControls.ENABLE)

        val locator = when (action) {
            UserControls.ENABLE -> SettingsMenu.startTranscriptionButton
            UserControls.DISABLE -> SettingsMenu.stopTranscriptionButton
        }

        if (locator.waitDisplayed()) {
            locator.waitToAppearAndClick()
        }

        settings(UserControls.DISABLE)
        return this
    }

    fun endCall(): UserRobot {
        CallPage.hangUpButton.waitToAppearAndClick()
        return this
    }

    fun raiseHand(): UserRobot {
        settings(UserControls.ENABLE)
        if (SettingsMenu.raiseHandButton.waitDisplayed()) {
            SettingsMenu.raiseHandButton.waitToAppearAndClick()
        } else {
            settings(UserControls.DISABLE)
        }
        return this
    }

    fun lowerHand(): UserRobot {
        settings(UserControls.ENABLE)
        if (SettingsMenu.lowerHandButton.waitDisplayed()) {
            SettingsMenu.lowerHandButton.waitToAppearAndClick()
        } else {
            settings(UserControls.DISABLE)
        }
        return this
    }

    fun switchNoiseCancellationToggle(): UserRobot {
        settings(UserControls.ENABLE)
        SettingsMenu.noiseCancellationButton.waitToAppearAndClick()
        settings(UserControls.DISABLE)
        return this
    }

    fun setBackground(background: Background): UserRobot {
        settings(UserControls.ENABLE)
        val locator: BySelector = when (background) {
            Background.DEFAULT -> SettingsMenu.defaultBackgroundDisabledToggle
            Background.IMAGE -> SettingsMenu.imageBackgroundDisabledToggle
            Background.BLUR -> SettingsMenu.blurBackgroundDisabledToggle
        }
        if (locator.waitDisplayed()) {
            locator.waitToAppearAndClick()
        } else {
            settings(UserControls.DISABLE)
        }
        return this
    }

    fun setView(mode: VideoView): UserRobot {
        CallPage.callViewButton.waitToAppearAndClick()
        // With many live video tiles the emulator UI is busy, and the opened menu can take
        // several seconds to land in the accessibility tree, so the items get a wide window.
        // 15s still timed out on the six-participant test, so the window is wider again.
        val timeOutMillis = 30.seconds
        when (mode) {
            VideoView.DYNAMIC -> CallPage.ViewMenu.dynamic.waitToAppearAndClick(timeOutMillis)
            VideoView.SPOTLIGHT -> CallPage.ViewMenu.spotlight.waitToAppearAndClick(timeOutMillis)
            VideoView.GRID -> CallPage.ViewMenu.grid.waitToAppearAndClick(timeOutMillis)
        }
        return this
    }

    fun moveCornerDraggableView(direction: Direction): UserRobot {
        CallPage.cornerDraggableView.waitToAppear().swipe(direction, 1.0f)
        return this
    }

    fun acceptCallRecording(): UserRobot {
        // The recording-consent dialog only appears once the backend composite recorder
        // emits call.recording_started. The buddy starts the recording within seconds, so
        // this wait is really the recorder's start-up latency: usually 10-20s, but 30s still
        // timed out four times in the nightlies. Callers with a recording window have to
        // outlive this wait, see testReconnectionDuringCallRecording.
        CallPage.RecordingButtons.accept.waitToAppearAndClick(timeOutMillis = 60.seconds)
        return this
    }

    fun declineCallRecording(): UserRobot {
        // See acceptCallRecording: the consent dialog is gated on the backend recorder
        // starting (call.recording_started).
        CallPage.RecordingButtons.leave.waitToAppearAndClick(timeOutMillis = 60.seconds)
        return this
    }

    fun startScreenSharing(): UserRobot {
        CallPage.screenShareDisabledToggle.waitToAppearAndClick(timeOutMillis = 15.seconds)
        acceptScreenShareConsent()
        CallPage.screenShareEnabledToggle.waitToAppear(timeOutMillis = 15.seconds)
        CallPage.hangUpButton.waitToAppear()
        return this
    }

    fun stopScreenSharing(): UserRobot {
        CallPage.screenShareEnabledToggle.waitToAppearAndClick()
        CallPage.screenShareDisabledToggle.waitToAppear(timeOutMillis = 15.seconds)
        CallPage.hangUpButton.waitToAppear()
        return this
    }

    /**
     * The system consent dialog differs by API level. API 34 shows "Start now".
     * API 35+ defaults to sharing one app and requires "Share entire screen",
     * then "Share screen".
     */
    private fun acceptScreenShareConsent(): UserRobot {
        val endTime = System.currentTimeMillis() + 15.seconds
        while (System.currentTimeMillis() < endTime) {
            val entireScreen = ScreenShareConsent.shareEntireScreen.isDisplayed()
            val oneApp = ScreenShareConsent.shareOneApp.isDisplayed()
            val shareScreen = ScreenShareConsent.shareScreen.isDisplayed()
            val startNow = ScreenShareConsent.startNow.isDisplayed()
            when {
                oneApp && entireScreen -> {
                    ScreenShareConsent.shareEntireScreen.waitToAppearAndClick()
                    sleep(500)
                }
                entireScreen && shareScreen -> {
                    ScreenShareConsent.shareScreen.waitToAppearAndClick()
                    return this
                }
                oneApp && ScreenShareConsent.next.isDisplayed() -> {
                    ScreenShareConsent.shareOneApp.waitToAppearAndClick()
                }
                startNow -> {
                    ScreenShareConsent.startNow.waitToAppearAndClick()
                    return this
                }
                else -> sleep(500)
            }
        }
        error("Screen share consent dialog did not appear")
    }

    fun waitForParticipantsOnCall(count: Int = 1, timeOutMillis: Long = 100.seconds): UserRobot {
        // Same badge and expected value; the assert makes a timeout fail here with a clear
        // message instead of letting a later assertion fail further from the cause.
        return assertParticipantsCountOnCall(count, timeOutMillis)
    }

    private fun waitForCallToStart(): UserRobot {
        // Joining goes through the call create/join round-trip plus the SFU connection,
        // which can exceed 15s on a loaded CI emulator, so the window is deliberately wide.
        CallPage.callInfoView.waitToAppear(timeOutMillis = 30.seconds)
        return this
    }
}

enum class UserControls {
    ENABLE, DISABLE
}

enum class CameraPosition {
    BACK, FRONT
}

enum class VideoView {
    DYNAMIC, SPOTLIGHT, GRID
}

enum class Background {
    DEFAULT, BLUR, IMAGE
}
