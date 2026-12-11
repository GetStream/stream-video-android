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

package io.getstream.video.android.core.notifications.internal.telecom

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.telecom.DisconnectCause
import android.util.Log
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallsManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.getstream.video.android.core.IntegrationTestBase
import io.getstream.video.android.core.audio.StreamAudioDevice
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.InteractionSource
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.JetpackTelecomRepository
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCall
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCallAction
import io.getstream.video.android.model.StreamCallId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * End-to-end device verification for AND-2192 on Android 12+ with `BLUETOOTH_CONNECT` revoked:
 * 1. Incoming Telecom-managed call: Telecom is the sole route owner, BT headset is listed and
 *    selected without `BLUETOOTH_CONNECT`, and toggling speaker ON -> OFF returns to BT.
 * 2. Non-Telecom call: `AudioSwitch` (with the communication-device fallback) lists and routes
 *    the BT headset without `BLUETOOTH_CONNECT`, and toggling speaker ON -> OFF returns to BT.
 */
@RunWith(AndroidJUnit4::class)
internal class SdkBluetoothRoutingWithoutPermissionDeviceTest :
    IntegrationTestBase(connectCoordinatorWS = false) {

    private companion object {
        const val TAG = "SdkBtNoPermTest"
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        println("$TAG $msg")
    }

    @Before
    fun verifyPermissionDenied() {
        assumeTrue("Requires Android 12+", Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        val granted = context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        log(
            "sdk=${Build.VERSION.SDK_INT} targetSdk=${context.applicationInfo.targetSdkVersion} btConnectGranted=$granted",
        )
        assumeTrue("Revoke BLUETOOTH_CONNECT with adb before running this test", !granted)
    }

    @Test
    fun telecomCallListsAndSwitchesBluetoothWithoutPermission() = runBlocking {
        val callId = StreamCallId("audio_call", UUID.randomUUID().toString())
        val call = client.call(callId.type, callId.id)
        val callsManager = CallsManager(context)
        callsManager.registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE)
        val repo = JetpackTelecomRepository(
            callsManager = callsManager,
            callId = callId,
            incomingCallTelecomAction = IncomingCallTelecomAction(client),
        )

        val registerJob = launch(Dispatchers.Default) {
            repo.registerCall(
                displayName = "Incoming BT Test",
                address = Uri.parse("stream:${callId.id}"),
                isIncoming = true,
                isVideoCall = false,
            )
        }

        try {
            val registered = withTimeout(15_000) {
                repo.currentCall.first { it is TelecomCall.Registered } as TelecomCall.Registered
            }
            // Answer the incoming ringing call before MicrophoneManager.setup(), reproducing
            // the incoming-call timing where HFP audio is already active.
            registered.processAction(TelecomCallAction.Answer(isAudioCall = true))

            val withBtEndpoint = withTimeout(15_000) {
                repo.currentCall.first {
                    it is TelecomCall.Registered &&
                        it.availableCallEndpoints.any { ep -> ep.type == CallEndpointCompat.TYPE_BLUETOOTH }
                } as TelecomCall.Registered
            }
            log(
                "telecom before setup: endpoints=${withBtEndpoint.availableCallEndpoints.map { "${it.name}(${it.type})" }} " +
                    "current=${withBtEndpoint.currentCallEndpoint?.name}",
            )

            call.state.jetpackTelecomRepository = repo
            call.mediaManager.microphone.setup()

            val devices = withTimeout(10_000) {
                call.mediaManager.microphone.devices.first { list ->
                    list.any { it is StreamAudioDevice.BluetoothHeadset }
                }
            }
            log("SDK devices (Telecom): ${devices.map { "${it::class.simpleName}(${it.name})" }}")
            assertTrue(
                "BluetoothHeadset should be prioritized first, got $devices",
                devices.first() is StreamAudioDevice.BluetoothHeadset,
            )

            // Ensure BT is selected initially (some OEMs start earpiece briefly before routing BT).
            val btDevice = devices.filterIsInstance<StreamAudioDevice.BluetoothHeadset>().first()
            if (call.mediaManager.microphone.selectedDevice.value !is StreamAudioDevice.BluetoothHeadset) {
                call.mediaManager.microphone.select(btDevice)
            }
            withTimeout(10_000) {
                repo.currentCall.first {
                    it is TelecomCall.Registered &&
                        it.currentCallEndpoint?.type == CallEndpointCompat.TYPE_BLUETOOTH
                }
            }
            log(
                "Telecom routed to BT: selected=${call.mediaManager.microphone.selectedDevice.value}",
            )

            // Toggle Speaker ON -> must switch Telecom endpoint to SPEAKER.
            call.mediaManager.speaker.setEnabled(true)
            withTimeout(10_000) {
                repo.currentCall.first {
                    it is TelecomCall.Registered &&
                        it.currentCallEndpoint?.type == CallEndpointCompat.TYPE_SPEAKER
                }
            }
            withTimeout(10_000) {
                call.mediaManager.microphone.selectedDevice.first {
                    it is StreamAudioDevice.Speakerphone
                }
            }
            log(
                "Speaker ON -> Telecom current=${(repo.currentCall.value as? TelecomCall.Registered)?.currentCallEndpoint?.name} sdkSelected=${call.mediaManager.microphone.selectedDevice.value}",
            )

            // Let HFP SCO teardown complete after switching to SPEAKER before immediately
            // requesting Bluetooth again, avoiding Telecom endpoint-switch rejection during
            // BluetoothRouteManager's disconnect transition.
            delay(1_000)

            // Toggle Speaker OFF -> must return to BluetoothHeadset, NOT Earpiece.
            call.mediaManager.speaker.setEnabled(false)
            withTimeout(10_000) {
                repo.currentCall.first {
                    it is TelecomCall.Registered &&
                        it.currentCallEndpoint?.type == CallEndpointCompat.TYPE_BLUETOOTH
                }
            }
            withTimeout(10_000) {
                call.mediaManager.microphone.selectedDevice.first {
                    it is StreamAudioDevice.BluetoothHeadset
                }
            }
            log(
                "Speaker OFF -> Telecom current=${(repo.currentCall.value as? TelecomCall.Registered)?.currentCallEndpoint?.name} sdkSelected=${call.mediaManager.microphone.selectedDevice.value}",
            )
            log("RESULT_TELECOM PASS")
        } finally {
            call.mediaManager.microphone.cleanup()
            (repo.currentCall.value as? TelecomCall.Registered)?.processAction(
                TelecomCallAction.Disconnect(
                    cause = DisconnectCause(DisconnectCause.LOCAL),
                    source = InteractionSource.PHONE,
                ),
            )
            delay(500)
            registerJob.cancel()
        }
    }

    @Test
    fun nonTelecomCallListsAndSwitchesBluetoothWithoutPermission() = runBlocking {
        val callId = StreamCallId("livestream", UUID.randomUUID().toString())
        val call = client.call(callId.type, callId.id)
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        assumeTrue(
            "No Telecom repo should be attached",
            call.state.jetpackTelecomRepository == null,
        )

        try {
            call.mediaManager.microphone.setup()

            val devices = withTimeout(10_000) {
                call.mediaManager.microphone.devices.first { list ->
                    list.any { it is StreamAudioDevice.BluetoothHeadset }
                }
            }
            log(
                "SDK devices (non-Telecom): ${devices.map { "${it::class.simpleName}(${it.name})" }}",
            )

            val btDevice = devices.filterIsInstance<StreamAudioDevice.BluetoothHeadset>().first()
            call.mediaManager.microphone.select(btDevice)
            waitUntilCommunicationDevice(audioManager, isBluetooth = true)
            log(
                "Non-Telecom BT active: commDevice=${audioManager.communicationDevice?.type}:${audioManager.communicationDevice?.productName}",
            )

            // Speaker ON -> speakerphone
            call.mediaManager.speaker.setEnabled(true)
            waitUntilCommunicationDevice(
                audioManager,
                expectedType = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            )
            log("Non-Telecom Speaker ON: commDevice=${audioManager.communicationDevice?.type}")

            // Speaker OFF -> returns to Bluetooth headset, NOT earpiece
            call.mediaManager.speaker.setEnabled(false)
            waitUntilCommunicationDevice(audioManager, isBluetooth = true)
            withTimeout(10_000) {
                call.mediaManager.microphone.selectedDevice.first {
                    it is StreamAudioDevice.BluetoothHeadset
                }
            }
            log(
                "Non-Telecom Speaker OFF: commDevice=${audioManager.communicationDevice?.type}:${audioManager.communicationDevice?.productName}",
            )
            log("RESULT_NON_TELECOM PASS")
        } finally {
            call.mediaManager.microphone.cleanup()
            delay(600)
            log(
                "Non-Telecom after cleanup: commDevice=${audioManager.communicationDevice?.type}:${audioManager.communicationDevice?.productName}",
            )
        }
    }

    private suspend fun waitUntilCommunicationDevice(
        audioManager: AudioManager,
        expectedType: Int? = null,
        isBluetooth: Boolean = false,
    ) {
        withTimeout(10_000) {
            while (true) {
                val type = audioManager.communicationDevice?.type
                val matches = if (isBluetooth) {
                    type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET
                } else {
                    type == expectedType
                }
                if (matches) break
                delay(150)
            }
        }
    }
}
