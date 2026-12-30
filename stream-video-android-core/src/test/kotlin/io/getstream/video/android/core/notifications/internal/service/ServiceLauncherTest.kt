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
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.dispatchers.DispatcherProvider
import io.getstream.video.android.core.notifications.internal.service.models.ServiceRoute
import io.getstream.video.android.core.notifications.internal.telecom.TelecomHelper
import io.getstream.video.android.core.notifications.internal.telecom.TelecomPermissions
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.JetpackTelecomRepository
import io.getstream.video.android.core.utils.isAndroid17OrHigher
import io.getstream.video.android.model.StreamCallId
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Focus on verifying key behaviors:
 * Whether Telecom integration starts under correct conditions.
 * Whether it’s skipped when conditions fail.
 * Whether service launchers are called correctly for showIncomingCall() and showOutgoingCall().
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class ServiceLauncherTest {
    private lateinit var context: Context
    private lateinit var telecomPermissions: TelecomPermissions
    private lateinit var telecomHelper: TelecomHelper
    private lateinit var incomingCallPresenter: IncomingCallPresenter
    private lateinit var streamVideo: StreamVideoClient
    private lateinit var serviceLauncher: ServiceLauncher
    private lateinit var notification: Notification
    private lateinit var callServiceConfig: CallServiceConfig
    private lateinit var callId: StreamCallId
    private lateinit var jetpackTelecomRepositoryProvider: JetpackTelecomRepositoryProvider
    private lateinit var jetpackTelecomRepository: JetpackTelecomRepository

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)

        context = mockk(relaxed = true)
        telecomPermissions = mockk(relaxed = true)
        telecomHelper = mockk(relaxed = true)
        incomingCallPresenter = mockk(relaxed = true)
        streamVideo = mockk(relaxed = true)
        notification = mockk(relaxed = true)
        callServiceConfig = CallServiceConfig(enableTelecom = true)
        callId = StreamCallId("default", "123")
        jetpackTelecomRepositoryProvider = mockk(relaxed = true)
        jetpackTelecomRepository = mockk(relaxed = true)

        mockkStatic(ContextCompat::class)
        mockkStatic("io.getstream.video.android.core.utils.AndroidVersionCodesKt")
        mockkObject(StreamVideo)
        mockkConstructor(JetpackTelecomRepository::class)
        mockkConstructor(JetpackTelecomRepositoryProvider::class)
        mockkConstructor(IncomingCallPresenter::class)
        mockkConstructor(TelecomPermissions::class)
        mockkConstructor(TelecomHelper::class)

        every {
            ContextCompat.checkSelfPermission(
                context,
                any(),
            )
        } returns PackageManager.PERMISSION_GRANTED
        every { anyConstructed<TelecomPermissions>().canUseTelecom(any(), any()) } returns true
        every { anyConstructed<TelecomHelper>().canUseJetpackTelecom() } returns true
        every {
            anyConstructed<IncomingCallPresenter>().showIncomingCall(
                any(),
                any(),
                any(),
                any(),
                any(),
            )
        } returns ShowIncomingCallResult.FG_SERVICE
        every {
            anyConstructed<JetpackTelecomRepositoryProvider>().get(any())
        } returns jetpackTelecomRepository

        every { StreamVideo.instanceOrNull() } returns streamVideo
        every { StreamVideo.instance() } returns streamVideo
        every { streamVideo.context } returns context
        every { jetpackTelecomRepositoryProvider.get(any()) } returns jetpackTelecomRepository
        every { isAndroid17OrHigher() } returns false

        serviceLauncher = ServiceLauncher(streamVideo)
    }

    @After
    fun tearDown() {
        DispatcherProvider.Default = Dispatchers.Default
        DispatcherProvider.reset()
        Dispatchers.resetMain()
        unmockkAll()
    }

    // region showIncomingCall()

    @Test
    fun `showIncomingCall registers Telecom first on Android 17`() = runTest {
        val call = mockk<Call>(relaxed = true)
        every { isAndroid17OrHigher() } returns true
        every {
            anyConstructed<TelecomPermissions>().canUseTelecom(callServiceConfig, context)
        } returns true
        every { streamVideo.call(any(), any()) } returns call
        every { call.scope } returns TestScope(StandardTestDispatcher(testScheduler))
        every { call.state.jetpackTelecomRepository } returns null

        serviceLauncher.showIncomingCall(
            callId = callId,
            callDisplayName = "Test Caller",
            callServiceConfiguration = callServiceConfig,
            isVideo = true,
            payload = emptyMap(),
            notificationProvider = { notification },
        )
        testScheduler.advanceUntilIdle()

        coVerify {
            jetpackTelecomRepository.registerCall(
                any(),
                any(),
                true,
                true,
                any(),
                any(),
            )
        }
    }

    @Test
    fun `showIncomingCall starts telecom registration when all conditions pass`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)

        val call = mockk<Call>(relaxed = true)
        every { streamVideo.call(any(), any()) } returns call
        every { call.state } returns mockk(relaxed = true)
        every { call.state.jetpackTelecomRepository } returns null
        every { call.scope } returns testScope

        mockkStatic(ContextCompat::class)
        every {
            ContextCompat.getSystemService(
                context,
                TelecomManager::class.java,
            )
        } returns mockk()

        serviceLauncher.showIncomingCall(
            callId = callId,
            callDisplayName = "Test Caller",
            callServiceConfiguration = callServiceConfig,
            isVideo = true,
            payload = emptyMap(),
            notificationProvider = { notification },
        )
        testScheduler.advanceUntilIdle()

        coVerify { jetpackTelecomRepository.registerCall(any(), any<Uri>(), true, any()) }
    }

    @Test
    fun `showIncomingCall skips telecom when permissions fail`() = runTest {
        every { anyConstructed<TelecomPermissions>().canUseTelecom(any(), any()) } returns false

        serviceLauncher.showIncomingCall(
            callId,
            "Test Caller",
            callServiceConfig,
            isVideo = false,
            payload = emptyMap(),
            notificationProvider = { notification },
        )

        coVerify(exactly = 0) { jetpackTelecomRepository.registerCall(any(), any(), any(), any()) }
    }

    // endregion

    // region showOnGoingCall()

    @Test
    fun `showOnGoingCall selects legacy route when route is undecided`() {
        val (call, callState) = ongoingCall(ServiceRoute.UNDECIDED)

        serviceLauncher.showOnGoingCall(call, "ongoing_call")

        verify(exactly = 1) {
            callState.updateServiceRoute(ServiceRoute.LEGACY_CALL_SERVICE)
        }
        verify(exactly = 1) { ContextCompat.startForegroundService(context, any<Intent>()) }
    }

    @Test
    fun `showOnGoingCall preserves Telecom route`() {
        val (call, callState) = ongoingCall(ServiceRoute.TELECOM)

        serviceLauncher.showOnGoingCall(call, "ongoing_call")

        verify(exactly = 0) { callState.updateServiceRoute(any()) }
        verify(exactly = 1) { ContextCompat.startForegroundService(context, any<Intent>()) }
    }

    @Test
    fun `showOnGoingCall preserves legacy route`() {
        val (call, callState) = ongoingCall(ServiceRoute.LEGACY_CALL_SERVICE)

        serviceLauncher.showOnGoingCall(call, "ongoing_call")

        verify(exactly = 0) { callState.updateServiceRoute(any()) }
        verify(exactly = 1) { ContextCompat.startForegroundService(context, any<Intent>()) }
    }

    @Test
    fun `showOnGoingCall does not select route when foreground service is disabled`() {
        val (call, callState) = ongoingCall(
            route = ServiceRoute.UNDECIDED,
            runCallServiceInForeground = false,
        )

        serviceLauncher.showOnGoingCall(call, "ongoing_call")

        verify(exactly = 0) { callState.updateServiceRoute(any()) }
        verify(exactly = 0) { ContextCompat.startForegroundService(context, any<Intent>()) }
    }

    // endregion

    // region showOutgoingCall()

    @Test
    fun `showOutgoingCall launches foreground service and registers telecom`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        DispatcherProvider.set(dispatcher, dispatcher)
        DispatcherProvider.Default = dispatcher
        val testScope = TestScope(dispatcher)

        var storedRegistration: CompletableDeferred<Boolean>? = null
        val callState = mockk<CallState>(relaxed = true) {
            every { outgoingTelecomRegistration } answers { storedRegistration }
            every { outgoingTelecomRegistration = any() } answers { storedRegistration = firstArg() }
            every { jetpackTelecomRepository } returns null
        }
        val call = mockk<Call>(relaxed = true)
        every { streamVideo.call(any(), any()) } returns call
        every { call.state } returns callState
        every { call.scope } returns testScope
        every { streamVideo.callServiceConfigRegistry.get(any()) } returns callServiceConfig
        every { call.cid } returns "default:cid-123"
        every { callState.isVideoEnabled() } returns true
        coEvery {
            jetpackTelecomRepository.registerCall(any(), any(), false, true, any(), any())
        } coAnswers {
            arg<() -> Unit>(4).invoke()
        }

        serviceLauncher.showOutgoingCall(call, "outgoing_call")

        verify { ContextCompat.startForegroundService(context, any<Intent>()) }
        val registration = assertNotNull(storedRegistration)

        testScheduler.advanceUntilIdle()

        coVerify {
            jetpackTelecomRepository.registerCall(
                any(),
                any(),
                false,
                true,
                any(),
                any(),
            )
        }
        assertTrue(registration.isCompleted)
        assertTrue(registration.await())
    }

    @Test
    fun `showOutgoingCall completes outgoingTelecomRegistration with false on registration error`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            DispatcherProvider.set(dispatcher, dispatcher)
            DispatcherProvider.Default = dispatcher
            val testScope = TestScope(dispatcher)

            var storedRegistration: CompletableDeferred<Boolean>? = null
            val callState = mockk<CallState>(relaxed = true) {
                every { outgoingTelecomRegistration } answers { storedRegistration }
                every { outgoingTelecomRegistration = any() } answers { storedRegistration = firstArg() }
                every { jetpackTelecomRepository } returns null
            }
            val call = mockk<Call>(relaxed = true)
            every { call.state } returns callState
            every { call.scope } returns testScope
            every { streamVideo.callServiceConfigRegistry.get(any()) } returns callServiceConfig
            every { call.cid } returns "default:cid-123"
            every { callState.isVideoEnabled() } returns false
            coEvery {
                jetpackTelecomRepository.registerCall(any(), any(), false, false, any(), any())
            } coAnswers {
                arg<(Exception) -> Unit>(5).invoke(IllegalStateException("telecom failed"))
            }

            serviceLauncher.showOutgoingCall(call, "outgoing_call")
            val registration = assertNotNull(storedRegistration)

            testScheduler.advanceUntilIdle()

            assertTrue(registration.isCompleted)
            assertFalse(registration.await())
        }

    @Test
    fun `showOutgoingCall completes outgoingTelecomRegistration with false when call scope is cancelled mid-registration`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            DispatcherProvider.set(dispatcher, dispatcher)
            DispatcherProvider.Default = dispatcher
            val callScope = TestScope(dispatcher)

            var storedRegistration: CompletableDeferred<Boolean>? = null
            val callState = mockk<CallState>(relaxed = true) {
                every { outgoingTelecomRegistration } answers { storedRegistration }
                every { outgoingTelecomRegistration = any() } answers { storedRegistration = firstArg() }
                every { jetpackTelecomRepository } returns null
            }
            val call = mockk<Call>(relaxed = true)
            every { call.state } returns callState
            every { call.scope } returns callScope
            every { streamVideo.callServiceConfigRegistry.get(any()) } returns callServiceConfig
            every { call.cid } returns "default:cid-123"
            every { callState.isVideoEnabled() } returns false

            serviceLauncher.showOutgoingCall(call, "outgoing_call")
            val registration = assertNotNull(storedRegistration)
            callScope.cancel()
            testScheduler.advanceUntilIdle()

            assertTrue(registration.isCompleted)
            assertFalse(registration.await())
        }

    @Test
    fun `showOutgoingCall skips Telecom registration when call scope is already cancelled`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            DispatcherProvider.set(dispatcher, dispatcher)
            DispatcherProvider.Default = dispatcher
            val cancelledScope = TestScope(dispatcher)
            cancelledScope.cancel()

            var storedRegistration: CompletableDeferred<Boolean>? = null
            val callState = mockk<CallState>(relaxed = true) {
                every { outgoingTelecomRegistration } answers { storedRegistration }
                every { outgoingTelecomRegistration = any() } answers { storedRegistration = firstArg() }
                every { jetpackTelecomRepository } returns null
            }
            val call = mockk<Call>(relaxed = true)
            every { call.state } returns callState
            every { call.scope } returns cancelledScope
            every { streamVideo.callServiceConfigRegistry.get(any()) } returns callServiceConfig
            every { call.cid } returns "default:cid-123"
            every { callState.isVideoEnabled() } returns false

            serviceLauncher.showOutgoingCall(call, "outgoing_call")
            testScheduler.advanceUntilIdle()

            assertNull(storedRegistration)
            coVerify(exactly = 0) {
                jetpackTelecomRepository.registerCall(any(), any(), any(), any(), any(), any())
            }
        }

    @Test
    fun `showOutgoingCall skips duplicate Telecom registration while one is active`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        DispatcherProvider.set(dispatcher, dispatcher)
        DispatcherProvider.Default = dispatcher
        val testScope = TestScope(dispatcher)

        val inFlight = CompletableDeferred<Boolean>()
        val callState = mockk<CallState>(relaxed = true) {
            every { outgoingTelecomRegistration } returns inFlight
            every { jetpackTelecomRepository } returns null
        }
        val call = mockk<Call>(relaxed = true)
        every { call.state } returns callState
        every { call.scope } returns testScope
        every { streamVideo.callServiceConfigRegistry.get(any()) } returns callServiceConfig
        every { call.cid } returns "default:cid-123"

        serviceLauncher.showOutgoingCall(call, "outgoing_call")
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 0) {
            jetpackTelecomRepository.registerCall(any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `showOutgoingCall skips telecom and leaves registration null if permissions fail`() =
        runTest {
            var storedRegistration: CompletableDeferred<Boolean>? = null
            val callState = mockk<CallState>(relaxed = true) {
                every { outgoingTelecomRegistration } answers { storedRegistration }
                every { outgoingTelecomRegistration = any() } answers { storedRegistration = firstArg() }
            }
            val call = mockk<Call>(relaxed = true)
            every { call.state } returns callState
            every { streamVideo.callServiceConfigRegistry.get(any()) } returns callServiceConfig
            every { call.cid } returns "default:cid-123"
            every { callState.isVideoEnabled() } returns true
            every { anyConstructed<TelecomPermissions>().canUseTelecom(any(), any()) } returns false

            serviceLauncher.showOutgoingCall(call, "outgoing_call")

            assertNull(storedRegistration)
            coVerify(exactly = 0) {
                jetpackTelecomRepository.registerCall(any(), any(), any(), any(), any(), any())
            }
        }

    @Test
    fun `showOutgoingCall does not throw when JetpackTelecomRepositoryProvider throws`() = runTest {
        var storedRegistration: CompletableDeferred<Boolean>? = null
        val callState = mockk<CallState>(relaxed = true) {
            every { outgoingTelecomRegistration } answers { storedRegistration }
            every { outgoingTelecomRegistration = any() } answers { storedRegistration = firstArg() }
            every { jetpackTelecomRepository } returns null
        }
        val call = mockk<Call>(relaxed = true)
        every { call.state } returns callState
        every { call.scope } returns TestScope(StandardTestDispatcher(testScheduler))
        every { streamVideo.callServiceConfigRegistry.get(any()) } returns callServiceConfig
        every { call.cid } returns "default:cid-123"
        every { anyConstructed<JetpackTelecomRepositoryProvider>().get(any()) } throws
            SecurityException("Telecom registration unsupported")

        serviceLauncher.showOutgoingCall(call, "outgoing_call")

        verify(exactly = 1) { ContextCompat.startForegroundService(context, any<Intent>()) }
        assertNull(storedRegistration)
        coVerify(exactly = 0) {
            jetpackTelecomRepository.registerCall(any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `showOutgoingCall cleans up pending registration when coroutine launch throws synchronously`() =
        runTest {
            val failingDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(
                    context: kotlin.coroutines.CoroutineContext,
                    block: Runnable,
                ) {
                    throw java.util.concurrent.RejectedExecutionException("dispatcher shut down")
                }
            }
            DispatcherProvider.Default = failingDispatcher
            val callScope = kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + failingDispatcher,
            )

            val token = Any()
            every { jetpackTelecomRepository.beginPendingRegistration() } returns token

            var storedRegistration: CompletableDeferred<Boolean>? = null
            val callState = mockk<CallState>(relaxed = true) {
                every { outgoingTelecomRegistration } answers { storedRegistration }
                every { outgoingTelecomRegistration = any() } answers {
                    storedRegistration = firstArg()
                }
                every { jetpackTelecomRepository } returns null
            }
            val call = mockk<Call>(relaxed = true)
            every { call.state } returns callState
            every { call.scope } returns callScope
            every { streamVideo.callServiceConfigRegistry.get(any()) } returns callServiceConfig
            every { call.cid } returns "default:cid-123"

            serviceLauncher.showOutgoingCall(call, "outgoing_call")

            val registration = assertNotNull(storedRegistration)
            assertTrue(registration.isCompleted)
            assertFalse(registration.await())
            verify(exactly = 1) { jetpackTelecomRepository.clearPendingRegistration(token) }
            callScope.cancel()
        }

    // endregion

    private fun ongoingCall(
        route: ServiceRoute,
        runCallServiceInForeground: Boolean = true,
    ): Pair<Call, CallState> {
        val callState = mockk<CallState>(relaxed = true) {
            every { serviceRoute } returns MutableStateFlow(route)
        }
        val call = mockk<Call>(relaxed = true) {
            every { type } returns "default"
            every { cid } returns "default:cid-123"
            every { state } returns callState
        }
        every { streamVideo.callServiceConfigRegistry.get("default") } returns CallServiceConfig(
            runCallServiceInForeground = runCallServiceInForeground,
        )
        return call to callState
    }
}
