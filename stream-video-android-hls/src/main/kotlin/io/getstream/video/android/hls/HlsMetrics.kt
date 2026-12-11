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

package io.getstream.video.android.hls

import androidx.media3.common.C
import kotlin.math.roundToInt

/**
 * Average bitrate of the media loaded so far.
 *
 * The main playlist's media segments count. An alternate audio rendition does not: its duration
 * would be added again beside the main segments. A playlist and an initialization segment do not
 * count either.
 */
internal class SegmentBitrateMeter {

    private var bytes = 0L
    private var durationMs = 0L

    fun add(bytes: Long, durationMs: Long) {
        if (bytes <= 0L || durationMs <= 0L) return
        this.bytes += bytes
        this.durationMs += durationMs
    }

    fun bitrateKbps(): Int = segmentBitrateKbps(bytes, durationMs)
}

internal fun countsAsMeasuredSegment(dataType: Int, trackType: Int): Boolean =
    dataType == C.DATA_TYPE_MEDIA &&
        (trackType == C.TRACK_TYPE_DEFAULT || trackType == C.TRACK_TYPE_VIDEO)

/** `bitrate_kbps` from the loaded media: 8 bits per byte, per second of media, in kbps. */
internal fun segmentBitrateKbps(bytes: Long, durationMs: Long): Int {
    if (bytes <= 0L || durationMs <= 0L) return 0
    return (8.0 * bytes / durationMs).roundToInt()
}

/**
 * `live_latency_ms`. [programDateOffsetMs] is the playhead's program date time compared with the
 * device clock, or [C.TIME_UNSET] when the playlist has no program date time. Then
 * [playlistEdgeLatencyMs] is the distance to the end of the playlist.
 */
internal fun liveLatencyMs(programDateOffsetMs: Long, playlistEdgeLatencyMs: Long): Long {
    val latency = if (programDateOffsetMs != C.TIME_UNSET) {
        programDateOffsetMs
    } else {
        playlistEdgeLatencyMs
    }
    return if (latency < 0) 0 else latency
}
