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

package io.getstream.video.android.core.notifications.internal.service.managers

import io.getstream.android.video.api.generated.models.GetCallResponse
import io.getstream.log.taggedLogger
import io.getstream.result.Error
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.CallLeaveReason
import io.getstream.video.android.core.RingingState
import io.getstream.video.android.core.SdkCause
import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.core.model.RejectReason
import io.getstream.video.android.core.notifications.internal.service.HandledRingCallResolver
import io.getstream.video.android.core.notifications.internal.service.HandledRingReason
import io.getstream.video.android.model.StreamCallId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal class CallServiceLifecycleManager {
    private val logger by taggedLogger("CallServiceLifecycleManager")

    /**
     * TODO Rahul, check later
     * Probably not needed when the trigger is either
     * 1. [io.getstream.video.android.core.notifications.internal.service.CallService.TRIGGER_INCOMING_CALL]
     * 2. [io.getstream.video.android.core.notifications.internal.service.CallService.TRIGGER_OUTGOING_CALL]
     * Because when the device is sleeping and we get incoming call from PN, our n/w request might
     * fail until the user has tap on the notification which opens the activity.
     * After accepting the call we restart the service with trigger [io.getstream.video.android.core.notifications.internal.service.CallService.TRIGGER_ONGOING_CALL]
     * So Should only be required in ongoing-call
     *
     * @param onRingAlreadyHandled Pass it only for an incoming ring. Once `call.get()` succeeds and
     * the call turns out to be stale (ended, or this user already responded on another device) the
     * ring is removed from the client state and this is invoked so the caller can dismiss its UI.
     * No reject is sent. When `call.get()` fails it is never invoked and the ring timer applies.
     */
    fun initializeCallAndSocket(
        scope: CoroutineScope,
        streamVideo: StreamVideo,
        call: Call,
        onError: (Error?) -> Unit,
        onRingAlreadyHandled: ((HandledRingReason) -> Unit)? = null,
    ) {
        scope.launch {
            val update = call.get()

            if (update.isFailure) {
                onError(
                    Error.GenericError(
                        "Fail to perform initializeCallAndSocket with error: " + update.errorOrNull(),
                    ),
                )
                return@launch
            }

            if (onRingAlreadyHandled != null) {
                val response = update.getOrNull() ?: return@launch
                dismissRingIfAlreadyHandled(streamVideo, call, response, onRingAlreadyHandled)
            }
        }

        scope.launch {
            streamVideo.connectIfNotAlreadyConnected()
        }
    }

    private fun dismissRingIfAlreadyHandled(
        streamVideo: StreamVideo,
        call: Call,
        response: GetCallResponse,
        onRingAlreadyHandled: (HandledRingReason) -> Unit,
    ) {
        val reason = HandledRingCallResolver.resolve(
            response = response,
            acceptedOnThisDevice = call.state.acceptedOnThisDevice,
            currentUserId = streamVideo.userId,
        ) ?: return
        logger.i {
            "[dismissRingIfAlreadyHandled] reason: ${reason.value}, call_cid: ${call.cid}"
        }

        streamVideo.state.removeRingingCall(call)
        onRingAlreadyHandled(reason)
    }

    fun updateRingingCall(
        scope: CoroutineScope,
        streamVideo: StreamVideo,
        call: Call,
        ringingState: RingingState,
    ) {
        scope.launch {
            streamVideo.state.addRingingCall(call, ringingState)
        }
    }

    fun endCall(scope: CoroutineScope, callId: StreamCallId?) {
        callId?.let { id ->
            StreamVideo.Companion.instanceOrNull()?.let { streamVideo ->
                val call = streamVideo.findCall(id.type, id.id) ?: return@let
                val ringingState = call.state.ringingState.value

                when (ringingState) {
                    is RingingState.Outgoing -> {
                        scope.launch {
                            call.reject(
                                "CallService.EndCall",
                                RejectReason.Custom("Android Service Task Removed"),
                            )
                            logger.i { "[onTaskRemoved] Ended outgoing call for all users" }
                        }
                    }

                    is RingingState.Incoming -> {
                        handleIncomingCallTaskRemoved(scope, call)
                    }

                    else -> {
                        call.leave(
                            CallLeaveReason.SdkDriven(
                                cause = SdkCause.TASK_REMOVED,
                                message = "${SdkCause.TASK_REMOVED.defaultMessage} for ringing state: $ringingState",
                            ),
                        )
                        logger.i { "[onTaskRemoved] Ended ongoing call for me" }
                    }
                }
            }
        }
    }

    private fun handleIncomingCallTaskRemoved(scope: CoroutineScope, call: Call) {
        val memberCount = call.state.members.value.size
        logger.i { "[handleIncomingCallTaskRemoved] Total members: $memberCount" }

        if (memberCount == 2) {
            scope.launch {
                call.reject(source = "memberCount == 2")
                logger.i { "[handleIncomingCallTaskRemoved] Ended incoming call for both users" }
            }
        } else {
            call.leave(
                CallLeaveReason.SdkDriven(
                    cause = SdkCause.TASK_REMOVED,
                    message = "${SdkCause.TASK_REMOVED.defaultMessage} for (incoming call)",
                ),
            )
            logger.i { "[handleIncomingCallTaskRemoved] Ended incoming call for me" }
        }
    }
}
