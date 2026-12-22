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

package io.getstream.video.android.core.notifications.internal.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.dataStore
import io.getstream.video.android.model.Device
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

internal class DeviceTokenStorage(val context: Context) {

    private val Context.dataStore: DataStore<DevicePreferences?> by dataStore(
        fileName = "stream-device-token-storage.pb",
        serializer = DevicePreferencesSerializer,
    )

    /** A state that contains a persisted [Device] data. */
    val userDevice: Flow<Device?> =
        context.dataStore.data.map { it?.userDevice }

    /** The id type that [userDevice] was registered with, or null for a registration token. */
    val userDeviceIdType: Flow<String?> =
        context.dataStore.data.map { it?.userDeviceIdType }

    suspend fun updateUserDevice(device: Device?, idType: String? = null) {
        // Assigning the result to a local forces this suspend function to be compiled as a
        // state machine that returns Unit. Otherwise the compiler tail-call-optimizes the
        // updateData() call and propagates its DevicePreferences result up the suspend chain,
        // surfacing as "DevicePreferences cannot be cast to kotlin.Unit" at the caller.
        @Suppress("UNUSED_VARIABLE")
        val updated = context.dataStore.updateData { preferences ->
            (preferences ?: DevicePreferences()).copy(
                userDevice = device,
                userDeviceIdType = idType,
            )
        }
    }

    /** Clear the persisted all user data. */
    public suspend fun clear(): DevicePreferences? = context.dataStore.updateData { null }
}
