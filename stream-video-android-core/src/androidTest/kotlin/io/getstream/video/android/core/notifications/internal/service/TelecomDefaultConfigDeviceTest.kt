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

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.getstream.video.android.core.call.CallType
import io.getstream.video.android.core.utils.isAndroid17OrHigher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs against the device's real SDK level. On Android 17 and newer, ringing call types follow
 * the platform default and broadcast types stay off. On older devices every preset stays off.
 */
@RunWith(AndroidJUnit4::class)
class TelecomDefaultConfigDeviceTest {

    @Test
    fun phoneCallPresetsFollowTheDeviceTelecomDefault() {
        val telecomByDefault = isAndroid17OrHigher()
        val registry = CallServiceConfigRegistry()

        assertEquals(telecomByDefault, DefaultCallConfigurations.default.enableTelecom)
        assertEquals(telecomByDefault, DefaultCallConfigurations.audioCall.enableTelecom)
        assertEquals(telecomByDefault, registry.get(CallType.Default.name).enableTelecom)
        assertEquals(telecomByDefault, registry.get(CallType.AudioCall.name).enableTelecom)
        assertEquals(CallService::class.java, registry.get(CallType.Default.name).serviceClass)
    }

    @Test
    fun broadcastPresetsLeaveTelecomOff() {
        val registry = CallServiceConfigRegistry()

        assertFalse(DefaultCallConfigurations.livestream.enableTelecom)
        assertFalse(DefaultCallConfigurations.livestreamAudioCall.enableTelecom)
        assertFalse(DefaultCallConfigurations.livestreamGuestCall.enableTelecom)
        assertFalse(DefaultCallConfigurations.audioRoom.enableTelecom)
        assertFalse(registry.get(CallType.Livestream.name).enableTelecom)
        assertFalse(registry.get(CallType.AudioRoom.name).enableTelecom)
        assertEquals(
            LivestreamCallService::class.java,
            registry.get(CallType.Livestream.name).serviceClass,
        )
        assertEquals(CallService::class.java, registry.get(CallType.AudioRoom.name).serviceClass)
    }
}
