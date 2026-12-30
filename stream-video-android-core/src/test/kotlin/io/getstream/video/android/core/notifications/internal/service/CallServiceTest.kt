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

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.content.ContextCompat
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.ClientState
import io.getstream.video.android.core.RingingState
import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.notifications.NotificationHandler.Companion.INTENT_EXTRA_CALL_CID
import io.getstream.video.android.core.notifications.NotificationHandler.Companion.INTENT_EXTRA_CALL_DISPLAY_NAME
import io.getstream.video.android.core.notifications.NotificationType
import io.getstream.video.android.core.notifications.internal.service.CallService.Companion.EXTRA_STOP_SERVICE
import io.getstream.video.android.core.notifications.internal.service.CallService.Companion.TRIGGER_INCOMING_CALL
import io.getstream.video.android.core.notifications.internal.service.CallService.Companion.TRIGGER_KEY
import io.getstream.video.android.core.notifications.internal.service.CallService.Companion.TRIGGER_ONGOING_CALL
import io.getstream.video.android.core.notifications.internal.service.CallService.Companion.TRIGGER_OUTGOING_CALL
import io.getstream.video.android.core.notifications.internal.service.CallService.Companion.TRIGGER_REMOVE_INCOMING_CALL
import io.getstream.video.android.core.notifications.internal.service.models.ServiceRoute
import io.getstream.video.android.core.notifications.internal.service.observers.CallServiceEventObserver
import io.getstream.video.android.core.notifications.internal.service.observers.CallServiceRingingStateObserver
import io.getstream.video.android.model.StreamCallId
import io.getstream.video.android.model.streamCallDisplayName
import io.getstream.video.android.model.streamCallId
import io.mockk.MockKAnnotations
import io.mockk.every
import io.mockk.impl.annotations.MockK
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class CallServiceTest {

    @MockK
    lateinit var mockContext: Context

    @MockK
    private lateinit var mockStreamVideoClient: StreamVideoClient

    @MockK
    lateinit var mockNotification: Notification

    @MockK
    lateinit var payload: Map<String, Any?>

    private lateinit var context: Context
    private lateinit var callService: CallService
    private lateinit var testCallId: StreamCallId

    @Before
    fun setUp() {
        MockKAnnotations.init(this, relaxUnitFun = true)
        context = RuntimeEnvironment.getApplication()
        callService = CallService()
        testCallId = StreamCallId(type = "default", id = "test-call-123")
        mockkStatic(ContextCompat::class)
    }

    @After
    fun tearDown() {
        callService.serviceScope.cancel()
        unmockkAll()
    }

    // Test companion object constants
    @Test
    fun `service constants have expected values`() {
        assertEquals("incoming_call", TRIGGER_INCOMING_CALL)
        assertEquals("outgoing_call", TRIGGER_OUTGOING_CALL)
        assertEquals("ongoing_call", TRIGGER_ONGOING_CALL)
        assertEquals("remove_call", TRIGGER_REMOVE_INCOMING_CALL)
        assertEquals(
            "io.getstream.video.android.core.notifications.internal.service.CallService.call_trigger",
            TRIGGER_KEY,
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.R])
    fun `service has correct service type for Android R`() {
        callService.attachContext(context)

        every {
            ContextCompat.checkSelfPermission(any(), Manifest.permission.RECORD_AUDIO)
        } returns PackageManager.PERMISSION_GRANTED

        every {
            ContextCompat.checkSelfPermission(any(), Manifest.permission.CAMERA)
        } returns PackageManager.PERMISSION_GRANTED

        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL,
            callService.serviceType,
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun `service has correct service type for Android Q`() {
        callService.attachContext(context)

        every {
            ContextCompat.checkSelfPermission(any(), Manifest.permission.RECORD_AUDIO)
        } returns PackageManager.PERMISSION_GRANTED

        every {
            ContextCompat.checkSelfPermission(any(), Manifest.permission.CAMERA)
        } returns PackageManager.PERMISSION_GRANTED

        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL, callService.serviceType)
    }

    @Test
    fun `service has correct service type for pre Android Q`() {
        callService.attachContext(context)

        every {
            ContextCompat.checkSelfPermission(any(), Manifest.permission.RECORD_AUDIO)
        } returns PackageManager.PERMISSION_GRANTED

        every {
            ContextCompat.checkSelfPermission(any(), Manifest.permission.CAMERA)
        } returns PackageManager.PERMISSION_GRANTED

        assertEquals(0, callService.serviceType)
    }

    @Test
    fun `service has correct service type without permission granted`() {
        callService.attachContext(context)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL, callService.serviceType)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun `LivestreamAudioCallService has correct service type without permission for Android UPSIDE_DOWN_CAKE`() {
        val audioService = LivestreamAudioCallService()
        audioService.attachContext(context)

        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE, audioService.serviceType)
    }

    // Test intent extra handling
    @Test
    fun `intent extras are properly set and retrieved`() {
        // Given
        val intent = Intent()
        val callDisplayName = "Test User"

        // When
        intent.putExtra(INTENT_EXTRA_CALL_CID, testCallId)
        intent.putExtra(INTENT_EXTRA_CALL_DISPLAY_NAME, callDisplayName)
        intent.putExtra(TRIGGER_KEY, TRIGGER_INCOMING_CALL)

        // Then
        assertEquals(testCallId, intent.streamCallId(INTENT_EXTRA_CALL_CID))
        assertEquals(callDisplayName, intent.streamCallDisplayName(INTENT_EXTRA_CALL_DISPLAY_NAME))
        assertEquals(TRIGGER_INCOMING_CALL, intent.getStringExtra(TRIGGER_KEY))
    }

    @Test
    fun `intent handles null call display name gracefully`() {
        // Given
        val intent = Intent()

        // When
        intent.putExtra(INTENT_EXTRA_CALL_CID, testCallId)
        // Intentionally not setting INTENT_EXTRA_CALL_DISPLAY_NAME

        // Then
        assertEquals(testCallId, intent.streamCallId(INTENT_EXTRA_CALL_CID))
        assertNull(intent.streamCallDisplayName(INTENT_EXTRA_CALL_DISPLAY_NAME))
    }

    @Test
    fun `onDestroy unregisters toggle camera broadcast receiver`() {
        callService.attachContext(context)
        callService.serviceStateController.registerToggleCameraBroadcastReceiver(
            callService,
            callService.serviceScope,
        )
        val receiver = callService.serviceStateController.state.value.toggleCameraBroadcastReceiver
        val shadowApplication = shadowOf(context as Application)
        assertTrue(callService.serviceStateController.state.value.isReceiverRegistered)
        assertTrue(shadowApplication.registeredReceivers.any { it.broadcastReceiver === receiver })

        callService.onDestroy()

        assertFalse(callService.serviceStateController.state.value.isReceiverRegistered)
        assertNull(callService.serviceStateController.state.value.toggleCameraBroadcastReceiver)
        assertFalse(shadowApplication.registeredReceivers.any { it.broadcastReceiver === receiver })
    }

    // Test constants consistency
    @Test
    fun `intent extra keys are consistent`() {
        // These keys should remain stable as they affect intent parsing
        assertEquals("io.getstream.video.android.intent-extra.call_cid", INTENT_EXTRA_CALL_CID)
        assertEquals(
            "io.getstream.video.android.intent-extra.call_displayname",
            INTENT_EXTRA_CALL_DISPLAY_NAME,
        )
    }

    @Test
    fun `Telecom route does not install CallService observers`() {
        mockkConstructor(CallServiceRingingStateObserver::class)
        mockkConstructor(CallServiceEventObserver::class)
        every { anyConstructed<CallServiceRingingStateObserver>().observe(any()) } just runs
        every { anyConstructed<CallServiceEventObserver>().observe(any(), any()) } just runs
        val call = mockCall(ServiceRoute.TELECOM)
        every { mockStreamVideoClient.enableCallNotificationUpdates } returns false

        callService.observeCallForTest(call, mockStreamVideoClient)

        verify(exactly = 0) {
            anyConstructed<CallServiceRingingStateObserver>().observe(any())
        }
        verify(exactly = 0) {
            anyConstructed<CallServiceEventObserver>().observe(any(), any())
        }
    }

    @Test
    fun `legacy route installs CallService observers`() {
        mockkConstructor(CallServiceRingingStateObserver::class)
        mockkConstructor(CallServiceEventObserver::class)
        every { anyConstructed<CallServiceRingingStateObserver>().observe(any()) } just runs
        every { anyConstructed<CallServiceEventObserver>().observe(any(), any()) } just runs
        val call = mockCall(ServiceRoute.LEGACY_CALL_SERVICE)
        every { mockStreamVideoClient.enableCallNotificationUpdates } returns false

        callService.observeCallForTest(call, mockStreamVideoClient)

        verify(exactly = 1) {
            anyConstructed<CallServiceRingingStateObserver>().observe(any())
        }
        verify(exactly = 1) {
            anyConstructed<CallServiceEventObserver>().observe(any(), any())
        }
    }

    @Test
    fun `undecided route installs CallService observers`() {
        mockkConstructor(CallServiceRingingStateObserver::class)
        mockkConstructor(CallServiceEventObserver::class)
        every { anyConstructed<CallServiceRingingStateObserver>().observe(any()) } just runs
        every { anyConstructed<CallServiceEventObserver>().observe(any(), any()) } just runs
        val call = mockCall(ServiceRoute.UNDECIDED)
        every { mockStreamVideoClient.enableCallNotificationUpdates } returns false

        callService.observeCallForTest(call, mockStreamVideoClient)

        verify(exactly = 1) {
            anyConstructed<CallServiceRingingStateObserver>().observe(any())
        }
        verify(exactly = 1) {
            anyConstructed<CallServiceEventObserver>().observe(any(), any())
        }
    }

    @Test
    fun `dismissing an already-ended incoming call during an active call keeps the active call service running`() {
        callService.attachContext(context)
        val activeCallId = StreamCallId(type = "default", id = "active-call")
        val endedIncomingCallId = StreamCallId(type = "default", id = "ended-incoming-call")
        val activeCall = mockk<Call>(relaxed = true) {
            every { cid } returns activeCallId.cid
            every { id } returns activeCallId.id
        }
        val endedIncomingState = mockk<CallState>(relaxed = true) {
            every { notificationIdFlow } returns MutableStateFlow(null)
        }
        val endedIncomingCall = mockk<Call>(relaxed = true) {
            every { cid } returns endedIncomingCallId.cid
            every { id } returns endedIncomingCallId.id
            every { state } returns endedIncomingState
        }
        val clientState = mockk<ClientState>(relaxed = true) {
            every { this@mockk.activeCall } returns MutableStateFlow(activeCall)
        }
        every { mockStreamVideoClient.state } returns clientState
        every { mockStreamVideoClient.getStreamNotificationDispatcher() } returns mockk(relaxed = true)
        every {
            ContextCompat.checkSelfPermission(any(), Manifest.permission.POST_NOTIFICATIONS)
        } returns PackageManager.PERMISSION_GRANTED
        mockkObject(StreamVideo.Companion)
        every { StreamVideo.instanceOrNull() } returns mockStreamVideoClient

        // 1. Service is currently owned by the active call.
        callService.serviceStateController.setCurrentCallId(activeCallId)

        // 2. An incoming notification for another (already-ended) call arrives while activeCall != null.
        val incomingNotificationId = endedIncomingCallId.getNotificationId(
            NotificationType.Incoming,
        )
        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(incomingNotificationId, Notification())
        assertTrue(
            shadowOf(notificationManager).allNotifications.isNotEmpty(),
        )

        callService.handleNotificationForTest(
            notification = mockNotification,
            notificationId = incomingNotificationId,
            callId = endedIncomingCallId,
            trigger = TRIGGER_INCOMING_CALL,
            call = endedIncomingCall,
        )

        // Active call must still own the service.
        assertEquals(activeCallId, callService.serviceStateController.currentCallId)

        // 3. Call get() reports the incoming call as already ended and removes it.
        callService.removeIncomingCallForTest(endedIncomingCall)

        // Active call service remains untouched and only the incoming notification is cancelled.
        assertEquals(activeCallId, callService.serviceStateController.currentCallId)
        assertFalse(shadowOf(callService).isStoppedBySelf)
        assertNull(shadowOf(notificationManager).getNotification(incomingNotificationId))
    }

    @Test
    fun `isIntentForExpiredCall treats an uncached call as expired without creating it`() {
        mockkObject(StreamVideo.Companion)
        every { StreamVideo.instanceOrNull() } returns mockStreamVideoClient
        every { mockStreamVideoClient.findCall(testCallId.type, testCallId.id) } returns null

        val intent = Intent().apply {
            putExtra(INTENT_EXTRA_CALL_CID, testCallId)
            putExtra(EXTRA_STOP_SERVICE, true)
        }

        val result = callService.onStartCommand(intent, 0, 1)

        assertEquals(android.app.Service.START_NOT_STICKY, result)
        verify(exactly = 1) { mockStreamVideoClient.findCall(testCallId.type, testCallId.id) }
        verify(exactly = 0) { mockStreamVideoClient.call(any(), any()) }
    }

    @Test
    fun `isIntentForExpiredCall returns false when a cached call is still ringing`() {
        val ringingState = mockk<CallState>(relaxed = true) {
            every { ringingState } returns MutableStateFlow<RingingState>(RingingState.Incoming())
        }
        val cachedCall = mockk<Call>(relaxed = true) {
            every { state } returns ringingState
        }
        mockkObject(StreamVideo.Companion)
        every { StreamVideo.instanceOrNull() } returns mockStreamVideoClient
        every { mockStreamVideoClient.findCall(testCallId.type, testCallId.id) } returns cachedCall

        val intent = Intent().apply {
            putExtra(INTENT_EXTRA_CALL_CID, testCallId)
            putExtra(EXTRA_STOP_SERVICE, true)
        }

        assertFalse(callService.isIntentForExpiredCallForTest(intent))
        verify(exactly = 0) { mockStreamVideoClient.call(any(), any()) }
    }

    @Test
    fun `TRIGGER_REMOVE_INCOMING_CALL cancels notification without creating an uncached call`() {
        callService.attachContext(context)
        mockkObject(StreamVideo.Companion)
        every { StreamVideo.instanceOrNull() } returns mockStreamVideoClient
        every { mockStreamVideoClient.findCall(testCallId.type, testCallId.id) } returns null

        val incomingNotificationId = testCallId.getNotificationId(NotificationType.Incoming)
        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(incomingNotificationId, Notification())

        val intent = Intent().apply {
            putExtra(INTENT_EXTRA_CALL_CID, testCallId)
            putExtra(TRIGGER_KEY, TRIGGER_REMOVE_INCOMING_CALL)
        }

        val result = callService.onStartCommand(intent, 0, 1)

        assertEquals(android.app.Service.START_NOT_STICKY, result)
        assertNull(shadowOf(notificationManager).getNotification(incomingNotificationId))
        verify(exactly = 1) { mockStreamVideoClient.findCall(testCallId.type, testCallId.id) }
        verify(exactly = 0) { mockStreamVideoClient.call(any(), any()) }
    }

    private fun mockCall(route: ServiceRoute): Call {
        val callState = mockk<CallState>(relaxed = true) {
            every { serviceRoute } returns MutableStateFlow(route)
        }
        return mockk(relaxed = true) {
            every { state } returns callState
        }
    }
}

internal fun CallService.attachContext(context: Context) {
    val method = ContextWrapper::class.java.getDeclaredMethod(
        "attachBaseContext",
        Context::class.java,
    )
    method.isAccessible = true
    method.invoke(this, context)
}

private fun CallService.observeCallForTest(call: Call, client: StreamVideoClient) {
    val method = CallService::class.java.getDeclaredMethod(
        "observeCall",
        Call::class.java,
        StreamVideoClient::class.java,
    )
    method.isAccessible = true
    method.invoke(this, call, client)
}

private fun CallService.handleNotificationForTest(
    notification: Notification?,
    notificationId: Int,
    callId: StreamCallId,
    trigger: String,
    call: Call,
): CallServiceHandleNotificationResult {
    val method = CallService::class.java.getDeclaredMethod(
        "handleNotification",
        Notification::class.java,
        Int::class.javaPrimitiveType,
        StreamCallId::class.java,
        String::class.java,
        Call::class.java,
    )
    method.isAccessible = true
    return method.invoke(
        this,
        notification,
        notificationId,
        callId,
        trigger,
        call,
    ) as CallServiceHandleNotificationResult
}

private fun CallService.removeIncomingCallForTest(call: Call) {
    val method = CallService::class.java.getDeclaredMethod(
        "removeIncomingCall",
        Call::class.java,
    )
    method.isAccessible = true
    method.invoke(this, call)
}

private fun CallService.isIntentForExpiredCallForTest(intent: Intent?): Boolean {
    val method = CallService::class.java.getDeclaredMethod(
        "isIntentForExpiredCall",
        Intent::class.java,
    )
    method.isAccessible = true
    return method.invoke(this, intent) as Boolean
}
