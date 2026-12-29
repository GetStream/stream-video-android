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

@file:OptIn(ExperimentalSerializationApi::class)

package io.getstream.video.android.core.notifications.internal.storage

import io.getstream.video.android.model.Device
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals

class DevicePreferencesSerializerTest {

    private val device = Device("fid1", "firebase", "firebase")

    @Test
    fun `a file from an SDK without the id type reads as no id type`() = runTest {
        val oldFile = ProtoBuf.encodeToByteArray(
            OldDevicePreferences.serializer(),
            OldDevicePreferences(device),
        )

        assertEquals(
            DevicePreferences(userDevice = device, userDeviceIdType = null),
            DevicePreferencesSerializer.readFrom(oldFile.inputStream()),
        )
    }

    @Test
    fun `an SDK without the id type can read the new file`() = runTest {
        val newFile = ByteArrayOutputStream()
        DevicePreferencesSerializer.writeTo(DevicePreferences(device, "fid"), newFile)

        assertEquals(
            OldDevicePreferences(device),
            ProtoBuf.decodeFromByteArray(OldDevicePreferences.serializer(), newFile.toByteArray()),
        )
        assertEquals(
            DevicePreferences(device, "fid"),
            DevicePreferencesSerializer.readFrom(newFile.toByteArray().inputStream()),
        )
    }

    /** The stored format before the id type was added. */
    @Serializable
    private data class OldDevicePreferences(val userDevice: Device? = null)
}
