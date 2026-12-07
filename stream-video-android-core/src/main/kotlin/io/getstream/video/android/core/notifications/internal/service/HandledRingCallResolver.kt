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

import io.getstream.video.android.core.Call

/**
 * Why a ringing call no longer needs to ring on this device.
 *
 * The [value]s mirror `StreamRejectionReasonProvider.HandledCallReason` in stream-video-swift so
 * that logs and telemetry from both SDKs line up. They are for logging only and are never sent to
 * the server.
 *
 * @property value The reason name shared with iOS.
 * @property dismissesRing Whether the incoming UI must be dismissed. [CREATOR_REJECTED] is only
 * reported; the existing ringing-state handling already reacts to it.
 */
internal enum class HandledRingReason(val value: String, val dismissesRing: Boolean) {
    /** The call already has `endedAt` set, so it ended before this device could ring. */
    CALL_HAS_ENDED("call-has-ended", true),

    /** The current user already accepted or rejected this session on another device. */
    USER_RESPONDED_ELSEWHERE("user-responded-elsewhere", true),

    /** The creator hung up before anyone else accepted. */
    CREATOR_REJECTED("ring: creator rejected", false),
}

/**
 * Inspects the call state, as refreshed by `call.get()`, to find out whether a ring push is stale.
 */
internal object HandledRingCallResolver {

    /**
     * @return the reason the ring is already handled, or `null` when the call is live and this
     * user has not responded to it. Evaluated in the same order as iOS.
     */
    fun resolve(call: Call, currentUserId: String): HandledRingReason? {
        val state = call.state
        val creatorId = state.createdBy.value?.id
        val acceptedBy = state.acceptedBy.value
        val rejectedBy = state.rejectedBy.value

        // Accepting on this device is not "elsewhere": a delayed GET can echo our own acceptance.
        val acceptedElsewhere = currentUserId in acceptedBy && !state.acceptedOnThisDevice
        val rejectedByCurrentUser = currentUserId in rejectedBy

        return when {
            state.endedAt.value != null -> HandledRingReason.CALL_HAS_ENDED
            acceptedElsewhere || rejectedByCurrentUser -> HandledRingReason.USER_RESPONDED_ELSEWHERE
            creatorId != null &&
                creatorId in rejectedBy &&
                acceptedBy.none { it != creatorId } -> HandledRingReason.CREATOR_REJECTED
            else -> null
        }
    }

    /**
     * Whether an incoming call needs no reject from this device: it already ended, or this user
     * already responded. A second reject would be redundant at best and wrong at worst.
     *
     * Always `false` for calls created by [currentUserId]: the caller still cancels its own
     * outgoing ring.
     */
    fun isRejectRedundant(call: Call, currentUserId: String): Boolean {
        if (call.state.createdBy.value?.id == currentUserId) return false
        return resolve(call, currentUserId)?.dismissesRing == true
    }
}
