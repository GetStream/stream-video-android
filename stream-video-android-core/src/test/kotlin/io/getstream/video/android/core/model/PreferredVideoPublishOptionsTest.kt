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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import stream.video.sfu.models.TrackType

class PreferredVideoPublishOptionsTest {

    @Test
    fun `all null options produce no camera publish option`() {
        assertNull(PreferredVideoPublishOptions().toCameraPublishOption())
    }

    @Test
    fun `H264 is requested as baseline packetization-mode 1`() {
        val option = PreferredVideoPublishOptions(codec = VideoCodec.H264).toCameraPublishOption()

        assertEquals(TrackType.TRACK_TYPE_VIDEO, option?.track_type)
        assertEquals("H264", option?.codec?.name)
        assertTrue(option?.codec?.fmtp?.contains("42e01f") == true)
        assertTrue(option?.codec?.fmtp?.contains("packetization-mode=1") == true)
    }

    @Test
    fun `VP8 VP9 and AV1 keep an empty fmtp`() {
        listOf(VideoCodec.VP8, VideoCodec.VP9, VideoCodec.AV1).forEach { codec ->
            val option = PreferredVideoPublishOptions(codec = codec).toCameraPublishOption()
            assertEquals(codec.name, option?.codec?.name)
            assertEquals("", option?.codec?.fmtp)
        }
    }

    @Test
    fun `bitrate and max simulcast layers are copied`() {
        val option = PreferredVideoPublishOptions(
            codec = VideoCodec.VP8,
            maxBitrate = 1_500_000,
            maxSimulcastLayers = 2,
        ).toCameraPublishOption()

        assertEquals(1_500_000, option?.bitrate)
        assertEquals(2, option?.max_spatial_layers)
    }
}
