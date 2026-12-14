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
import com.google.common.truth.Truth.assertThat
import org.junit.Test

internal class HlsMetricsTest {

    @Test
    fun `bitrate is the loaded segments, and a playlist or audio rendition does not count`() {
        assertThat(countsAsMeasuredSegment(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_DEFAULT)).isTrue()
        assertThat(countsAsMeasuredSegment(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_VIDEO)).isTrue()
        assertThat(countsAsMeasuredSegment(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_AUDIO)).isFalse()
        assertThat(countsAsMeasuredSegment(C.DATA_TYPE_MANIFEST, C.TRACK_TYPE_DEFAULT)).isFalse()
        assertThat(
            countsAsMeasuredSegment(C.DATA_TYPE_MEDIA_INITIALIZATION, C.TRACK_TYPE_DEFAULT),
        ).isFalse()
    }

    @Test
    fun `bitrate is bytes of media over its duration`() {
        val meter = SegmentBitrateMeter()
        assertThat(meter.bitrateKbps()).isEqualTo(0)

        // 1_000_000 bytes over 8 seconds is 1_000 kbps.
        meter.add(bytes = 1_000_000, durationMs = 8_000)
        assertThat(meter.bitrateKbps()).isEqualTo(1_000)

        // A second segment of the same size and length keeps the average.
        meter.add(bytes = 1_000_000, durationMs = 8_000)
        assertThat(meter.bitrateKbps()).isEqualTo(1_000)
    }

    @Test
    fun `a segment without bytes or duration does not move the bitrate`() {
        val meter = SegmentBitrateMeter()
        meter.add(bytes = 1_000_000, durationMs = 8_000)
        meter.add(bytes = 0, durationMs = 8_000)
        meter.add(bytes = 1_000_000, durationMs = 0)
        meter.add(bytes = -1, durationMs = 8_000)

        assertThat(meter.bitrateKbps()).isEqualTo(1_000)
    }

    @Test
    fun `live latency uses the program date time when the playlist has one`() {
        assertThat(
            liveLatencyMs(programDateOffsetMs = 4_200, playlistEdgeLatencyMs = 9_000),
        ).isEqualTo(4_200)
        assertThat(
            liveLatencyMs(programDateOffsetMs = -50, playlistEdgeLatencyMs = 9_000),
        ).isEqualTo(0)
    }

    @Test
    fun `live latency uses the end of the playlist when it has no program date time`() {
        assertThat(
            liveLatencyMs(programDateOffsetMs = C.TIME_UNSET, playlistEdgeLatencyMs = 6_500),
        ).isEqualTo(6_500)
        assertThat(
            liveLatencyMs(programDateOffsetMs = C.TIME_UNSET, playlistEdgeLatencyMs = -1),
        ).isEqualTo(0)
    }
}
