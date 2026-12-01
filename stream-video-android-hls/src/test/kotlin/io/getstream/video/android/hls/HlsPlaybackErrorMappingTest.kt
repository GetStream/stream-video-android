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

import androidx.media3.common.PlaybackException
import com.google.common.truth.Truth.assertThat
import io.getstream.video.android.core.call.hls.HlsPlaybackError
import io.getstream.video.android.core.internal.ExperimentalStreamVideoApi
import org.junit.Test

@OptIn(ExperimentalStreamVideoApi::class)
internal class HlsPlaybackErrorMappingTest {

    @Test
    fun `a connection failure is a network error that keeps the player's code`() {
        val error = hlsPlaybackErrorOf(
            PlaybackException(
                "offline",
                null,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            ),
        )

        assertThat(error.reason).isEqualTo(HlsPlaybackError.Reason.Network)
        assertThat(error.code).isEqualTo("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
    }

    @Test
    fun `http and parsing failures are source errors`() {
        listOf(
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
        ).forEach { code ->
            assertThat(hlsPlaybackErrorReasonOf(code)).isEqualTo(HlsPlaybackError.Reason.Source)
        }
    }

    @Test
    fun `decoder and audio output failures are decoder errors`() {
        listOf(
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        ).forEach { code ->
            assertThat(hlsPlaybackErrorReasonOf(code)).isEqualTo(HlsPlaybackError.Reason.Decoder)
        }
    }

    @Test
    fun `anything else is other`() {
        listOf(
            PlaybackException.ERROR_CODE_UNSPECIFIED,
            PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
            PlaybackException.ERROR_CODE_DRM_UNSPECIFIED,
        ).forEach { code ->
            assertThat(hlsPlaybackErrorReasonOf(code)).isEqualTo(HlsPlaybackError.Reason.Other)
        }
    }
}
