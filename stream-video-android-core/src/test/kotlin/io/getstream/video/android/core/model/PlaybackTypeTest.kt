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

import com.google.common.truth.Truth.assertThat
import io.getstream.video.android.core.internal.ExperimentalStreamVideoApi
import org.junit.Test

@OptIn(ExperimentalStreamVideoApi::class)
class PlaybackTypeTest {

    @Test
    fun `hls toString leaves out the playlist url`() {
        val hls = PlaybackType.Hls("https://hls.example.com/playlist.m3u8?token=secret")

        assertThat(hls.toString()).isEqualTo("Hls")
        assertThat("$hls").doesNotContain("secret")
    }

    @Test
    fun `hls instances with the same playlist url are equal`() {
        val url = "https://hls.example.com/playlist.m3u8"

        assertThat(PlaybackType.Hls(url)).isEqualTo(PlaybackType.Hls(url))
        assertThat(PlaybackType.Hls(url).hashCode()).isEqualTo(PlaybackType.Hls(url).hashCode())
        assertThat(PlaybackType.Hls(url)).isNotEqualTo(PlaybackType.Hls("$url?v=2"))
    }
}
