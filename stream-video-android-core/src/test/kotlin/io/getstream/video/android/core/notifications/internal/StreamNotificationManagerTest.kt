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

package io.getstream.video.android.core.notifications.internal

import android.content.Context
import io.getstream.android.push.PushDevice
import io.getstream.android.push.PushDeviceIdType
import io.getstream.android.push.PushProvider
import io.getstream.android.video.api.generated.models.CreateDeviceRequest
import io.getstream.android.video.internal.generated.apis.ProductvideoApi
import io.getstream.result.Result
import io.getstream.video.android.core.notifications.NotificationConfig
import io.getstream.video.android.core.notifications.NotificationHandler
import io.getstream.video.android.core.notifications.internal.storage.DeviceTokenStorage
import io.getstream.video.android.model.Device
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StreamNotificationManagerTest {

    private val device = Device(
        id = "fcm-token-abc",
        pushProvider = "firebase",
        pushProviderName = "firebase",
    )

    @After
    fun tearDown() {
        unmockkAll()
    }

    // Regression: existing happy-path. Local store is cleared when the API call succeeds.
    @Test
    fun `deleteDevice clears local store when API succeeds`() = runTest {
        val api = mockk<ProductvideoApi>(relaxed = true)
        val storage = mockk<DeviceTokenStorage>(relaxed = true) {
            every { userDevice } returns flowOf(device)
        }
        val manager = makeManager(api = api, storage = storage)

        val result = manager.deleteDevice(device)

        assertTrue(result is io.getstream.result.Result.Success, "expected Success, got $result")
        coVerify { storage.updateUserDevice(null) }
    }

    // AND-1214: the bug — server 404 or network failure left the cache populated,
    // making the next createDevice short-circuit on token equality.
    @Test
    fun `deleteDevice clears local store when API throws`() = runTest {
        val api = mockk<ProductvideoApi>(relaxed = true) {
            coEvery { deleteDevice(device.id) } throws RuntimeException("boom")
        }
        val storage = mockk<DeviceTokenStorage>(relaxed = true) {
            every { userDevice } returns flowOf(device)
        }
        val manager = makeManager(api = api, storage = storage)

        val result = manager.deleteDevice(device)

        assertTrue(result is io.getstream.result.Result.Failure, "expected Failure, got $result")
        coVerify { storage.updateUserDevice(null) }
    }

    // The local-cleanup must not mask the API-call outcome.
    @Test
    fun `deleteDevice surfaces API failure even when local cleanup throws`() = runTest {
        val api = mockk<ProductvideoApi>(relaxed = true) {
            coEvery { deleteDevice(device.id) } throws RuntimeException("boom")
        }
        val storage = mockk<DeviceTokenStorage>(relaxed = true) {
            every { userDevice } returns flowOf(device)
            coEvery { updateUserDevice(any()) } throws RuntimeException("storage failed")
        }
        val manager = makeManager(api = api, storage = storage)

        val result = manager.deleteDevice(device)

        // The API call failed; that's what the caller needs to know — local-cleanup
        // throwing must not turn this into a different exception or a Success.
        assertTrue(result is io.getstream.result.Result.Failure, "expected Failure, got $result")
        // And the cleanup must have been attempted — otherwise this test would still
        // pass if a future refactor removed the cleanup path entirely.
        coVerify { storage.updateUserDevice(null) }
    }

    @Test
    fun `createDevice registers a token push device without an id type`() = runTest {
        val api = mockk<ProductvideoApi>(relaxed = true)
        val manager = makeManager(api = api, storage = storageWith(storedDevice = null))

        manager.createDevice(PushDevice("token", PushProvider.FIREBASE, "firebase"))

        coVerify {
            api.createDevice(
                CreateDeviceRequest(
                    id = "token",
                    pushProvider = CreateDeviceRequest.PushProvider.Firebase,
                    pushProviderName = "firebase",
                ),
            )
        }
    }

    @Test
    fun `createDevice registers an FID push device with the fid id type`() = runTest {
        val api = mockk<ProductvideoApi>(relaxed = true)
        val manager = makeManager(api = api, storage = storageWith(storedDevice = null))

        manager.createDevice(
            PushDevice("fid1", PushProvider.FIREBASE, "firebase", PushDeviceIdType.FID),
        )

        coVerify {
            api.createDevice(
                CreateDeviceRequest(
                    id = "fid1",
                    pushProvider = CreateDeviceRequest.PushProvider.Firebase,
                    pushProviderName = "firebase",
                    idType = CreateDeviceRequest.IdType.Fid,
                ),
            )
        }
    }

    @Test
    fun `createDevice deletes the stored token device of the same app instance after adding an FID device`() =
        runTest {
            val api = mockk<ProductvideoApi>(relaxed = true)
            val storage =
                storageWith(storedDevice = Device("fid1:APA91b-old", "firebase", "firebase"))
            val manager = makeManager(api = api, storage = storage)
            val fidDevice =
                PushDevice("fid1", PushProvider.FIREBASE, "firebase", PushDeviceIdType.FID)

            val result = manager.createDevice(fidDevice)

            assertEquals(Result.Success(Device("fid1", "firebase", "firebase")), result)
            coVerifyOrder {
                api.createDevice(any())
                storage.updateUserDevice(Device("fid1", "firebase", "firebase"), "fid")
                api.deleteDevice("fid1:APA91b-old")
            }
            assertEquals(Device("fid1", "firebase", "firebase"), storage.userDevice.first())
        }

    @Test
    fun `createDevice keeps stored devices that an FID device does not replace`() = runTest {
        val fidDevice = PushDevice("fid1", PushProvider.FIREBASE, "firebase", PushDeviceIdType.FID)
        val notReplaced = listOf(
            // Another app instance.
            Device("fid2:APA91b-other", "firebase", "firebase"),
            // Another push provider.
            Device("fid1:huawei", "huawei", "huawei"),
            // The same FID, registered before.
            Device("fid1", "firebase", "firebase"),
        )
        notReplaced.forEach { storedDevice ->
            val api = mockk<ProductvideoApi>(relaxed = true)
            val manager = makeManager(api = api, storage = storageWith(storedDevice))

            manager.createDevice(fidDevice)

            coVerify(exactly = 0) { api.deleteDevice(any()) }
        }
    }

    @Test
    fun `createDevice does not delete the stored device after adding a token device`() = runTest {
        val api = mockk<ProductvideoApi>(relaxed = true)
        val manager = makeManager(
            api = api,
            storage = storageWith(storedDevice = Device("fid1:APA91b-old", "firebase", "firebase")),
        )

        manager.createDevice(PushDevice("fid1:APA91b-new", PushProvider.FIREBASE, "firebase"))

        coVerify(exactly = 0) { api.deleteDevice(any()) }
    }

    @Test
    fun `createDevice does not delete the stored token device when the FID device fails to register`() = runTest {
        val api = mockk<ProductvideoApi>(relaxed = true) {
            coEvery { createDevice(any()) } throws RuntimeException("boom")
        }
        val manager = makeManager(
            api = api,
            storage = storageWith(storedDevice = Device("fid1:APA91b-old", "firebase", "firebase")),
        )

        val result = manager.createDevice(
            PushDevice("fid1", PushProvider.FIREBASE, "firebase", PushDeviceIdType.FID),
        )

        assertTrue(result is Result.Failure, "expected Failure, got $result")
        coVerify(exactly = 0) { api.deleteDevice(any()) }
    }

    @Test
    fun `createDevice succeeds when deleting the replaced token device fails`() = runTest {
        val api = mockk<ProductvideoApi>(relaxed = true) {
            coEvery { deleteDevice(any()) } throws RuntimeException("boom")
        }
        val manager = makeManager(
            api = api,
            storage = storageWith(storedDevice = Device("fid1:APA91b-old", "firebase", "firebase")),
        )

        val result = manager.createDevice(
            PushDevice("fid1", PushProvider.FIREBASE, "firebase", PushDeviceIdType.FID),
        )

        assertEquals(Result.Success(Device("fid1", "firebase", "firebase")), result)
    }

    @Test
    fun `createDevice skips the request when the device is already stored`() = runTest {
        val api = mockk<ProductvideoApi>(relaxed = true)
        val manager = makeManager(
            api = api,
            storage = storageWith(Device("fid1", "firebase", "firebase"), storedIdType = "fid"),
            autoRegisterPushDevice = true,
        )

        manager.createDevice(
            PushDevice("fid1", PushProvider.FIREBASE, "firebase", PushDeviceIdType.FID),
        )

        coVerify(exactly = 0) { api.createDevice(any()) }
    }

    @Test
    fun `createDevice skips the request when the token device is already stored`() = runTest {
        val api = mockk<ProductvideoApi>(relaxed = true)
        val manager = makeManager(
            api = api,
            storage = storageWith(Device("token", "firebase", "firebase")),
            autoRegisterPushDevice = true,
        )

        manager.createDevice(PushDevice("token", PushProvider.FIREBASE, "firebase"))

        coVerify(exactly = 0) { api.createDevice(any()) }
    }

    @Test
    fun `createDevice registers an FID that was stored without its id type once more`() = runTest {
        val api = mockk<ProductvideoApi>(relaxed = true)
        val manager = makeManager(
            api = api,
            storage = storageWith(Device("fid1", "firebase", "firebase"), storedIdType = null),
            autoRegisterPushDevice = true,
        )
        val fidDevice =
            PushDevice("fid1", PushProvider.FIREBASE, "firebase", PushDeviceIdType.FID)

        manager.createDevice(fidDevice)
        manager.createDevice(fidDevice)

        coVerify(exactly = 1) {
            api.createDevice(match { it.idType == CreateDeviceRequest.IdType.Fid })
        }
    }

    @Test
    fun `createDevice registers a stored device again when skipIfRegistered is false`() = runTest {
        val api = mockk<ProductvideoApi>(relaxed = true)
        val storage = storageWith(storedDevice = Device("fid1", "firebase", "firebase"))
        val manager = makeManager(api = api, storage = storage, autoRegisterPushDevice = true)

        val result = manager.createDevice(
            pushDevice = PushDevice(
                "fid1",
                PushProvider.FIREBASE,
                "firebase",
                PushDeviceIdType.FID,
            ),
            skipIfRegistered = false,
        )

        assertEquals(Result.Success(Device("fid1", "firebase", "firebase")), result)
        coVerify(exactly = 1) { api.createDevice(any()) }
        coVerify(exactly = 0) { api.deleteDevice(any()) }
        assertEquals(Device("fid1", "firebase", "firebase"), storage.userDevice.first())
    }

    private fun storageWith(
        storedDevice: Device?,
        storedIdType: String? = null,
    ): DeviceTokenStorage {
        val userDevice = MutableStateFlow(storedDevice)
        val userDeviceIdType = MutableStateFlow(storedIdType)
        return mockk(relaxed = true) {
            every { this@mockk.userDevice } returns userDevice
            every { this@mockk.userDeviceIdType } returns userDeviceIdType
            coEvery { updateUserDevice(any(), any()) } answers {
                userDevice.value = firstArg()
                userDeviceIdType.value = secondArg()
            }
        }
    }

    private fun makeManager(
        api: ProductvideoApi,
        storage: DeviceTokenStorage,
        autoRegisterPushDevice: Boolean = false,
    ): StreamNotificationManager {
        val notificationHandler = mockk<NotificationHandler>(relaxed = true)
        val notificationConfig = mockk<NotificationConfig>(relaxed = true) {
            every { this@mockk.notificationHandler } returns notificationHandler
            every { this@mockk.autoRegisterPushDevice } returns autoRegisterPushDevice
        }
        // Private primary constructor — instantiate via reflection. Pick the 6-arg
        // overload (Kotlin emits extra synthetic constructors for default values).
        val ctor = StreamNotificationManager::class.java.declaredConstructors
            .first { it.parameterCount == 6 }
        ctor.isAccessible = true
        return ctor.newInstance(
            mockk<Context>(relaxed = true),
            TestScope(),
            notificationConfig,
            api,
            storage,
            null,
        ) as StreamNotificationManager
    }
}
