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

package io.getstream.video.android.core.notifications.internal.service.observers

import io.getstream.video.android.core.Call
import io.getstream.video.android.core.RingingState
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.model.RejectReason
import io.getstream.video.android.core.notifications.internal.service.HandledRingCallResolver
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

internal class CallRejectionObserver(
    private val call: Call,
    private val streamVideo: StreamVideoClient,
) {
    fun observe() {
        call.scope.launch {
            call.state.ringingState.collectLatest { state ->
                if (state is RingingState.RejectedByAll &&
                    !HandledRingCallResolver.isRejectRedundant(call, streamVideo.userId)
                ) {
                    streamVideo.scope.launch {
                        call.reject(
                            source = "RingingState.RejectedByAll",
                            reason = RejectReason.Decline,
                        )
                    }
                }
            }
        }
    }
}
