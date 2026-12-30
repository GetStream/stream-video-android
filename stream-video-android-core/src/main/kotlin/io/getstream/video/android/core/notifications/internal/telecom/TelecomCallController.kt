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

import android.content.Context
import android.telecom.DisconnectCause
import io.getstream.android.video.api.generated.models.OwnCapability
import io.getstream.log.taggedLogger
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.InteractionSource
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCall
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCallAction

/**
 * Valid disconnected cause: [DisconnectCause.LOCAL, DisconnectCause.REMOTE, DisconnectCause.MISSED, or DisconnectCause.REJECTED]
 */
class TelecomCallController(val context: Context) {
    private val logger by taggedLogger("TelecomCallController")
    private val telecomPermissions = TelecomPermissions()
    private val telecomHelper = TelecomHelper()

    fun leaveCall(call: Call) {
        val callConfig = (call.client as StreamVideoClient).callServiceConfigRegistry.get(call.type)
        if (telecomPermissions.canUseTelecom(callConfig, context) &&
            telecomHelper.canUseJetpackTelecom()
        ) {
            val repository = call.state.jetpackTelecomRepository
            if (repository == null) {
                logger.w { "[leaveCall] unable to perform action as jetpackTelecomRepository is null" }
                return
            }
            val telecomCall = repository.currentCall.value
            if (telecomCall is TelecomCall.Registered) {
                telecomCall.processAction(
                    TelecomCallAction.Disconnect(
                        DisconnectCause(
                            DisconnectCause.LOCAL,
                        ),
                        InteractionSource.PHONE,
                    ),
                )
            } else {
                repository.cancelPendingRegistration()
            }
        }
    }

    fun onAnswer(call: Call) {
        performAction(call) {
            if (it is TelecomCall.Registered) {
                it.processAction(TelecomCallAction.Answer(!isVideoCall(call)))
            }
        }
    }

    private fun isVideoCall(call: Call): Boolean {
        return call.hasCapability(OwnCapability.SendVideo) || call.state.isVideoEnabled()
    }

    private fun performAction(call: Call, block: (TelecomCall) -> Unit) {
        val callConfig = (call.client as StreamVideoClient).callServiceConfigRegistry.get(call.type)
        if (telecomPermissions.canUseTelecom(callConfig, context)) {
            if (telecomHelper.canUseJetpackTelecom()) {
                val telecomCall =
                    call.state.jetpackTelecomRepository?.currentCall?.value
                if (telecomCall == null) {
                    logger.w { "[performAction] unable to perform action as currentCall is null" }
                }
                telecomCall?.let {
                    block(telecomCall)
                }
            }
        }
    }
}
