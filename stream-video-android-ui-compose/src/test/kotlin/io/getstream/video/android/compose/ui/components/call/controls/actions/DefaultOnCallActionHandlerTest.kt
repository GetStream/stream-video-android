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

package io.getstream.video.android.compose.ui.components.call.controls.actions

import io.getstream.video.android.core.Call
import io.getstream.video.android.core.call.state.ToggleHifiAudio
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Test
import stream.video.sfu.models.AudioBitrateProfile

@OptIn(ExperimentalCoroutinesApi::class)
internal class DefaultOnCallActionHandlerTest {

    @Test
    fun `hifi audio is applied in the call scope`() = runTest {
        val call = mockk<Call>(relaxed = true)
        every { call.state.scope } returns this

        DefaultOnCallActionHandler.onCallAction(call, ToggleHifiAudio(isHifiAudioEnabled = true))
        advanceUntilIdle()

        coVerify(exactly = 1) {
            call.microphone.setAudioBitrateProfile(
                AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
            )
        }
    }

    @Test
    fun `disabling hifi audio restores the standard voice profile`() = runTest {
        val call = mockk<Call>(relaxed = true)
        every { call.state.scope } returns this

        DefaultOnCallActionHandler.onCallAction(call, ToggleHifiAudio(isHifiAudioEnabled = false))
        advanceUntilIdle()

        coVerify(exactly = 1) {
            call.microphone.setAudioBitrateProfile(
                AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
            )
        }
    }
}
