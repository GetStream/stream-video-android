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

package io.getstream.video.android.core.notifications.handlers

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.getstream.android.push.permissions.NotificationPermissionHandler
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.ClientState
import io.getstream.video.android.core.IncomingRingtoneOwner
import io.getstream.video.android.core.RingingState
import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.call.CallBusyHandler
import io.getstream.video.android.core.notifications.DefaultStreamIntentResolver
import io.getstream.video.android.core.notifications.NotificationType
import io.getstream.video.android.core.notifications.StreamIntentResolver
import io.getstream.video.android.core.notifications.dispatchers.NotificationDispatcher
import io.getstream.video.android.core.notifications.internal.service.CallService
import io.getstream.video.android.core.notifications.internal.service.CallServiceConfig
import io.getstream.video.android.core.notifications.internal.service.CallServiceConfigRegistry
import io.getstream.video.android.core.notifications.internal.service.ServiceLauncher
import io.getstream.video.android.core.utils.isAndroid17OrHigher
import io.getstream.video.android.model.StreamCallId
import io.mockk.MockKAnnotations
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.impl.annotations.MockK
import io.mockk.impl.annotations.RelaxedMockK
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

/**
 * Skeleton test for StreamDefaultNotificationHandler.
 * Mocks all constructor dependencies to make it testable.
 */
class StreamDefaultNotificationHandlerTest {

    @MockK
    lateinit var mockApplication: Application

    @MockK
    lateinit var mockNotificationManager: NotificationManagerCompat

    @MockK
    lateinit var mockNotificationPermissionHandler: NotificationPermissionHandler

    @MockK
    lateinit var mockIntentResolver: StreamIntentResolver

    @MockK
    lateinit var mockInitialInterceptor: StreamNotificationBuilderInterceptors

    @MockK
    lateinit var mockUpdateInterceptor: StreamNotificationUpdateInterceptors

    @MockK
    lateinit var notificationDispatcher: NotificationDispatcher

    @MockK
    lateinit var mockCall: Call

    @MockK
    lateinit var mockCallState: CallState

    @MockK
    lateinit var mockPendingIntent: PendingIntent

    @MockK
    lateinit var payload: Map<String, Any?>

    private lateinit var testCallId: StreamCallId
    private lateinit var testHandler: StreamDefaultNotificationHandler

    @RelaxedMockK
    internal lateinit var callBusyHandler: CallBusyHandler

    private lateinit var serviceLauncher: ServiceLauncher

    @Before
    fun setUp2() {
        MockKAnnotations.init(this, relaxUnitFun = true, relaxed = true)

        testCallId = StreamCallId(type = "default", id = "test-call-123")

        // StreamVideo
        mockkObject(StreamVideo)
        val mockStreamVideo = mockk<StreamVideoClient>(relaxed = true)
        val mockState = mockk<ClientState>(relaxed = true)
        val mockCallConfigRegistry = mockk<CallServiceConfigRegistry>(relaxed = true)
        val mockCallServiceConfig = mockk<CallServiceConfig>(relaxed = true)
        every { StreamVideo.instance() } returns mockStreamVideo
        every { mockStreamVideo.context } returns mockApplication
        every { mockStreamVideo.state } returns mockState
        serviceLauncher = mockk(relaxed = true)
        every { mockState.serviceLauncher } returns serviceLauncher
        every {
            serviceLauncher.showIncomingCall(any(), any(), any(), any(), any(), any())
        } answers {
            arg<() -> Notification?>(5)()
            Unit
        }
        every { mockState.callConfigRegistry } returns mockCallConfigRegistry
        every { mockStreamVideo.callServiceConfigRegistry } returns mockCallConfigRegistry
        every { mockCallConfigRegistry.get(any()) } returns mockCallServiceConfig
        every { mockCallServiceConfig.runCallServiceInForeground } returns true
        every { mockStreamVideo.callBusyHandler } returns callBusyHandler

        // Mock NotificationCompat.Builder to avoid Android framework issues
        mockkConstructor(NotificationCompat.Builder::class)
        val mockNotificationBuilder = mockk<NotificationCompat.Builder>(relaxed = true)
        val mockNotification = mockk<Notification>(relaxed = true)

        every { anyConstructed<NotificationCompat.Builder>().build() } returns mockNotification
        every {
            anyConstructed<NotificationCompat.Builder>().setContentTitle(any())
        } returns mockNotificationBuilder
        every {
            anyConstructed<NotificationCompat.Builder>().setContentText(any())
        } returns mockNotificationBuilder
        every {
            anyConstructed<NotificationCompat.Builder>().setSmallIcon(any<Int>())
        } returns mockNotificationBuilder
        every {
            anyConstructed<NotificationCompat.Builder>().setContentIntent(any())
        } returns mockNotificationBuilder
        every {
            anyConstructed<NotificationCompat.Builder>().addAction(
                any(),
                any(),
                any(),
            )
        } returns mockNotificationBuilder
        every {
            anyConstructed<NotificationCompat.Builder>().setCategory(any())
        } returns mockNotificationBuilder
        every {
            anyConstructed<NotificationCompat.Builder>().setPriority(any())
        } returns mockNotificationBuilder
        every {
            anyConstructed<NotificationCompat.Builder>().setAutoCancel(any())
        } returns mockNotificationBuilder
        every {
            anyConstructed<NotificationCompat.Builder>().setOngoing(any())
        } returns mockNotificationBuilder
        every {
            anyConstructed<NotificationCompat.Builder>().setChannelId(any())
        } returns mockNotificationBuilder
        every { anyConstructed<NotificationCompat.Builder>().build() } returns mockk(relaxed = true)

        // Basic mocks
        every { mockApplication.applicationContext } returns mockApplication
        every { mockApplication.getString(any()) } returns "Test String"
        every { mockApplication.getString(any(), any()) } returns "Test String with param"
        every { mockApplication.applicationInfo } returns mockk(relaxed = true)
        every {
            mockApplication.getSystemService(Context.NOTIFICATION_SERVICE)
        } returns mockk<NotificationManager>(relaxed = true)

        // Mock call state
        every { mockCall.cid } returns "default:test-call-123"
        every { mockCall.state } returns mockCallState
        every { mockCall.state.createdBy } returns MutableStateFlow(null)
        every { mockCallState.ringingState } returns MutableStateFlow(RingingState.Incoming())
        every { mockCall.state.incomingRingtoneOwner.value } returns IncomingRingtoneOwner.Legacy
        every { mockCallState.members } returns MutableStateFlow(emptyList())
        every { mockCallState.remoteParticipants } returns MutableStateFlow(emptyList())
        every { mockCallState.atomicNotification } returns java.util.concurrent.atomic.AtomicReference(null)

        mockkStatic(NotificationCompat.Builder::class)
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `onRingingCall does nothing when caller is busy`() {
        // Given
        val callDisplayName = "John Doe"

        every { callBusyHandler.isBusyWithAnotherCall(testCallId.cid, any()) } returns true

        testHandler = StreamDefaultNotificationHandler(
            application = mockApplication,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
        )

        // When
        testHandler.onRingingCall(testCallId, callDisplayName, payload)

        // Then — NOTHING downstream should execute
        verify(exactly = 0) {
            mockIntentResolver.searchIncomingCallPendingIntent(any(), any(), any())
        }
        unmockkObject(StreamVideo)
    }

    @Test
    fun `onRingingCall shows incoming call notification when caller is not busy with comprehensive verification`() {
        // Given
        val callDisplayName = "John Doe"
        val notificationProvider = slot<() -> Notification?>()
        every { callBusyHandler.isBusyWithAnotherCall(testCallId.cid, any()) } returns false
        every {
            serviceLauncher.showIncomingCall(
                callId = testCallId,
                callDisplayName = callDisplayName,
                callServiceConfiguration = any(),
                isVideo = any(),
                payload = payload,
                notificationProvider = capture(notificationProvider),
            )
        } returns Unit
        // Mock intent resolver calls
        every {
            mockIntentResolver.searchIncomingCallPendingIntent(testCallId, payload = payload)
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchAcceptCallPendingIntent(testCallId, payload = payload)
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchRejectCallPendingIntent(testCallId, payload = payload)
        } returns mockPendingIntent

        // Mock interceptor call
        every {
            mockInitialInterceptor.onBuildIncomingCallNotification(
                any(), any(), any(), any(), any(), any(), payload,
            )
        } returns mockk<NotificationCompat.Builder>(relaxed = true)

        testHandler = StreamDefaultNotificationHandler(
            application = mockApplication,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
        )

        // When
        testHandler.onRingingCall(testCallId, callDisplayName, payload)
        notificationProvider.captured()

        // Then - Verify all intent resolver calls
        verify { mockIntentResolver.searchIncomingCallPendingIntent(testCallId, payload = payload) }
        verify { mockIntentResolver.searchAcceptCallPendingIntent(testCallId, payload = payload) }
        verify { mockIntentResolver.searchRejectCallPendingIntent(testCallId, payload = payload) }

        // Verify interceptor is called with correct parameters
        verify {
            mockInitialInterceptor.onBuildIncomingCallNotification(
                any(), // context
                mockPendingIntent, // content intent
                mockPendingIntent, // accept intent
                mockPendingIntent, // reject intent
                callDisplayName, // caller name
                true, // with actions
                payload = payload,
            )
        }

        // Verify notification manager is called to show notification
        verify {
            mockNotificationManager.createNotificationChannel(
                any<NotificationChannelCompat>(),
            )
        }
    }

    @Test
    fun `Android 17 incoming notification uses separate full screen and content intents`() {
        mockkStatic("io.getstream.video.android.core.utils.AndroidVersionCodesKt")
        every { isAndroid17OrHigher() } returns true
        val streamVideo = mockk<StreamVideoClient>(relaxed = true)
        every { StreamVideo.instanceOrNull() } returns streamVideo
        every { streamVideo.call(testCallId.type, testCallId.id) } returns mockCall
        every {
            mockCall.state.incomingRingtoneOwner.value
        } returns IncomingRingtoneOwner.Notification
        val audioAttributesBuilder = mockk<AudioAttributes.Builder>(relaxed = true)
        mockkConstructor(AudioAttributes.Builder::class)
        every {
            anyConstructed<AudioAttributes.Builder>().setUsage(any())
        } returns audioAttributesBuilder
        every {
            audioAttributesBuilder.setContentType(any())
        } returns audioAttributesBuilder
        every {
            audioAttributesBuilder.build()
        } returns mockk(relaxed = true)
        val contentPendingIntent = mockk<PendingIntent>()
        val fullScreenPendingIntent = mockk<PendingIntent>()
        val defaultIntentResolver = mockk<DefaultStreamIntentResolver>(relaxed = true)
        every {
            defaultIntentResolver.searchIncomingCallPendingIntent(
                testCallId,
                payload = payload,
            )
        } returns contentPendingIntent
        every {
            defaultIntentResolver.searchIncomingCallFullScreenPendingIntent(
                testCallId,
                payload = payload,
            )
        } returns fullScreenPendingIntent
        every {
            defaultIntentResolver.searchAcceptCallPendingIntent(
                testCallId,
                payload = payload,
            )
        } returns mockPendingIntent
        every {
            defaultIntentResolver.searchRejectCallPendingIntent(
                testCallId,
                payload = payload,
            )
        } returns mockPendingIntent
        every {
            mockInitialInterceptor.onBuildIncomingCallNotification(
                any(),
                fullScreenPendingIntent,
                mockPendingIntent,
                mockPendingIntent,
                "John Doe",
                true,
                payload,
            )
        } answers { firstArg() }
        testHandler = StreamDefaultNotificationHandler(
            application = mockApplication,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = defaultIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
        )

        testHandler.getRingingCallNotification(
            ringingState = RingingState.Incoming(),
            callId = testCallId,
            callDisplayName = "John Doe",
            shouldHaveContentIntent = true,
            payload = payload,
        )

        verify {
            anyConstructed<NotificationCompat.Builder>().setFullScreenIntent(
                fullScreenPendingIntent,
                true,
            )
        }
        verify {
            anyConstructed<NotificationCompat.Builder>().setContentIntent(contentPendingIntent)
        }
    }

    @Test
    fun `incoming notification falls back to content intent when full screen intent is unavailable`() {
        val streamVideo = mockk<StreamVideoClient>(relaxed = true)
        every { StreamVideo.instanceOrNull() } returns streamVideo
        every { streamVideo.call(testCallId.type, testCallId.id) } returns mockCall
        every {
            mockCall.state.incomingRingtoneOwner.value
        } returns IncomingRingtoneOwner.Notification
        val audioAttributesBuilder = mockk<AudioAttributes.Builder>(relaxed = true)
        mockkConstructor(AudioAttributes.Builder::class)
        every {
            anyConstructed<AudioAttributes.Builder>().setUsage(any())
        } returns audioAttributesBuilder
        every {
            audioAttributesBuilder.setContentType(any())
        } returns audioAttributesBuilder
        every {
            audioAttributesBuilder.build()
        } returns mockk(relaxed = true)
        val contentPendingIntent = mockk<PendingIntent>()
        val defaultIntentResolver = mockk<DefaultStreamIntentResolver>(relaxed = true)
        every {
            defaultIntentResolver.searchIncomingCallPendingIntent(
                testCallId,
                payload = payload,
            )
        } returns contentPendingIntent
        every {
            defaultIntentResolver.searchIncomingCallFullScreenPendingIntent(
                testCallId,
                payload = payload,
            )
        } returns null
        every {
            defaultIntentResolver.searchAcceptCallPendingIntent(
                testCallId,
                payload = payload,
            )
        } returns mockPendingIntent
        every {
            defaultIntentResolver.searchRejectCallPendingIntent(
                testCallId,
                payload = payload,
            )
        } returns mockPendingIntent
        every {
            mockInitialInterceptor.onBuildIncomingCallNotification(
                any(),
                contentPendingIntent,
                mockPendingIntent,
                mockPendingIntent,
                "John Doe",
                true,
                payload,
            )
        } answers { firstArg() }
        testHandler = StreamDefaultNotificationHandler(
            application = mockApplication,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = defaultIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
        )

        testHandler.getRingingCallNotification(
            ringingState = RingingState.Incoming(),
            callId = testCallId,
            callDisplayName = "John Doe",
            shouldHaveContentIntent = true,
            payload = payload,
        )

        verify {
            anyConstructed<NotificationCompat.Builder>().setFullScreenIntent(
                contentPendingIntent,
                true,
            )
        }
        verify {
            anyConstructed<NotificationCompat.Builder>().setContentIntent(contentPendingIntent)
        }
    }

    @Test
    fun `legacy ringtone owner invokes only legacy incoming notification overload`() {
        val streamVideo = mockk<StreamVideoClient>(relaxed = true)
        every { StreamVideo.instanceOrNull() } returns streamVideo
        every { streamVideo.call(testCallId.type, testCallId.id) } returns mockCall
        every {
            mockCall.state.incomingRingtoneOwner.value
        } returns IncomingRingtoneOwner.Legacy
        every {
            mockIntentResolver.searchIncomingCallPendingIntent(testCallId, payload = payload)
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchAcceptCallPendingIntent(testCallId, payload = payload)
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchRejectCallPendingIntent(testCallId, payload = payload)
        } returns mockPendingIntent
        val expectedNotification = mockk<Notification>()
        var legacyOverloadCalls = 0
        var notificationOwnedOverloadCalls = 0
        testHandler = object : StreamDefaultNotificationHandler(
            application = mockApplication,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
        ) {
            override fun getIncomingCallNotification(
                fullScreenPendingIntent: PendingIntent,
                acceptCallPendingIntent: PendingIntent,
                rejectCallPendingIntent: PendingIntent,
                callerName: String?,
                shouldHaveContentIntent: Boolean,
                payload: Map<String, Any?>,
            ): Notification {
                legacyOverloadCalls++
                return expectedNotification
            }

            override fun getNotificationOwnedIncomingCallNotification(
                streamCallId: StreamCallId,
                ringingState: RingingState.Incoming,
                fullScreenPendingIntent: PendingIntent,
                contentPendingIntent: PendingIntent,
                acceptCallPendingIntent: PendingIntent,
                rejectCallPendingIntent: PendingIntent,
                callerName: String?,
                shouldHaveContentIntent: Boolean,
                payload: Map<String, Any?>,
            ): Notification {
                notificationOwnedOverloadCalls++
                return expectedNotification
            }
        }

        val result = testHandler.getRingingCallNotification(
            ringingState = RingingState.Incoming(),
            callId = testCallId,
            callDisplayName = "John Doe",
            shouldHaveContentIntent = true,
            payload = payload,
        )

        assertSame(expectedNotification, result)
        assertEquals(1, legacyOverloadCalls)
        assertEquals(0, notificationOwnedOverloadCalls)
    }

    @Test
    fun `notification ringtone owner invokes only notification owned incoming notification overload`() {
        val streamVideo = mockk<StreamVideoClient>(relaxed = true)
        every { StreamVideo.instanceOrNull() } returns streamVideo
        every { streamVideo.call(testCallId.type, testCallId.id) } returns mockCall
        every {
            mockCall.state.incomingRingtoneOwner.value
        } returns IncomingRingtoneOwner.Notification
        every {
            mockIntentResolver.searchIncomingCallPendingIntent(testCallId, payload = payload)
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchAcceptCallPendingIntent(testCallId, payload = payload)
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchRejectCallPendingIntent(testCallId, payload = payload)
        } returns mockPendingIntent
        val expectedNotification = mockk<Notification>()
        var legacyOverloadCalls = 0
        var notificationOwnedOverloadCalls = 0
        testHandler = object : StreamDefaultNotificationHandler(
            application = mockApplication,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
        ) {
            override fun getIncomingCallNotification(
                fullScreenPendingIntent: PendingIntent,
                acceptCallPendingIntent: PendingIntent,
                rejectCallPendingIntent: PendingIntent,
                callerName: String?,
                shouldHaveContentIntent: Boolean,
                payload: Map<String, Any?>,
            ): Notification {
                legacyOverloadCalls++
                return expectedNotification
            }

            override fun getNotificationOwnedIncomingCallNotification(
                streamCallId: StreamCallId,
                ringingState: RingingState.Incoming,
                fullScreenPendingIntent: PendingIntent,
                contentPendingIntent: PendingIntent,
                acceptCallPendingIntent: PendingIntent,
                rejectCallPendingIntent: PendingIntent,
                callerName: String?,
                shouldHaveContentIntent: Boolean,
                payload: Map<String, Any?>,
            ): Notification {
                notificationOwnedOverloadCalls++
                return expectedNotification
            }
        }

        val result = testHandler.getRingingCallNotification(
            ringingState = RingingState.Incoming(),
            callId = testCallId,
            callDisplayName = "John Doe",
            shouldHaveContentIntent = true,
            payload = payload,
        )

        assertSame(expectedNotification, result)
        assertEquals(0, legacyOverloadCalls)
        assertEquals(1, notificationOwnedOverloadCalls)
    }

    @Test
    fun `onMissedCall creates and shows missed call notification`() {
        // Given
        val callDisplayName = "Jane Smith"
        val mockkApp = mockk<Application>(relaxed = true)
        val mockMissedChannelInfo = mockk<StreamNotificationChannelInfo>(relaxed = true)

        // Mock intent resolver calls
        every {
            mockIntentResolver.searchMissedCallPendingIntent(
                testCallId,
                any(),
                payload,
            )
        } returns mockPendingIntent

        // Mock interceptor call
        every {
            mockInitialInterceptor.onBuildMissedCallNotification(any(), any(), payload)
        } returns mockk<NotificationCompat.Builder>(relaxed = true)

        testHandler = StreamDefaultNotificationHandler(
            application = mockkApp,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
            permissionChecker = { _, _ -> PackageManager.PERMISSION_GRANTED },
        )

        // When
        testHandler.onMissedCall(testCallId, callDisplayName, payload)

        // Then - Verify intent resolver call with correct notification ID
        val notificationId = testCallId.getNotificationId(NotificationType.Missed)
        verify {
            mockIntentResolver.searchMissedCallPendingIntent(
                testCallId,
                notificationId,
                payload,
            )
        }

        // Verify interceptor is called with correct parameters
        verify {
            mockInitialInterceptor.onBuildMissedCallNotification(
                any(), // context
                callDisplayName, // caller name
                payload,
            )
        }

        verify {
            mockNotificationManager.cancel(
                testCallId.getNotificationId(NotificationType.Incoming),
            )
        }
        // Verify notification manager is called to show notification
        verify { mockNotificationManager.notify(notificationId, any()) }
    }

    @Test
    fun `onMissedCall falls back to default intent when specific intent not found`() {
        // Given
        val callDisplayName = "Bob Wilson"
        val mockkApp = mockk<Application>(relaxed = true)
        val mockMissedChannelInfo = mockk<StreamNotificationChannelInfo>(relaxed = true)

        // Mock intent resolver calls - return null for specific intent, then default
        every { mockIntentResolver.searchMissedCallPendingIntent(testCallId, any(), payload) } returns null
        every { mockIntentResolver.getDefaultPendingIntent(payload) } returns mockPendingIntent

        // Mock notification channels
        every { mockMissedChannelInfo.id } returns "missed_call_channel"

        // Mock interceptor call
        every {
            mockInitialInterceptor.onBuildMissedCallNotification(any(), any(), payload)
        } returns mockk<NotificationCompat.Builder>(relaxed = true)

        testHandler = StreamDefaultNotificationHandler(
            application = mockkApp,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
            permissionChecker = { _, _ -> PackageManager.PERMISSION_GRANTED },
        )

        // When
        testHandler.onMissedCall(testCallId, callDisplayName, payload)
        val notificationId = testCallId.getNotificationId(NotificationType.Missed)

        // Then - Verify fallback to default intent
        verify {
            mockIntentResolver.searchMissedCallPendingIntent(
                testCallId,
                notificationId,
                payload,
            )
        }
        verify { mockIntentResolver.getDefaultPendingIntent(payload) }

        // Verify interceptor is called with default intent
        verify {
            mockInitialInterceptor.onBuildMissedCallNotification(
                any(), // context
                callDisplayName, // caller name
                payload,
            )
        }

        // Verify notification manager is called
        verify { mockNotificationManager.notify(notificationId, any()) }
    }

    @Test
    fun `onNotification creates general notification`() {
        // Given
        val callDisplayName = "Alice Johnson"
        val mockkApp = mockk<Application>(relaxed = true)

        // Mock intent resolver calls
        every {
            mockIntentResolver.searchNotificationCallPendingIntent(
                testCallId,
                any(),
                any(),
            )
        } returns mockPendingIntent

        testHandler = StreamDefaultNotificationHandler(
            application = mockkApp,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
            permissionChecker = { _, _ -> PackageManager.PERMISSION_GRANTED },
        )

        // When
        testHandler.onNotification(testCallId, callDisplayName, payload)

        // Then - Verify intent resolver call with correct notification ID
        verify {
            mockIntentResolver.searchNotificationCallPendingIntent(
                testCallId,
                testCallId.hashCode(),
                payload,
            )
        }

        // Verify notification manager is called to show notification
        verify { mockNotificationManager.notify(testCallId.hashCode(), any()) }
    }

    @Test
    fun `onLiveCall creates live call notification`() {
        // Given
        val callDisplayName = "Charlie Brown"
        val mockkApp = mockk<Application>(relaxed = true)

        // Mock intent resolver calls
        every {
            mockIntentResolver.searchLiveCallPendingIntent(
                testCallId,
                any(),
                any(),
            )
        } returns mockPendingIntent

        testHandler = StreamDefaultNotificationHandler(
            application = mockkApp,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
            permissionChecker = { _, _ -> PackageManager.PERMISSION_GRANTED },
        )

        // When
        testHandler.onLiveCall(testCallId, callDisplayName, payload)

        // Then - Verify intent resolver call with correct notification ID
        verify {
            mockIntentResolver.searchLiveCallPendingIntent(
                testCallId,
                testCallId.hashCode(),
                payload,
            )
        }

        // Verify notification manager is called to show notification
        verify { mockNotificationManager.notify(testCallId.hashCode(), any()) }
    }

    // ========== onUpdate Tests (Suspending Methods) ==========

    @Test
    fun `onCallNotificationUpdate handles incoming ringing state`() = runTest {
        // Given
        val mockkApp = mockk<Application>(relaxed = true)
        every { mockCall.state.ringingState } returns MutableStateFlow(RingingState.Incoming())
        every { mockCall.state.members } returns MutableStateFlow(emptyList())
        every { mockCall.state.remoteParticipants } returns MutableStateFlow(emptyList())
        every { mockCallState.ringingState } returns MutableStateFlow(RingingState.Incoming())
        every {
            mockIntentResolver.searchIncomingCallPendingIntent(any(), any(), payload)
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchAcceptCallPendingIntent(any(), any(), payload)
        } returns mockPendingIntent
        every { mockIntentResolver.searchRejectCallPendingIntent(any(), any()) } returns mockPendingIntent
        every {
            mockInitialInterceptor.onBuildIncomingCallNotification(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                payload,
            )
        } returns mockk(relaxed = true)
        coEvery {
            mockUpdateInterceptor.onUpdateIncomingCallNotification(
                any(),
                any(),
                any(),
            )
        } returns mockk(relaxed = true)

        testHandler = StreamDefaultNotificationHandler(
            application = mockkApp,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
            notificationDispatcher = notificationDispatcher,
            permissionChecker = { _, _ -> PackageManager.PERMISSION_GRANTED },
        )

        // When
        val result = testHandler.onCallNotificationUpdate(mockCall)

        // Then
        coVerify { mockUpdateInterceptor.onUpdateIncomingCallNotification(any(), any(), mockCall) }
    }

    @Test
    fun `onCallNotificationUpdate handles Active state with participants`() = runTest {
        // Given
        val mockkApp = mockk<Application>(relaxed = true)
        every { mockCall.state.members } returns MutableStateFlow(emptyList())
        every { mockCall.state.remoteParticipants } returns MutableStateFlow(emptyList())
        every { mockCall.state.ringingState } returns MutableStateFlow(RingingState.Active)
        every { mockCallState.ringingState } returns MutableStateFlow(RingingState.Active)
        every { mockCallState.remoteParticipants } returns MutableStateFlow(
            listOf(
                mockk(),
                mockk(),
            ),
        ) // 2 participants
        every {
            mockIntentResolver.searchOutgoingCallPendingIntent(any(), payload = payload)
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchEndCallPendingIntent(any(), payload = payload)
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchOngoingCallPendingIntent(
                any(),
                any(),
                payload,
            )
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchRejectCallPendingIntent(any(), payload = payload)
        } returns mockPendingIntent
        every {
            mockInitialInterceptor.onBuildOngoingCallNotification(
                any(),
                any(),
                any(),
                any(),
                any(),
                payload = payload,
            )
        } returns mockk(relaxed = true)
        coEvery {
            mockUpdateInterceptor.onUpdateOngoingCallNotification(
                any(),
                any(),
                any(),
            )
        } returns mockk(relaxed = true)

        testHandler = StreamDefaultNotificationHandler(
            application = mockkApp,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
            permissionChecker = { _, _ -> PackageManager.PERMISSION_GRANTED },
        )

        // When
        val result = testHandler.onCallNotificationUpdate(mockCall)

        // Then
        coVerify { mockUpdateInterceptor.onUpdateOngoingCallNotification(any(), any(), any()) }
    }

    @Test
    fun `onCallNotificationUpdate returns null for idle state with no participants`() = runTest {
        // Given
        val mockkApp = mockk<Application>(relaxed = true)
        every { mockCallState.ringingState } returns MutableStateFlow(RingingState.Idle)
        every { mockCallState.remoteParticipants } returns MutableStateFlow(emptyList()) // No participants
        every { mockCallState.members } returns MutableStateFlow(emptyList())

        every { mockCall.state.ringingState } returns MutableStateFlow(RingingState.Idle)
        every { mockCall.state.members } returns MutableStateFlow(emptyList())
        every { mockCall.state.remoteParticipants } returns MutableStateFlow(emptyList())

        testHandler = StreamDefaultNotificationHandler(
            application = mockkApp,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
            permissionChecker = { _, _ -> PackageManager.PERMISSION_GRANTED },
        )

        // When
        val result = testHandler.onCallNotificationUpdate(mockCall)

        // Then
        assertNull(result)
    }

    @Test
    fun `updateIncomingCallNotification calls interceptor with correct parameters`() = runTest {
        // Given
        val callDisplayName = "Henry Wilson"
        val mockkApp = mockk<Application>(relaxed = true)
        every {
            mockIntentResolver.searchIncomingCallPendingIntent(any(), payload = payload)
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchAcceptCallPendingIntent(any(), payload = payload)
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchRejectCallPendingIntent(any(), payload = payload)
        } returns mockPendingIntent
        coEvery {
            mockUpdateInterceptor.onUpdateIncomingCallNotification(
                any(),
                any(),
                any(),
            )
        } returns mockk(relaxed = true)
        every {
            mockInitialInterceptor.onBuildIncomingCallNotification(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                payload = payload,
            )
        } returns mockk(relaxed = true)

        every { mockCall.state.members } returns MutableStateFlow(emptyList())
        every { mockCall.state.remoteParticipants } returns MutableStateFlow(emptyList())
        every { mockCall.state.ringingState } returns MutableStateFlow(RingingState.Incoming())

        testHandler = StreamDefaultNotificationHandler(
            application = mockkApp,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
            permissionChecker = { _, _ -> PackageManager.PERMISSION_GRANTED },
        )

        // When
        val result = testHandler.updateIncomingCallNotification(mockCall, callDisplayName)

        // Then
        coVerify {
            mockUpdateInterceptor.onUpdateIncomingCallNotification(
                any(),
                callDisplayName,
                mockCall,
            )
        }
    }

    @Test
    fun `updateOngoingCallNotification calls interceptor with correct parameters`() = runTest {
        // Given
        val callDisplayName = "Ivy Chen"
        val mockkApp = mockk<Application>(relaxed = true)

        every {
            mockIntentResolver.searchOutgoingCallPendingIntent(any(), payload = payload)
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchEndCallPendingIntent(any(), payload = payload)
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchOngoingCallPendingIntent(
                any(),
                any(),
                payload = payload,
            )
        } returns mockPendingIntent
        coEvery {
            mockUpdateInterceptor.onUpdateOngoingCallNotification(
                any(),
                any(),
                any(),
            )
        } returns mockk()
        every {
            mockIntentResolver.searchOngoingCallPendingIntent(
                any(),
                any(),
                payload = payload,
            )
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchRejectCallPendingIntent(any(), payload = payload)
        } returns mockPendingIntent
        every {
            mockInitialInterceptor.onBuildOngoingCallNotification(
                any(),
                any(),
                any(),
                any(),
                any(),
                payload = payload,
            )
        } returns mockk(relaxed = true)
        coEvery {
            mockUpdateInterceptor.onUpdateOngoingCallNotification(
                any(),
                any(),
                any(),
            )
        } returns mockk(relaxed = true)

        every { mockCall.state.members } returns MutableStateFlow(emptyList())
        every { mockCall.state.remoteParticipants } returns MutableStateFlow(emptyList())

        testHandler = StreamDefaultNotificationHandler(
            application = mockkApp,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
            permissionChecker = { _, _ -> PackageManager.PERMISSION_GRANTED },
        )

        // When
        val result = testHandler.updateOngoingCallNotification(mockCall, callDisplayName)

        // Then
        coVerify {
            mockUpdateInterceptor.onUpdateOngoingCallNotification(
                any(),
                callDisplayName,
                mockCall,
            )
        }
    }

    // ========== getXYZNotification Tests ==========

    @Test
    fun `getMissedCallNotification returns notification with correct properties`() {
        // Given
        val callDisplayName = "Carol Davis"
        val mockkApp = mockk<Application>(relaxed = true)
        val mockMissedChannelInfo = mockk<StreamNotificationChannelInfo>(relaxed = true)

        // Mock intent resolver calls
        every {
            mockIntentResolver.searchMissedCallPendingIntent(testCallId, any(), payload = payload)
        } returns mockPendingIntent

        // Mock interceptor call
        every {
            mockInitialInterceptor.onBuildMissedCallNotification(any(), any(), payload = payload)
        } returns mockk<NotificationCompat.Builder>(relaxed = true)

        testHandler = StreamDefaultNotificationHandler(
            application = mockkApp,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
            permissionChecker = { _, _ -> PackageManager.PERMISSION_GRANTED },
        )

        // When
        val result = testHandler.getMissedCallNotification(
            testCallId,
            callDisplayName,
            payload = payload,
        )

        // Then
        assertNotNull(result)
        verify {
            mockInitialInterceptor.onBuildMissedCallNotification(
                any(), // context
                callDisplayName, // caller name
                payload = payload,
            )
        }
    }

    @Test
    fun `getMissedCallNotification handles null callDisplayName`() {
        // Given
        val mockkApp = mockk<Application>(relaxed = true)
        val mockMissedChannelInfo = mockk<StreamNotificationChannelInfo>(relaxed = true)

        // Mock intent resolver calls
        every {
            mockIntentResolver.searchMissedCallPendingIntent(testCallId, any(), payload = payload)
        } returns mockPendingIntent

        // Mock interceptor call
        every {
            mockInitialInterceptor.onBuildMissedCallNotification(any(), any(), payload = payload)
        } returns mockk<NotificationCompat.Builder>(relaxed = true)

        testHandler = StreamDefaultNotificationHandler(
            application = mockkApp,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
            permissionChecker = { _, _ -> PackageManager.PERMISSION_GRANTED },
        )

        // When
        val result = testHandler.getMissedCallNotification(testCallId, null, payload = payload)

        // Then
        assertNotNull(result)
        verify {
            mockInitialInterceptor.onBuildMissedCallNotification(
                any(), // context
                null, // null caller name
                payload = payload,
            )
        }
    }

    @Test
    fun `getRingingCallNotification returns incoming call notification for incoming state`() {
        // Given
        val callDisplayName = "David Brown"
        val ringingState = RingingState.Incoming()
        val mockkApp = mockk<Application>(relaxed = true)
        val mockIncomingChannelInfo = mockk<StreamNotificationChannelInfo>(relaxed = true)

        every {
            mockIntentResolver.searchIncomingCallPendingIntent(testCallId, payload = payload)
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchAcceptCallPendingIntent(testCallId, payload = payload)
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchRejectCallPendingIntent(testCallId, payload = payload)
        } returns mockPendingIntent

        // Mock interceptor call
        every {
            mockInitialInterceptor.onBuildIncomingCallNotification(any(), any(), any(), any(), any(), any(), payload = payload)
        } returns mockk<NotificationCompat.Builder>(relaxed = true)

        testHandler = StreamDefaultNotificationHandler(
            application = mockkApp,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
            permissionChecker = { _, _ -> PackageManager.PERMISSION_GRANTED },
        )

        // When
        val result = testHandler.getRingingCallNotification(
            ringingState,
            testCallId,
            callDisplayName,
            true,
            payload = payload,
        )

        // Then
        assertNotNull(result)
        verify { mockIntentResolver.searchIncomingCallPendingIntent(testCallId, payload = payload) }
        verify { mockIntentResolver.searchAcceptCallPendingIntent(testCallId, payload = payload) }
        verify { mockIntentResolver.searchRejectCallPendingIntent(testCallId, payload = payload) }
        verify {
            mockInitialInterceptor.onBuildIncomingCallNotification(
                any(), // context
                mockPendingIntent, // content intent
                mockPendingIntent, // accept intent
                mockPendingIntent, // reject intent
                callDisplayName, // caller name
                true, // with actions
                payload = payload,
            )
        }
    }

    @Test
    fun `getRingingCallNotification returns null when intents are missing for incoming call`() {
        // Given
        val callDisplayName = "Eva Green"
        val ringingState = RingingState.Incoming()
        val mockkApp = mockk<Application>(relaxed = true)

        every {
            mockIntentResolver.searchIncomingCallPendingIntent(testCallId, payload = payload)
        } returns null
        every {
            mockIntentResolver.searchAcceptCallPendingIntent(testCallId, payload = payload)
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchRejectCallPendingIntent(testCallId, payload = payload)
        } returns mockPendingIntent

        testHandler = StreamDefaultNotificationHandler(
            application = mockkApp,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
            permissionChecker = { _, _ -> PackageManager.PERMISSION_GRANTED },
        )

        // When
        val result = testHandler.getRingingCallNotification(
            ringingState,
            testCallId,
            callDisplayName,
            true,
            payload = payload,
        )

        // Then
        assertNull(result)
    }

    @Test
    fun `getRingingCallNotification handles outgoing call state`() {
        // Given
        val callDisplayName = "Frank Miller"
        val ringingState = RingingState.Outgoing()
        val mockkApp = mockk<Application>(relaxed = true)

        every {
            mockIntentResolver.searchOutgoingCallPendingIntent(testCallId, payload = payload)
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchOutgoingCallPendingIntent(testCallId, any(), any())
        } returns mockPendingIntent
        every {
            mockIntentResolver.searchRejectCallPendingIntent(testCallId, any())
        } returns mockPendingIntent
        every { mockIntentResolver.searchEndCallPendingIntent(testCallId, any()) } returns mockPendingIntent

        // Mock interceptor call
        every {
            mockInitialInterceptor.onBuildOutgoingCallNotification(any(), any(), any(), any(), any(), payload)
        } returns mockk<NotificationCompat.Builder>(relaxed = true)
        every {
            mockInitialInterceptor.onBuildOngoingCallNotification(
                any(),
                any(),
                any(),
                any(),
                any(),
                payload,
            )
        } returns mockk<NotificationCompat.Builder>(relaxed = true)

        testHandler = StreamDefaultNotificationHandler(
            application = mockkApp,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
            permissionChecker = { _, _ -> PackageManager.PERMISSION_GRANTED },
        )

        // When
        val result = testHandler.getRingingCallNotification(
            ringingState,
            testCallId,
            callDisplayName,
            true,
            payload = payload,
        )

        // Then
        assertNotNull(result)
        verify { mockIntentResolver.searchOutgoingCallPendingIntent(testCallId, payload = payload) }
        verify { mockIntentResolver.searchEndCallPendingIntent(testCallId, payload = payload) }
        verify {
            mockInitialInterceptor.onBuildOngoingCallNotification(
                any(), // builder
                any(), // ringing state
                any(), // call id
                any(),
                any(),
                payload = payload,
            )
        }
    }

    @Test
    fun `getIncomingCallNotification calls interceptor with correct parameters`() {
        // Given
        val callerName = "Grace Lee"
        val mockkApp = mockk<Application>(relaxed = true)

        // Mock interceptor call
        every {
            mockInitialInterceptor.onBuildIncomingCallNotification(any(), any(), any(), any(), any(), any(), payload = payload)
        } returns mockk<NotificationCompat.Builder>(relaxed = true)

        testHandler = StreamDefaultNotificationHandler(
            application = mockkApp,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
            permissionChecker = { _, _ -> PackageManager.PERMISSION_GRANTED },
        )

        // When
        val result = testHandler.getIncomingCallNotification(
            mockPendingIntent,
            mockPendingIntent,
            mockPendingIntent,
            callerName,
            true,
            payload = payload,
        )

        // Then
        assertNotNull(result)
        verify {
            mockInitialInterceptor.onBuildIncomingCallNotification(
                any(), // context
                mockPendingIntent, // content intent
                mockPendingIntent, // accept intent
                mockPendingIntent, // reject intent
                callerName, // caller name
                true, // with actions
                payload = payload,
            )
        }
    }

    @Test
    fun `getIncomingCallNotification handles withActions false`() {
        // Given
        val callerName = "Helen Smith"
        val mockkApp = mockk<Application>(relaxed = true)

        // Mock interceptor call
        every {
            mockInitialInterceptor.onBuildIncomingCallNotification(any(), any(), any(), any(), any(), any(), payload = payload)
        } returns mockk<NotificationCompat.Builder>(relaxed = true)

        testHandler = StreamDefaultNotificationHandler(
            application = mockkApp,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
            permissionChecker = { _, _ -> PackageManager.PERMISSION_GRANTED },
        )

        // When
        val result = testHandler.getIncomingCallNotification(
            mockPendingIntent,
            mockPendingIntent,
            mockPendingIntent,
            callerName,
            false, // withActions = false
            payload = payload,
        )

        // Then
        assertNotNull(result)
        verify {
            mockInitialInterceptor.onBuildIncomingCallNotification(
                any(), // context
                mockPendingIntent, // content intent
                mockPendingIntent, // accept intent
                mockPendingIntent, // reject intent
                callerName, // caller name
                false, // with actions = false
                payload = payload,
            )
        }
    }

    @Test
    fun `getSettingUpCallNotification sets a small icon for non-incoming trigger so startForeground does not crash`() {
        // Given
        val mockkApp = mockk<Application>(relaxed = true)
        every { mockkApp.applicationContext } returns mockkApp
        every { mockkApp.getString(any()) } returns "Test String"

        testHandler = StreamDefaultNotificationHandler(
            application = mockkApp,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
            permissionChecker = { _, _ -> PackageManager.PERMISSION_GRANTED },
        )

        // When - the non-incoming path (e.g. livestream/outgoing) is used to start the call
        // foreground service; without a small icon Android rejects it on startForeground.
        val result = testHandler.getSettingUpCallNotification(
            CallService.TRIGGER_OUTGOING_CALL,
            testCallId,
        )

        // Then
        assertNotNull(result)
        verify { anyConstructed<NotificationCompat.Builder>().setSmallIcon(any<Int>()) }
    }

    @Test
    fun `isVideoCall returns false without creating a call when not cached`() {
        testHandler = StreamDefaultNotificationHandler(
            application = mockApplication,
            notificationManager = mockNotificationManager,
            notificationPermissionHandler = mockNotificationPermissionHandler,
            intentResolver = mockIntentResolver,
            hideRingingNotificationInForeground = false,
            initialNotificationBuilderInterceptor = mockInitialInterceptor,
            updateNotificationBuilderInterceptor = mockUpdateInterceptor,
            permissionChecker = { _, _ -> PackageManager.PERMISSION_GRANTED },
        )
        val streamVideo = mockk<StreamVideoClient>(relaxed = true)
        every { StreamVideo.instanceOrNull() } returns streamVideo
        every { streamVideo.findCall(testCallId.type, testCallId.id) } returns null

        val result = testHandler.isVideoCall(testCallId, emptyMap())

        assertFalse(result)
        verify(exactly = 1) { streamVideo.findCall(testCallId.type, testCallId.id) }
        verify(exactly = 0) { streamVideo.call(any(), any()) }
    }
}
