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

import android.app.Notification
import android.content.Context
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.notifications.NotificationType
import io.getstream.video.android.core.notifications.internal.service.CallService.Companion.TRIGGER_INCOMING_CALL
import io.getstream.video.android.core.notifications.internal.service.CallService.Companion.TRIGGER_ONGOING_CALL
import io.getstream.video.android.core.notifications.internal.service.CallService.Companion.TRIGGER_REMOVE_INCOMING_CALL
import io.getstream.video.android.model.StreamCallId
import io.mockk.MockKAnnotations
import io.mockk.every
import io.mockk.impl.annotations.MockK
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ServiceNotificationRetrieverTest {

    @MockK
    private lateinit var mockStreamVideoClient: StreamVideoClient

    @MockK
    lateinit var mockNotification: Notification

    private lateinit var context: Context
    private lateinit var serviceNotificationRetriever: ServiceNotificationRetriever
    private lateinit var testCallId: StreamCallId
    private lateinit var call: Call

    @Before
    fun setUp() {
        MockKAnnotations.init(this, relaxUnitFun = true)
        context = RuntimeEnvironment.getApplication()
        serviceNotificationRetriever = ServiceNotificationRetriever()
        testCallId = StreamCallId(type = "default", id = "test-call-123")
        every { mockStreamVideoClient.scope } returns TestScope()
        every { mockStreamVideoClient.state } returns mockk(relaxed = true)
        every { mockStreamVideoClient.context } returns mockk(relaxed = true)

        call = Call(mockStreamVideoClient, "default", "test-call-123", mockk())
        every { mockStreamVideoClient.findCall(testCallId.type, testCallId.id) } returns call
    }

    // Test notification generation logic
    @Test
    fun `getNotificationPair returns correct data for ongoing call`() {
        // Given
        every {
            mockStreamVideoClient.getOngoingCallNotification(any(), any(), payload = any())
        } returns mockNotification

        every { mockStreamVideoClient.state } returns mockk(relaxed = true)
        every { mockStreamVideoClient.context } returns mockk(relaxed = true)

        // When
        val result = serviceNotificationRetriever.getNotificationPair(
            context = context,
            trigger = TRIGGER_ONGOING_CALL,
            streamVideo = mockStreamVideoClient,
            streamCallId = testCallId,
            intentCallDisplayName = "John Doe",
        )

        // Then
        assertEquals(mockNotification, result.first)
        assertEquals(testCallId.getNotificationId(NotificationType.Ongoing), result.second)
    }

    @Test
    fun `getNotificationPair returns correct data for incoming call`() {
        // Given
        val mockState = mockk<io.getstream.video.android.core.ClientState>()
        every { mockStreamVideoClient.state } returns mockState
        every { mockState.activeCall } returns mockk {
            every { value } returns null
        }
        every {
            mockStreamVideoClient.getRingingCallNotification(any(), any(), any(), any(), any())
        } returns mockNotification

        // When
        val result = serviceNotificationRetriever.getNotificationPair(
            context = context,
            trigger = TRIGGER_INCOMING_CALL,
            streamVideo = mockStreamVideoClient,
            streamCallId = testCallId,
            intentCallDisplayName = "John Doe",
        )

        // Then
        assertEquals(mockNotification, result.first)
        assertEquals(testCallId.getNotificationId(NotificationType.Incoming), result.second)
    }

    @Test
    fun `getNotificationPair returns null notification for remove incoming call`() {
        every { mockStreamVideoClient.state } returns mockk(relaxed = true)
        every { mockStreamVideoClient.context } returns mockk(relaxed = true)

        // When
        val result = serviceNotificationRetriever.getNotificationPair(
            context = context,
            trigger = TRIGGER_REMOVE_INCOMING_CALL,
            streamVideo = mockStreamVideoClient,
            streamCallId = testCallId,
            intentCallDisplayName = null,
        )

        // Then
        assertNull(result.first)
        assertEquals(testCallId.getNotificationId(NotificationType.Incoming), result.second)
    }

    @Test
    fun `getNotificationPair returns null notification for unknown trigger`() {
        every { mockStreamVideoClient.state } returns mockk(relaxed = true)
        every { mockStreamVideoClient.context } returns mockk(relaxed = true)

        // When
        val result = serviceNotificationRetriever.getNotificationPair(
            context = context,
            trigger = "unknown_trigger",
            streamVideo = mockStreamVideoClient,
            streamCallId = testCallId,
            intentCallDisplayName = null,
        )

        // Then
        assertNull(result.first)
        assertEquals(testCallId.hashCode(), result.second)
    }

    @Test
    fun `service handles missing StreamVideo instance gracefully in notification generation`() {
        // Given - Using a real CallService instance but with mocked dependencies
        every { mockStreamVideoClient.state } returns mockk(relaxed = true)
        every { mockStreamVideoClient.context } returns mockk(relaxed = true)

        // When - Call getNotificationPair with minimal valid parameters
        val result = serviceNotificationRetriever.getNotificationPair(
            context,
            trigger = TRIGGER_REMOVE_INCOMING_CALL, // This trigger doesn't need StreamVideo methods
            streamVideo = mockStreamVideoClient,
            streamCallId = testCallId,
            intentCallDisplayName = null,
        )

        // Then - Should handle gracefully and return expected result
        assertNull(result.first) // No notification for remove trigger
        assertEquals(testCallId.getNotificationId(NotificationType.Incoming), result.second)
    }

    @Test
    fun `getNotificationPair and getNotificationId do not create a call when not cached`() {
        every { mockStreamVideoClient.findCall(testCallId.type, testCallId.id) } returns null

        val pair = serviceNotificationRetriever.getNotificationPair(
            context = context,
            trigger = TRIGGER_REMOVE_INCOMING_CALL,
            streamVideo = mockStreamVideoClient,
            streamCallId = testCallId,
            intentCallDisplayName = null,
        )
        val notificationId = serviceNotificationRetriever.getNotificationId(
            trigger = TRIGGER_ONGOING_CALL,
            streamVideo = mockStreamVideoClient,
            streamCallId = testCallId,
        )

        assertNull(pair.first)
        assertEquals(testCallId.getNotificationId(NotificationType.Incoming), pair.second)
        assertEquals(testCallId.getNotificationId(NotificationType.Ongoing), notificationId)
        verify(exactly = 0) { mockStreamVideoClient.call(any(), any()) }
    }
}
