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

package io.getstream.video.android.core

import android.content.Context
import androidx.lifecycle.Lifecycle
import io.getstream.android.push.PushDevice
import io.getstream.android.push.PushDeviceIdType
import io.getstream.android.push.PushProvider
import io.getstream.android.video.generated.apis.ProductvideoApi
import io.getstream.android.video.generated.models.CallAcceptedEvent
import io.getstream.android.video.generated.models.CallRingEvent
import io.getstream.android.video.generated.models.CallSessionStartedEvent
import io.getstream.android.video.generated.models.CreateGuestResponse
import io.getstream.android.video.generated.models.UserResponse
import io.getstream.android.video.generated.models.VideoEvent
import io.getstream.result.Result
import io.getstream.video.android.core.call.CallBusyHandler
import io.getstream.video.android.core.call.RtcSession
import io.getstream.video.android.core.errors.VideoErrorCode
import io.getstream.video.android.core.events.VideoEventListener
import io.getstream.video.android.core.internal.module.CoordinatorConnectionModule
import io.getstream.video.android.core.internal.module.CoordinatorRequestErrorInterceptor
import io.getstream.video.android.core.notifications.internal.StreamNotificationManager
import io.getstream.video.android.core.socket.common.token.TokenRepository
import io.getstream.video.android.core.sounds.RingingCallVibrationConfig
import io.getstream.video.android.core.sounds.Sounds
import io.getstream.video.android.model.Device
import io.getstream.video.android.model.User
import io.getstream.video.android.model.UserType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Before
import org.threeten.bp.OffsetDateTime
import retrofit2.HttpException
import retrofit2.Response
import java.io.InterruptedIOException
import java.net.UnknownHostException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import okhttp3.Response as OkHttpResponse

class StreamVideoClientTest {
    private lateinit var client: StreamVideoClient
    private lateinit var state: ClientState

    @Before
    fun setup() {
        client = prepareClient()

        state = mockk(relaxed = true)

        // Inject mocked state via reflection
        client::class.java.getDeclaredField("state").apply {
            isAccessible = true
            set(client, state)
        }
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private fun prepareClient(): StreamVideoClient {
        val context = mockk<Context>(relaxed = true)
        val lifecycle = mockk<Lifecycle>(relaxed = true)
        val coordinator = mockk<CoordinatorConnectionModule>(relaxed = true)
        val tokenRepo = mockk<TokenRepository>(relaxed = true)
        val notificationManager = mockk<StreamNotificationManager>(relaxed = true)
        val sounds = mockk<Sounds>(relaxed = true)
        val vibration = mockk<RingingCallVibrationConfig>(relaxed = true)

        return spyk(
            StreamVideoClient(
                context = context,
                initialUser = mockk(relaxed = true),
                apiKey = "apikey",
                token = "token",
                lifecycle = lifecycle,
                coordinatorConnectionModule = coordinator,
                tokenRepository = tokenRepo,
                streamNotificationManager = notificationManager,
                enableCallNotificationUpdates = false,
                sounds = sounds,
                vibrationConfig = vibration,
                analytics = mockk(relaxed = true),
            ),
            recordPrivateCalls = true,
        )
    }

    @Test
    fun `resolveSelectedCid returns explicit cid when provided`() {
        val event = mockk<VideoEvent>()

        val result = client.resolveSelectedCid(event, "video:123")

        assertEquals("video:123", result)
    }

    @Test
    fun `resolveSelectedCid extracts cid from WSCallEvent`() {
        val event = mockk<CallSessionStartedEvent>()
        every { event.getCallCID() } returns "video:999"

        val result = client.resolveSelectedCid(event, "")

        assertEquals("video:999", result)
    }

    @Test
    fun `notifyClientSubscriptions triggers listener when no filter`() {
        val event = mockk<VideoEvent>()
        val listener = mockk<VideoEventListener<VideoEvent>>(relaxed = true)

        val sub = EventSubscription(listener)

        client::class.java.getDeclaredField("subscriptions").apply {
            isAccessible = true
            set(client, mutableSetOf(sub))
        }

        client.notifyClientSubscriptions(event)

        verify { listener.onEvent(event) }
    }

    @Test
    fun `notifyClientSubscriptions triggers only when filter matches`() {
        val event = mockk<VideoEvent>()
        val listener = mockk<VideoEventListener<VideoEvent>>(relaxed = true)

        val sub = EventSubscription(listener) { false }

        client::class.java.getDeclaredField("subscriptions").apply {
            isAccessible = true
            set(client, mutableSetOf(sub))
        }

        client.notifyClientSubscriptions(event)

        verify(exactly = 0) { listener.onEvent(any()) }
    }

    @Test
    fun `shouldProcessCallAcceptedEvent returns false when accepted event not for outgoing call`() {
        val event = mockk<CallAcceptedEvent>()
        every { event.callCid } returns "video:999"

        val ringingCall = mockk<Call>(relaxed = true)
        every { ringingCall.cid } returns "video:123"

        val ringingStateFlow = MutableStateFlow<RingingState>(RingingState.Outgoing(false))

        val callState = mockk<CallState>(relaxed = true)
        every { callState.ringingState } returns ringingStateFlow
        every { ringingCall.state } returns callState

        every { state.ringingCall } returns MutableStateFlow(ringingCall)

        val result = client.shouldProcessCallAcceptedEvent(event)

        assertFalse(result)
    }

    @Test
    fun `shouldProcessCallAcceptedEvent returns true when same cid`() {
        val event = mockk<CallAcceptedEvent>()
        every { event.callCid } returns "video:123"

        val ringingCall = mockk<Call>(relaxed = true)
        every { ringingCall.cid } returns "video:123"

        val ringingStateFlow = MutableStateFlow<RingingState>(RingingState.Outgoing(false))

        val callState = mockk<CallState>(relaxed = true)
        every { callState.ringingState } returns ringingStateFlow
        every { ringingCall.state } returns callState

        every { state.ringingCall } returns MutableStateFlow(ringingCall)

        val result = client.shouldProcessCallAcceptedEvent(event)

        assertTrue(result)
    }

    @Test
    fun `propagateEventToCall updates call components`() {
        val event = mockk<VideoEvent>()
        val rtcSession = mockk<RtcSession>(relaxed = true)
        val sessionFlow: MutableStateFlow<RtcSession?> = MutableStateFlow(rtcSession)
        val call = mockk<Call>(relaxed = true) {
            every { session } returns sessionFlow
        }

        client::class.java.getDeclaredField("calls").apply {
            isAccessible = true
            set(client, mutableMapOf("video:123" to call))
        }

        client.propagateEventToCall("video:123", event)

        verify { call.state.handleEvent(event) }
        verify { call.handleEvent(event) }
    }

    @Test
    fun `fireEvent full flow executes in order when callBusyHandler allows`() {
        val event = mockk<CallRingEvent>(relaxed = true)

        every { event.callCid } returns "video:999"
        every { client.callBusyHandler.shouldPropagateEvent(event) } returns true

        client.fireEvent(event)

        verify { state.handleEvent(event) }
    }

    @Test
    fun `fireEvent won't fully flow executes in when callBusyHandler returns false`() {
        val event = mockk<CallRingEvent>(relaxed = true)

        every { event.callCid } returns "video:999"
        val client = prepareClient()
        val clientState = mockk<ClientState>(relaxed = true)
        client::class.java.getDeclaredField("state").apply {
            isAccessible = true
            set(client, clientState)
        }
        val mockCallBusyHandler = mockk<CallBusyHandler>(relaxed = true)
        every { mockCallBusyHandler.shouldPropagateEvent(event) } returns false
        client::class.java.getDeclaredField("callBusyHandler").apply {
            isAccessible = true
            set(client, mockCallBusyHandler)
        }

        client.fireEvent(event)

        verify(exactly = 0) { clientState.handleEvent(event) }
        unmockkAll()
    }

    @Test
    fun `fireEvent won't fully flow executes in when callBusyHandler returns true`() {
        val event = mockk<CallRingEvent>(relaxed = true)

        every { event.callCid } returns "video:999"
        val client = prepareClient()
        val clientState = mockk<ClientState>(relaxed = true)
        client::class.java.getDeclaredField("state").apply {
            isAccessible = true
            set(client, clientState)
        }
        val mockCallBusyHandler = mockk<CallBusyHandler>(relaxed = true)
        every { mockCallBusyHandler.shouldPropagateEvent(event) } returns true
        client::class.java.getDeclaredField("callBusyHandler").apply {
            isAccessible = true
            set(client, mockCallBusyHandler)
        }

        client.fireEvent(event)

        verify(exactly = 1) { clientState.handleEvent(event) }
        unmockkAll()
    }

    // Regression: a guest user's createGuest call runs on a background `guestUserJob`.
    // If an authenticated API request (e.g. createDevice) fires before that job completes,
    // it leaves the SDK with no Authorization header and stream-auth-type "anonymous",
    // so the backend silently associates the request with the wrong identity.
    // apiCall must block until the guest setup is done. AND-1202.
    @Test
    fun `apiCall waits for guestUserJob to complete before invoking the block`() = runTest {
        val guestJob = CompletableDeferred<Unit>()
        client::class.java.getDeclaredField("guestUserJob").apply {
            isAccessible = true
            set(client, guestJob)
        }

        var blockRan = false
        val apiCallJob = launch {
            client.apiCall {
                blockRan = true
                "ok"
            }
        }

        runCurrent()
        assertFalse(blockRan, "apiCall must not run while guestUserJob is still pending")

        guestJob.complete(Unit)
        apiCallJob.join()
        assertTrue(blockRan, "apiCall must run once guestUserJob completes")
    }

    // The guard inside apiCall must skip the await when apiCall is itself running inside
    // the guest setup's coroutine — otherwise createGuestUser, which goes through apiCall,
    // would await its own enclosing job and deadlock.
    @Test
    fun `apiCall does not deadlock when invoked from within guestUserJob`() = runTest {
        var blockRan = false
        val guestJob: Deferred<Unit> = async(start = CoroutineStart.LAZY) {
            client.apiCall {
                blockRan = true
                "ok"
            }
            Unit
        }
        client::class.java.getDeclaredField("guestUserJob").apply {
            isAccessible = true
            set(client, guestJob)
        }

        guestJob.await()
        assertTrue(blockRan, "apiCall inside the guest setup must run without deadlocking")
    }

    // If setupGuestUser fails the SDK has no valid guest session, so subsequent API
    // calls must NOT proceed under anonymous/empty-token state. The bare await on
    // guestUserJob lets the failure propagate; safeSuspendingCallWithResult then
    // turns it into Result.Failure rather than silently re-issuing as anonymous.
    @Test
    fun `apiCall surfaces guestUserJob failure instead of swallowing it`() = runTest {
        val failed = CompletableDeferred<Unit>().apply {
            completeExceptionally(IllegalStateException("Failed to create guest user"))
        }
        client::class.java.getDeclaredField("guestUserJob").apply {
            isAccessible = true
            set(client, failed)
        }

        var blockRan = false
        val result = client.apiCall {
            blockRan = true
            "should-not-run"
        }

        assertFalse(blockRan, "apiCall must not invoke the request block when guest setup failed")
        assertTrue(
            result is io.getstream.result.Result.Failure,
            "expected Result.Failure, got $result",
        )
    }

    @Test
    fun `apiCall rethrows cancellation instead of wrapping it as Failure`() = runTest {
        val thrown = runCatching {
            client.apiCall<String> {
                throw kotlinx.coroutines.CancellationException("Job was cancelled")
            }
        }.exceptionOrNull()
        assertTrue(
            thrown is kotlinx.coroutines.CancellationException,
            "expected cancellation, got $thrown",
        )
    }

    @Test
    fun `apiCall rethrows cancellation while the request is suspended`() = runTest {
        val started = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<String>()
        val running = async {
            client.apiCall {
                started.complete(Unit)
                hold.await()
            }
        }
        started.await()
        // Cancel the inner wait, not the outer Deferred. Cancelling the Deferred makes
        // await() throw even if apiCall swallowed the CancellationException as Failure.
        hold.cancel()
        val thrown = runCatching { running.await() }.exceptionOrNull()
        assertTrue(
            thrown is kotlinx.coroutines.CancellationException,
            "expected cancellation while suspended, got $thrown",
        )
    }

    // Guest setup throws inside its own job. connectAsync must turn that into Result.Failure.
    // Failing the Deferred instead escapes the caller, which then reports init as successful.
    @Test
    fun `connectAsync returns failure when guest setup failed`() = runTest {
        client.guestUserJob = CompletableDeferred<Unit>().apply {
            completeExceptionally(IllegalStateException("Failed to create guest user"))
        }

        val result = client.connectAsync().await()

        assertTrue(
            result is io.getstream.result.Result.Failure,
            "expected Result.Failure, got $result",
        )
    }

    @Test
    fun `apiCall includes endpoint from interceptor error when OkHttp reports call timeout`() = runTest {
        val intercepted = InterruptedIOException(
            "HEAD hint.stream-io-video.com/ failed: request interrupted — Canceled",
        )
        val timeout = InterruptedIOException("timeout").apply { initCause(intercepted) }

        val result = client.apiCall<String> { throw timeout }

        val failure = result as io.getstream.result.Result.Failure
        val error = failure.value as io.getstream.result.Error.ThrowableError
        assertEquals(
            "Safe call failed with HEAD hint.stream-io-video.com/ failed: request timed out",
            error.message,
        )
        assertTrue(error.cause is InterruptedIOException)
        assertEquals(intercepted, error.cause.cause)
    }

    @Test
    fun `apiCall exposes the standard transport exception type`() = runTest {
        val original = UnknownHostException("Unable to resolve host")
        val networkClient = OkHttpClient.Builder()
            .addInterceptor(CoordinatorRequestErrorInterceptor())
            .addInterceptor { throw original }
            .build()
        val request = Request.Builder()
            .url("https://video.stream-io-api.com/calls?api_key=secret")
            .build()

        val result = client.apiCall {
            networkClient.newCall(request).execute().use { "unused" }
        }

        val failure = result as io.getstream.result.Result.Failure
        val error = failure.value as io.getstream.result.Error.ThrowableError
        assertEquals(
            "Safe call failed with GET video.stream-io-api.com/calls failed: " +
                "DNS lookup failed — Unable to resolve host",
            error.message,
        )
        assertTrue(error.cause is UnknownHostException)
        assertNotSame(original, error.cause)
        assertEquals(original.cause, error.cause.cause)
        assertContentEquals(original.stackTrace, error.cause.stackTrace)
    }

    // Regression: StreamNotificationManager.createDevice() calls api.createDevice() directly
    // instead of going through apiCall {}, so it doesn't inherit the guestUserJob await guard.
    // registerPushDevice() must await guestUserJob itself — otherwise the push generator can
    // kick off and fire createDevice() before the coordinator's auth headers flip from
    // anonymous to JWT. AND-1202.
    @Test
    fun `registerPushDevice waits for guestUserJob to complete before delegating`() = runTest {
        val notificationManager = client.streamNotificationManager
        val guestJob = CompletableDeferred<Unit>()
        client::class.java.getDeclaredField("guestUserJob").apply {
            isAccessible = true
            set(client, guestJob)
        }

        val registerJob = launch { client.registerPushDevice() }

        runCurrent()
        coVerify(exactly = 0) { notificationManager.registerPushDevice() }

        guestJob.complete(Unit)
        registerJob.join()
        coVerify(exactly = 1) { notificationManager.registerPushDevice() }
    }

    @Test
    fun `createDevice does not let an FID device be skipped`() = runTest {
        val notificationManager = client.streamNotificationManager
        val fidDevice = PushDevice("fid1", PushProvider.FIREBASE, "firebase", PushDeviceIdType.FID)
        val registered = Result.Success(Device("fid1", "firebase", "firebase"))
        coEvery { notificationManager.createDevice(any(), any()) } returns registered

        val result = client.createDevice(fidDevice)

        assertEquals(registered, result)
        coVerify { notificationManager.createDevice(fidDevice, skipIfRegistered = false) }
    }

    @Test
    fun `createDevice lets a token device be skipped`() = runTest {
        val notificationManager = client.streamNotificationManager
        val tokenDevice = PushDevice("token", PushProvider.FIREBASE, "firebase")
        coEvery { notificationManager.createDevice(any(), any()) } returns
            Result.Success(Device("token", "firebase", "firebase"))

        client.createDevice(tokenDevice)

        coVerify { notificationManager.createDevice(tokenDevice, skipIfRegistered = true) }
    }

    @Test
    fun `createDevice waits for guestUserJob to complete before registering`() = runTest {
        val notificationManager = client.streamNotificationManager
        coEvery { notificationManager.createDevice(any(), any()) } returns
            Result.Success(Device("fid1", "firebase", "firebase"))
        val guestJob = CompletableDeferred<Unit>()
        client.guestUserJob = guestJob

        val createJob = launch {
            client.createDevice(
                PushDevice("fid1", PushProvider.FIREBASE, "firebase", PushDeviceIdType.FID),
            )
        }

        runCurrent()
        coVerify(exactly = 0) { notificationManager.createDevice(any(), any()) }

        guestJob.complete(Unit)
        createJob.join()
        coVerify(exactly = 1) { notificationManager.createDevice(any(), any()) }
    }

    @Test
    fun `createDevice returns a failure without registering when the guest setup failed`() = runTest {
        val notificationManager = client.streamNotificationManager
        client.guestUserJob = CompletableDeferred<Unit>().apply {
            completeExceptionally(IllegalStateException("Failed to create guest user"))
        }

        val result = client.createDevice(
            PushDevice("fid1", PushProvider.FIREBASE, "firebase", PushDeviceIdType.FID),
        )

        assertTrue(result is Result.Failure, "expected Failure, got $result")
        coVerify(exactly = 0) { notificationManager.createDevice(any(), any()) }
    }

    @Test
    fun `createDevice stays cancelled when it is cancelled during the guest setup`() = runTest {
        client.guestUserJob = CompletableDeferred()
        var continued = false
        val createJob = launch {
            client.createDevice(
                PushDevice("fid1", PushProvider.FIREBASE, "firebase", PushDeviceIdType.FID),
            )
            continued = true
        }
        runCurrent()

        createJob.cancel()
        createJob.join()

        assertFalse(continued, "a cancelled createDevice must not return a result")
    }

    // userId used to be captured at construction. After AND-1202 it reads through the
    // UserRepository so the server-issued guest identity (adopted on createGuest success)
    // is reflected everywhere the SDK reads client.userId.
    @Test
    fun `userId tracks the current user reference`() {
        client.userRepository.setUser(User(id = "server_issued_guest", type = UserType.Guest))
        assertEquals("server_issued_guest", client.userId)

        client.userRepository.setUser(User(id = "another_user", type = UserType.Authenticated))
        assertEquals("another_user", client.userId)
    }

    // setupGuestUser must adopt response.user from createGuest so the SDK's local user.id
    // matches the JWT's user_id claim. JS does this via connectUser(response.user, ...).
    // Without it the socket auth payload and the device-registration JWT could disagree.
    @Test
    fun `setupGuestUser adopts the server-issued user identity on success`() = runTest {
        val context = mockk<Context>(relaxed = true)
        val lifecycle = mockk<Lifecycle>(relaxed = true)
        val coordinator = mockk<CoordinatorConnectionModule>(relaxed = true)
        val api = mockk<ProductvideoApi>(relaxed = true)
        every { coordinator.api } returns api
        coEvery { api.createGuest(any()) } returns CreateGuestResponse(
            accessToken = "guest-jwt",
            duration = "1ms",
            user = UserResponse(
                createdAt = OffsetDateTime.MIN,
                id = "server_normalized_id",
                language = "en",
                role = "guest",
                updatedAt = OffsetDateTime.MIN,
                name = "Guest",
            ),
        )
        val client = StreamVideoClient(
            context = context,
            initialUser = User(id = "local_input_id", type = UserType.Guest),
            apiKey = "apikey",
            token = "",
            lifecycle = lifecycle,
            coordinatorConnectionModule = coordinator,
            tokenRepository = mockk(relaxed = true),
            streamNotificationManager = mockk(relaxed = true),
            enableCallNotificationUpdates = false,
            sounds = mockk(relaxed = true),
            vibrationConfig = mockk(relaxed = true),
            analytics = mockk(relaxed = true),
        )

        client.setupGuestUser(client.user)
        client.guestUserJob?.await()

        assertEquals("server_normalized_id", client.user.id)
        assertEquals("server_normalized_id", client.userId)
        assertEquals(UserType.Guest, client.user.type)
        // state.user is sourced from the UserRepository, so it should reflect the
        // adopted identity automatically — no separate mirror to keep in sync.
        assertEquals("server_normalized_id", client.state.user.value?.id)
        assertEquals(UserType.Guest, client.state.user.value?.type)
    }

    @Test
    fun `apiCall parses HTTP 403 Stream error body into NetworkError preserving HttpException cause`() =
        runTest {
            val body = """
                {
                  "code": 17,
                  "message": "Can't join call, it has already ended",
                  "StatusCode": 403,
                  "more_info": "https://getstream.io/chat/docs/api_errors_response",
                  "details": [{"code": 17, "messages": ["ended"]}],
                  "unrecoverable": true
                }
            """.trimIndent()
            val exception = httpException(
                code = 403,
                reason = "POST video.stream-io-api.com/video/call/livestream/live-1/join failed: Forbidden",
                body = body,
            )

            val result = client.apiCall<String> { throw exception }

            val failure = result as io.getstream.result.Result.Failure
            val error = failure.value as io.getstream.result.Error.NetworkError
            assertEquals("Can't join call, it has already ended", error.message)
            assertEquals(17, error.serverErrorCode)
            assertEquals(403, error.statusCode)
            assertSame(exception, error.cause)
        }

    @Test
    fun `apiCall parses HTTP 404 Stream error body into NetworkError`() = runTest {
        val body = """{"code":16,"message":"Can't find call with id default:missing","StatusCode":404}"""
        val exception = httpException(
            code = 404,
            reason = "POST video.stream-io-api.com/video/call/default/missing/join failed: Not Found",
            body = body,
        )

        val result = client.apiCall<String> { throw exception }

        val failure = result as io.getstream.result.Result.Failure
        val error = failure.value as io.getstream.result.Error.NetworkError
        assertEquals("Can't find call with id default:missing", error.message)
        assertEquals(16, error.serverErrorCode)
        assertEquals(404, error.statusCode)
        assertSame(exception, error.cause)
    }

    @Test
    fun `apiCall preserves HTTP status and cause for non-JSON error bodies`() = runTest {
        val exception = httpException(
            code = 502,
            reason = "POST video.stream-io-api.com/video/call/default/call-1/join failed: Bad Gateway",
            body = "<html>Bad Gateway</html>",
        )

        val result = client.apiCall<String> { throw exception }

        val failure = result as io.getstream.result.Result.Failure
        val error = failure.value as io.getstream.result.Error.NetworkError
        assertEquals(
            "HTTP 502 POST video.stream-io-api.com/video/call/default/call-1/join failed: Bad Gateway",
            error.message,
        )
        assertEquals(VideoErrorCode.PARSER_ERROR.code, error.serverErrorCode)
        assertEquals(502, error.statusCode)
        assertSame(exception, error.cause)
    }

    @Test
    fun `apiCall preserves HTTP status and cause for empty error bodies`() = runTest {
        val exception = httpException(
            code = 503,
            reason = "POST video.stream-io-api.com/video/call/default/call-1/join failed: Service Unavailable",
            body = "",
        )

        val result = client.apiCall<String> { throw exception }

        val failure = result as io.getstream.result.Result.Failure
        val error = failure.value as io.getstream.result.Error.NetworkError
        assertEquals(
            "HTTP 503 POST video.stream-io-api.com/video/call/default/call-1/join failed: Service Unavailable",
            error.message,
        )
        assertEquals(VideoErrorCode.NO_ERROR_BODY.code, error.serverErrorCode)
        assertEquals(503, error.statusCode)
        assertSame(exception, error.cause)
    }

    @Test
    fun `apiCall falls back to HTTP status and message when JSON error body omits them`() = runTest {
        val exception = httpException(
            code = 503,
            reason = "POST video.stream-io-api.com/video/call/default/call-1/join failed: Service Unavailable",
            body = """{"code":17,"unrecoverable":true}""",
        )

        val result = client.apiCall<String> { throw exception }

        val failure = result as io.getstream.result.Result.Failure
        val error = failure.value as io.getstream.result.Error.NetworkError
        assertEquals(17, error.serverErrorCode)
        assertEquals(503, error.statusCode)
        assertEquals(
            "HTTP 503 POST video.stream-io-api.com/video/call/default/call-1/join failed: Service Unavailable",
            error.message,
        )
        assertSame(exception, error.cause)
    }

    @Test
    fun `apiCall refreshes token on auth error and parses HttpException if the retry fails`() =
        runTest {
            val expiredException = httpException(
                code = 401,
                reason = "Unauthorized",
                body = """{"code":${VideoErrorCode.TOKEN_EXPIRED.code},"message":"token expired","StatusCode":401}""",
            )
            val forbiddenException = httpException(
                code = 403,
                reason = "Forbidden",
                body = """{"code":17,"message":"Can't join call, it has already ended","StatusCode":403}""",
            )
            every { client.tokenRepository.getToken() } returns "refreshed-token"

            var attempts = 0
            val result = client.apiCall<String> {
                attempts++
                if (attempts == 1) throw expiredException else throw forbiddenException
            }

            assertEquals(2, attempts)
            val failure = result as io.getstream.result.Result.Failure
            val error = failure.value as io.getstream.result.Error.NetworkError
            assertEquals("Can't join call, it has already ended", error.message)
            assertEquals(17, error.serverErrorCode)
            assertEquals(403, error.statusCode)
            assertSame(forbiddenException, error.cause)
        }

    @Test
    fun `apiCall treats non-object JSON error body as parser error`() = runTest {
        val exception = httpException(
            code = 500,
            reason = "Internal Server Error",
            body = """["unexpected"]""",
        )

        val result = client.apiCall<String> { throw exception }

        val failure = result as io.getstream.result.Result.Failure
        val error = failure.value as io.getstream.result.Error.NetworkError
        assertEquals("HTTP 500 Internal Server Error", error.message)
        assertEquals(VideoErrorCode.PARSER_ERROR.code, error.serverErrorCode)
        assertEquals(500, error.statusCode)
        assertSame(exception, error.cause)
    }

    @Test
    fun `apiCall falls back safely when JSON error fields are explicitly null`() = runTest {
        val exception = httpException(
            code = 500,
            reason = "Internal Server Error",
            body = """{"code":null,"message":null,"StatusCode":null}""",
        )

        val result = client.apiCall<String> { throw exception }

        val failure = result as io.getstream.result.Result.Failure
        val error = failure.value as io.getstream.result.Error.NetworkError
        assertEquals("HTTP 500 Internal Server Error", error.message)
        assertEquals(-1, error.serverErrorCode)
        assertEquals(500, error.statusCode)
        assertSame(exception, error.cause)
    }

    private fun httpException(code: Int, reason: String, body: String): HttpException {
        val raw = OkHttpResponse.Builder()
            .code(code)
            .message(reason)
            .protocol(Protocol.HTTP_1_1)
            .request(
                Request.Builder().url(
                    "https://video.stream-io-api.com/video/call/default/call-1/join",
                ).build(),
            )
            .build()
        return HttpException(Response.error<Any>(body.toResponseBody(), raw))
    }
}
