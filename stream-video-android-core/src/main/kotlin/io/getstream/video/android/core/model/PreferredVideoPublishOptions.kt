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

package io.getstream.video.android.core.model

import io.getstream.video.android.core.Call
import stream.video.sfu.models.Codec
import stream.video.sfu.models.PublishOption
import stream.video.sfu.models.TrackType

/**
 * Baseline H.264, packetization-mode 1. The SFU only moves a preferred codec to the front when
 * it matches a profile the device offers. An H.264 name with an empty fmtp does not match, so
 * [VideoCodec.H264] is sent as this profile.
 */
private const val H264_BASELINE_FMTP =
    "level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f"

/**
 * Camera publishing preferences sent to the SFU when joining, rejoining or migrating.
 *
 * These are requests, not guarantees. Currently the SFU only acts on [codec]; [maxBitrate] and
 * [maxSimulcastLayers] are sent along but may be ignored. Don't rely on them to cap bandwidth or
 * the number of simulcast layers.
 *
 * Leaving every field `null` sends no preference.
 *
 * @param codec The preferred video codec to use for publishing. The SFU honours it when the
 * device offers a matching encoder profile; otherwise it falls back to its own choice.
 * @param maxBitrate A hint for the maximum bitrate, in bits per second. May be ignored by the SFU.
 * @param maxSimulcastLayers A hint for the maximum number of simulcast layers. May be ignored by
 * the SFU.
 *
 * @see VideoCodec
 * @see [Call.updatePreferredPublishOptions]
 */
data class PreferredVideoPublishOptions(
    val codec: VideoCodec? = null,
    val maxBitrate: Int? = null,
    val maxSimulcastLayers: Int? = null,
) {
    /**
     * Camera option placed on the SFU join request. Null when nothing was requested.
     */
    internal fun toCameraPublishOption(): PublishOption? {
        if (codec == null && maxBitrate == null && maxSimulcastLayers == null) return null
        val fmtp = if (codec == VideoCodec.H264) H264_BASELINE_FMTP else ""
        return PublishOption(
            track_type = TrackType.TRACK_TYPE_VIDEO,
            codec = codec?.let { Codec(name = it.name, fmtp = fmtp) },
            bitrate = maxBitrate ?: 0,
            max_spatial_layers = maxSimulcastLayers ?: 0,
        )
    }
}

/**
 * Options to configure video subscription.
 *
 * @param codec The preferred video codec to use for subscribing.
 */
data class PreferredVideoSubscribeOptions(val codec: VideoCodec? = null)

/**
 * Contains the video codecs supported by the SDK.
 *
 * @see [Call.updatePreferredPublishOptions]
 */
enum class VideoCodec {
    H264,
    VP8,
    VP9,
    AV1,
    ;

    /**
     * Checks if the codec supports SVC (Scalable Video Coding).
     * Scalable Video Coding allows encoding multiple video layers (e.g., resolution or quality) into a single stream.
     *
     * @return True if the codec supports SVC, false otherwise.
     */
    fun supportsSvc() = this == VP9 || this == AV1
}
