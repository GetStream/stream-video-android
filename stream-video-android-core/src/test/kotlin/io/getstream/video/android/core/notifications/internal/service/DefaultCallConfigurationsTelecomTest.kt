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

package io.getstream.video.android.core.notifications.internal.service

import android.media.AudioAttributes
import io.getstream.video.android.core.call.CallType
import io.getstream.video.android.core.utils.isAndroid17OrHigher
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Before
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DefaultCallConfigurationsTelecomTest {

    @Before
    fun setup() {
        mockkStatic("io.getstream.video.android.core.utils.AndroidVersionCodesKt")
    }

    @After
    fun tearDown() {
        unmockkStatic("io.getstream.video.android.core.utils.AndroidVersionCodesKt")
    }

    @Test
    fun `phone call presets enable Telecom on Android 17`() {
        every { isAndroid17OrHigher() } returns true

        assertTrue(DefaultCallConfigurations.default.enableTelecom)
        assertTrue(DefaultCallConfigurations.audioCall.enableTelecom)
        assertTrue(callServiceConfig().enableTelecom)
        assertTrue(audioCallServiceConfig().enableTelecom)

        val registry = CallServiceConfigRegistry()
        assertTrue(registry.get(CallType.Default.name).enableTelecom)
        assertTrue(registry.get(CallType.AudioCall.name).enableTelecom)
        assertTrue(registry.get(CallType.AnyMarker.name).enableTelecom)
        assertEquals(CallService::class.java, registry.get(CallType.Default.name).serviceClass)
        assertEquals(AudioCallService::class.java, DefaultCallConfigurations.audioCall.serviceClass)
    }

    @Test
    fun `phone call presets leave Telecom off before Android 17`() {
        every { isAndroid17OrHigher() } returns false

        assertFalse(DefaultCallConfigurations.default.enableTelecom)
        assertFalse(DefaultCallConfigurations.audioCall.enableTelecom)
        assertFalse(callServiceConfig().enableTelecom)
        assertFalse(audioCallServiceConfig().enableTelecom)

        val registry = CallServiceConfigRegistry()
        assertFalse(registry.get(CallType.Default.name).enableTelecom)
        assertFalse(registry.get(CallType.AudioCall.name).enableTelecom)
    }

    @Test
    fun `broadcast presets leave Telecom off on Android 17`() {
        every { isAndroid17OrHigher() } returns true

        assertFalse(DefaultCallConfigurations.livestream.enableTelecom)
        assertFalse(DefaultCallConfigurations.livestreamAudioCall.enableTelecom)
        assertFalse(DefaultCallConfigurations.livestreamGuestCall.enableTelecom)
        assertFalse(DefaultCallConfigurations.audioRoom.enableTelecom)
        assertFalse(livestreamCallServiceConfig().enableTelecom)
        assertFalse(livestreamAudioCallServiceConfig().enableTelecom)
        assertFalse(livestreamGuestCallServiceConfig().enableTelecom)

        assertEquals(
            LivestreamCallService::class.java,
            DefaultCallConfigurations.livestream.serviceClass,
        )
        assertEquals(
            LivestreamAudioCallService::class.java,
            DefaultCallConfigurations.livestreamAudioCall.serviceClass,
        )
        assertEquals(
            LivestreamViewerService::class.java,
            DefaultCallConfigurations.livestreamGuestCall.serviceClass,
        )
        assertEquals(
            AudioAttributes.USAGE_MEDIA,
            DefaultCallConfigurations.livestreamGuestCall.audioUsage,
        )
        assertEquals(CallService::class.java, DefaultCallConfigurations.audioRoom.serviceClass)

        val registry = CallServiceConfigRegistry()
        assertFalse(registry.get(CallType.Livestream.name).enableTelecom)
        assertFalse(registry.get(CallType.AudioRoom.name).enableTelecom)
        assertEquals(
            LivestreamCallService::class.java,
            registry.get(CallType.Livestream.name).serviceClass,
        )
        assertEquals(
            CallService::class.java,
            registry.get(CallType.AudioRoom.name).serviceClass,
        )
    }

    @Test
    fun `guest and host livestream maps keep Telecom off for the broadcast`() {
        every { isAndroid17OrHigher() } returns true

        val host = DefaultCallConfigurations.getLivestreamCallServiceConfig()
        val guest = DefaultCallConfigurations.getLivestreamGuestCallServiceConfig()

        assertTrue(host.getValue(CallType.Default).enableTelecom)
        assertFalse(host.getValue(CallType.Livestream).enableTelecom)
        assertTrue(guest.getValue(CallType.AudioCall).enableTelecom)
        assertFalse(guest.getValue(CallType.Livestream).enableTelecom)
        assertEquals(
            LivestreamViewerService::class.java,
            guest.getValue(CallType.Livestream).serviceClass,
        )
    }
}
