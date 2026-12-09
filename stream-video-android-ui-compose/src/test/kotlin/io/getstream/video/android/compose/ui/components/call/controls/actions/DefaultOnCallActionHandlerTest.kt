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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import stream.video.sfu.models.AudioBitrateProfile

@OptIn(ExperimentalCoroutinesApi::class)
internal class DefaultOnCallActionHandlerTest {

    private val mainDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `hifi audio is applied in the call scope on Main dispatcher`() {
        val scopeDispatcher = StandardTestDispatcher(TestCoroutineScheduler())
        val callScope = CoroutineScope(SupervisorJob() + scopeDispatcher)
        try {
            val call = mockk<Call>(relaxed = true)
            every { call.state.scope } returns callScope

            DefaultOnCallActionHandler.onCallAction(
                call,
                ToggleHifiAudio(isHifiAudioEnabled = true),
            )

            // Advancing only the call scope's own dispatcher must not run the toggle because it
            // explicitly launches on Dispatchers.Main.
            scopeDispatcher.scheduler.advanceUntilIdle()
            coVerify(exactly = 0) { call.microphone.setAudioBitrateProfile(any()) }

            mainDispatcher.scheduler.advanceUntilIdle()
            coVerify(exactly = 1) {
                call.microphone.setAudioBitrateProfile(
                    AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
                )
            }
        } finally {
            callScope.cancel()
        }
    }

    @Test
    fun `disabling hifi audio restores the standard voice profile`() {
        val callScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        try {
            val call = mockk<Call>(relaxed = true)
            every { call.state.scope } returns callScope

            DefaultOnCallActionHandler.onCallAction(
                call,
                ToggleHifiAudio(isHifiAudioEnabled = false),
            )
            mainDispatcher.scheduler.advanceUntilIdle()

            coVerify(exactly = 1) {
                call.microphone.setAudioBitrateProfile(
                    AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
                )
            }
        } finally {
            callScope.cancel()
        }
    }

    @Test
    fun `cancelling call scope cancels pending hifi audio profile update`() {
        val callScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        try {
            val call = mockk<Call>(relaxed = true)
            every { call.state.scope } returns callScope

            DefaultOnCallActionHandler.onCallAction(
                call,
                ToggleHifiAudio(isHifiAudioEnabled = true),
            )
            callScope.cancel()
            mainDispatcher.scheduler.advanceUntilIdle()

            coVerify(exactly = 0) { call.microphone.setAudioBitrateProfile(any()) }
        } finally {
            callScope.cancel()
        }
    }
}
