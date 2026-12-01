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

package io.getstream.video.android.core.call.hls

import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.internal.ExperimentalStreamVideoApi

/**
 * An error that stopped HLS playback, published as [CallState.hlsPlaybackError].
 *
 * Branch on [reason]. [code] is for logs and support only: its values come from the player and
 * can change between SDK versions.
 *
 * Beta: HLS delivery is enabled per call type by Stream and may change.
 *
 * @property reason What kind of failure stopped playback.
 * @property code The player's name for the error, for example
 * `ERROR_CODE_IO_NETWORK_CONNECTION_FAILED`. Never contains the playlist URL.
 */
@ExperimentalStreamVideoApi
public class HlsPlaybackError(
    public val reason: Reason,
    public val code: String,
) {

    /**
     * Kinds of HLS playback failure. Later SDK versions may add kinds, so a `when` over this
     * should have an `else` branch.
     */
    public enum class Reason {
        /** The playlist or a segment could not be loaded over the network. */
        Network,

        /**
         * The broadcast's playlist or segments are unavailable or invalid, for example an HTTP
         * error status or a malformed playlist.
         */
        Source,

        /** The device could not decode or play the media. */
        Decoder,

        /** Any other failure. */
        Other,
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is HlsPlaybackError && reason == other.reason && code == other.code)

    override fun hashCode(): Int = 31 * reason.hashCode() + code.hashCode()

    override fun toString(): String = "HlsPlaybackError(reason=$reason, code=$code)"
}
