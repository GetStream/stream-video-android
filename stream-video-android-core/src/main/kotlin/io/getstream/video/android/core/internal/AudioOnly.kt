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

package io.getstream.video.android.core.internal

import io.getstream.log.taggedLogger
import io.getstream.video.android.core.BuildConfig
import stream.video.sfu.models.TrackType
import java.util.concurrent.ConcurrentHashMap

/**
 * Build-time audio-only mode, for builds linked against a WebRTC without a video engine.
 * True only in the `stream-video-android-core-audioonly` artifact.
 */
internal object AudioOnly {
    const val ENABLED: Boolean = BuildConfig.STREAM_AUDIO_ONLY

    private val logger by taggedLogger("AudioOnly")
    private val reported = ConcurrentHashMap.newKeySet<String>()

    /** Returns true when [feature] must be skipped, logging the first skip of each feature. */
    fun skips(feature: String): Boolean {
        if (ENABLED && reported.add(feature)) {
            logger.w { "[skips] $feature is unavailable in an audio-only build" }
        }
        return ENABLED
    }

    fun skips(trackType: TrackType): Boolean = ENABLED &&
        (trackType == TrackType.TRACK_TYPE_VIDEO || trackType == TrackType.TRACK_TYPE_SCREEN_SHARE)
}
