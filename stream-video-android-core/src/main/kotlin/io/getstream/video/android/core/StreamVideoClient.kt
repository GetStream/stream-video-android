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
import android.media.AudioAttributes
import android.os.Looper
import androidx.collection.LruCache
import androidx.lifecycle.Lifecycle
import io.getstream.android.core.api.StreamClient
import io.getstream.android.core.api.authentication.StreamTokenProvider
import io.getstream.android.core.api.model.connection.StreamConnectionState
import io.getstream.android.core.api.model.value.StreamToken
import io.getstream.android.core.api.model.value.StreamUserId
import io.getstream.android.core.api.socket.listeners.StreamClientListener
import io.getstream.android.core.api.subscribe.StreamSubscription
import io.getstream.android.push.PushDevice
import io.getstream.android.push.PushDeviceIdType
import io.getstream.android.video.api.generated.models.AcceptCallRequest
import io.getstream.android.video.api.generated.models.AcceptCallResponse
import io.getstream.android.video.api.generated.models.BlockUserRequest
import io.getstream.android.video.api.generated.models.BlockUserResponse
import io.getstream.android.video.api.generated.models.CallAcceptedEvent
import io.getstream.android.video.api.generated.models.CallRequest
import io.getstream.android.video.api.generated.models.CallRingEvent
import io.getstream.android.video.api.generated.models.CallSettingsRequest
import io.getstream.android.video.api.generated.models.CollectUserFeedbackRequest
import io.getstream.android.video.api.generated.models.CreateGuestRequest
import io.getstream.android.video.api.generated.models.CreateGuestResponse
import io.getstream.android.video.api.generated.models.GetCallResponse
import io.getstream.android.video.api.generated.models.GetCallRingStateResponse
import io.getstream.android.video.api.generated.models.GetOrCreateCallRequest
import io.getstream.android.video.api.generated.models.GetOrCreateCallResponse
import io.getstream.android.video.api.generated.models.GoLiveRequest
import io.getstream.android.video.api.generated.models.GoLiveResponse
import io.getstream.android.video.api.generated.models.JoinCallRequest
import io.getstream.android.video.api.generated.models.JoinCallResponse
import io.getstream.android.video.api.generated.models.KickUserRequest
import io.getstream.android.video.api.generated.models.ListRecordingsResponse
import io.getstream.android.video.api.generated.models.ListTranscriptionsResponse
import io.getstream.android.video.api.generated.models.MemberRequest
import io.getstream.android.video.api.generated.models.MuteUsersResponse
import io.getstream.android.video.api.generated.models.PinRequest
import io.getstream.android.video.api.generated.models.QueryCallMembersRequest
import io.getstream.android.video.api.generated.models.QueryCallMembersResponse
import io.getstream.android.video.api.generated.models.QueryCallsRequest
import io.getstream.android.video.api.generated.models.RejectCallRequest
import io.getstream.android.video.api.generated.models.RejectCallResponse
import io.getstream.android.video.api.generated.models.ReportHLSStatsRequest
import io.getstream.android.video.api.generated.models.ReportHLSStatsResponse
import io.getstream.android.video.api.generated.models.RequestPermissionRequest
import io.getstream.android.video.api.generated.models.RingCallRequest
import io.getstream.android.video.api.generated.models.RingCallResponse
import io.getstream.android.video.api.generated.models.SendCallEventRequest
import io.getstream.android.video.api.generated.models.SendCallEventResponse
import io.getstream.android.video.api.generated.models.SendVideoReactionRequest
import io.getstream.android.video.api.generated.models.SendVideoReactionResponse
import io.getstream.android.video.api.generated.models.StartClosedCaptionsRequest
import io.getstream.android.video.api.generated.models.StartClosedCaptionsResponse
import io.getstream.android.video.api.generated.models.StartHLSBroadcastingResponse
import io.getstream.android.video.api.generated.models.StartRecordingRequest
import io.getstream.android.video.api.generated.models.StartTranscriptionRequest
import io.getstream.android.video.api.generated.models.StartTranscriptionResponse
import io.getstream.android.video.api.generated.models.StopClosedCaptionsRequest
import io.getstream.android.video.api.generated.models.StopClosedCaptionsResponse
import io.getstream.android.video.api.generated.models.StopLiveRequest
import io.getstream.android.video.api.generated.models.StopLiveResponse
import io.getstream.android.video.api.generated.models.StopTranscriptionRequest
import io.getstream.android.video.api.generated.models.StopTranscriptionResponse
import io.getstream.android.video.api.generated.models.UnblockUserRequest
import io.getstream.android.video.api.generated.models.UnpinRequest
import io.getstream.android.video.api.generated.models.UpdateCallMembersRequest
import io.getstream.android.video.api.generated.models.UpdateCallMembersResponse
import io.getstream.android.video.api.generated.models.UpdateCallRequest
import io.getstream.android.video.api.generated.models.UpdateCallResponse
import io.getstream.android.video.api.generated.models.UpdateUserPermissionsResponse
import io.getstream.android.video.api.generated.models.UserRequest
import io.getstream.android.video.api.generated.models.VideoEvent
import io.getstream.android.video.api.generated.models.WSCallEvent
import io.getstream.log.taggedLogger
import io.getstream.result.Error
import io.getstream.result.Result
import io.getstream.result.Result.Failure
import io.getstream.result.Result.Success
import io.getstream.video.android.core.analytics.AnalyticsModule
import io.getstream.video.android.core.audio.AudioExecutionContext
import io.getstream.video.android.core.call.CallBusyHandler
import io.getstream.video.android.core.call.hls.HlsPlayerFactory
import io.getstream.video.android.core.dispatchers.DispatcherProvider
import io.getstream.video.android.core.errors.VideoErrorCode
import io.getstream.video.android.core.filter.Filters
import io.getstream.video.android.core.filter.toMap
import io.getstream.video.android.core.internal.module.CoordinatorConnectionModule
import io.getstream.video.android.core.internal.module.restoreCoordinatorRequestContextFromCause
import io.getstream.video.android.core.logging.LoggingLevel
import io.getstream.video.android.core.model.EdgeData
import io.getstream.video.android.core.model.MuteUsersData
import io.getstream.video.android.core.model.PreferredVideoPublishOptions
import io.getstream.video.android.core.model.QueriedCalls
import io.getstream.video.android.core.model.QueriedMembers
import io.getstream.video.android.core.model.RejectReason
import io.getstream.video.android.core.model.SortField
import io.getstream.video.android.core.model.UpdateUserPermissionsData
import io.getstream.video.android.core.model.toRequest
import io.getstream.video.android.core.notifications.NotificationHandler
import io.getstream.video.android.core.notifications.internal.StreamNotificationManager
import io.getstream.video.android.core.notifications.internal.service.ANY_MARKER
import io.getstream.video.android.core.notifications.internal.service.CallServiceConfigRegistry
import io.getstream.video.android.core.notifications.internal.service.ServiceIntentBuilder
import io.getstream.video.android.core.notifications.internal.service.StopServiceParam
import io.getstream.video.android.core.notifications.internal.telecom.TelecomConfig
import io.getstream.video.android.core.permission.android.DefaultStreamPermissionCheck
import io.getstream.video.android.core.permission.android.StreamPermissionCheck
import io.getstream.video.android.core.recording.RecordingType
import io.getstream.video.android.core.ringing.RingStatePollingConfig
import io.getstream.video.android.core.socket.common.scope.ClientScope
import io.getstream.video.android.core.socket.common.token.TokenRepository
import io.getstream.video.android.core.sounds.CallSoundAndVibrationPlayer
import io.getstream.video.android.core.sounds.MutedRingingConfig
import io.getstream.video.android.core.sounds.RingingCallVibrationConfig
import io.getstream.video.android.core.sounds.RingingConfig
import io.getstream.video.android.core.user.StreamUserRepositoryImpl
import io.getstream.video.android.core.user.WritableUserRepository
import io.getstream.video.android.core.utils.LatencyResult
import io.getstream.video.android.core.utils.getLatencyMeasurementsOKHttp
import io.getstream.video.android.core.utils.peekErrorBody
import io.getstream.video.android.core.utils.safeCall
import io.getstream.video.android.core.utils.safeSuspendingCall
import io.getstream.video.android.core.utils.toEdge
import io.getstream.video.android.core.utils.toQueriedCalls
import io.getstream.video.android.core.utils.toQueriedMembers
import io.getstream.video.android.core.utils.toUser
import io.getstream.video.android.model.ApiKey
import io.getstream.video.android.model.Device
import io.getstream.video.android.model.StreamCallId
import io.getstream.video.android.model.User
import io.getstream.video.android.model.UserType
import io.getstream.webrtc.ManagedAudioProcessingFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import retrofit2.HttpException
import java.io.IOException
import java.util.*
import java.util.concurrent.TimeUnit

internal const val WAIT_FOR_CONNECTION_ID_TIMEOUT = 5000L
internal const val DEFAULT_CONNECTION_TIMEOUT_MS = 10_000L
internal const val MISSING_LOCATION = "missing-location"
internal const val LOCATION_HINT_TIMEOUT_MS = 2_000L
internal const val defaultAudioUsage = AudioAttributes.USAGE_VOICE_COMMUNICATION

/**
 * @param lifecycle The lifecycle used to observe changes in the process
 */
// Upper bound for the StreamClient disconnect during cleanup(), so a disconnect that never
// completes cannot keep the detached teardown coroutine, and with it this client, alive forever.
private const val CLEANUP_DISCONNECT_TIMEOUT_MS = 10_000L

internal class StreamVideoClient internal constructor(
    override val context: Context,
    internal val scope: CoroutineScope = ClientScope(),
    initialUser: User,
    internal val apiKey: ApiKey,
    internal var token: String,
    private val lifecycle: Lifecycle,
    internal val coordinatorConnectionModule: CoordinatorConnectionModule,
    internal val streamClient: StreamClient,
    internal val tokenRepository: TokenRepository,
    internal val tokenProvider: StreamTokenProvider = StreamTokenProvider {
        StreamToken.fromString(tokenRepository.getToken().ifBlank { token })
    },
    internal val streamNotificationManager: StreamNotificationManager,
    internal val userRepository: WritableUserRepository = StreamUserRepositoryImpl(initialUser),
    internal val enableCallNotificationUpdates: Boolean,
    internal val callServiceConfigRegistry: CallServiceConfigRegistry = CallServiceConfigRegistry(),
    internal val ringingConfig: RingingConfig,
    internal val mutedRingingConfig: MutedRingingConfig? = null,
    internal val vibrationConfig: RingingCallVibrationConfig,
    internal val permissionCheck: StreamPermissionCheck = DefaultStreamPermissionCheck(),
    internal val crashOnMissingPermission: Boolean = false,
    internal val appName: String? = null,
    internal val audioProcessing: ManagedAudioProcessingFactory? = null,
    internal val loggingLevel: LoggingLevel = LoggingLevel(),
    internal val connectionTimeoutInMs: Long = DEFAULT_CONNECTION_TIMEOUT_MS,
    internal val leaveAfterDisconnectSeconds: Long = 30,
    internal val ringStatePolling: RingStatePollingConfig? = RingStatePollingConfig(),
    internal val appVersion: String? = null,
    internal val enableCallUpdatesAfterLeave: Boolean = false,
    internal val enableStatsCollection: Boolean = true,
    internal val enableStereoForSubscriber: Boolean = true,
    internal val telecomConfig: TelecomConfig? = null,
    internal val rejectCallWhenBusy: Boolean = false,
    internal val hlsPlayerFactory: HlsPlayerFactory? = null,
    internal val analytics: AnalyticsModule = AnalyticsModule.getDefault(
        coordinatorConnectionModule.api,
        scope,
    ),
    /**
     * Camera publish preference for every call that has not called
     * [Call.updatePreferredPublishOptions].
     */
    internal val preferredVideoPublishOptions: PreferredVideoPublishOptions? = null,
    internal val cleanupDisconnectTimeoutMs: Long = CLEANUP_DISCONNECT_TIMEOUT_MS,
) : StreamVideo, NotificationHandler by streamNotificationManager {

    private var locationJob: Deferred<Result<String>>? = null

    /** Reads through [userRepository] so callers always see the latest identity
     *  (e.g. the server-issued guest user adopted by [setupGuestUser]). */
    public override val user: User
        get() = userRepository.user

    /** the state for the client, includes the current user */
    override val state = ClientState(this)
    internal val callBusyHandler =
        CallBusyHandler(rejectCallWhenBusy, state.activeCall, state.ringingCall)

    /**
     * Can be set from tests to be returned as a session id for the coordinator.
     */
    internal var testSessionId: String? = null

    /** if true we fail fast on errors instead of logging them */

    internal var guestUserJob: Deferred<Unit>? = null

    public override val userId: String
        get() = userRepository.user.id

    private val logger by taggedLogger("Call:StreamVideo")

    private val _events = MutableSharedFlow<VideoEvent>(extraBufferCapacity = 150)
    public override val events: SharedFlow<VideoEvent> = _events.asSharedFlow()

    private var calls = mutableMapOf<String, Call>()
    private val destroyedCalls = LruCache<Int, Call>(100)
    internal val callSoundAndVibrationPlayer = CallSoundAndVibrationPlayer(context)

    internal val audioExecutionContext = AudioExecutionContext()

    internal fun getAudioContext(): AudioExecutionContext = audioExecutionContext

    private var streamClientSubscription: StreamSubscription? = null

    private val streamClientListener = object : StreamClientListener {
        override fun onEvent(event: Any) {
            if (event is VideoEvent) {
                fireEvent(event)
            } else {
                logger.e { "[onEvent] non-VideoEvent received: ${event::class.simpleName}" }
            }
        }

        override fun onState(state: StreamConnectionState) {
            this@StreamVideoClient.state.handleStreamState(state)
        }

        override fun onError(err: Throwable) {
            logger.e(err) { "[StreamClient] error" }
        }
    }

    fun onCallCleanUp(call: Call) {
        if (enableCallUpdatesAfterLeave) {
            logger.d { "[cleanup] Call updates are required, preserve the instance: ${call.cid}" }
            destroyedCalls.put(call.hashCode(), call)
        }
        logger.d { "[cleanup] Removing call from cache: ${call.cid}" }
        calls.remove(call.cid)
    }

    override fun cleanup() {
        // remove all cached calls
        calls.clear()
        destroyedCalls.evictAll()
        // cancel the StreamClient subscription before tearing down the socket
        streamClientSubscription?.cancel()
        streamClientSubscription = null
        // Disconnect the StreamClient socket, then cancel the scope. The StreamClient runs its
        // internals (the disconnect included) on this same `scope`, so the scope must stay alive
        // until the disconnect has finished. On the main thread the disconnect runs on a detached
        // IO coroutine, so the socket teardown never blocks the UI. The suspend call is bridged
        // because cleanup() is non-suspending public API.
        val disconnectStreamClientThenCancelScope: suspend () -> Unit = {
            runCatching {
                withTimeoutOrNull(cleanupDisconnectTimeoutMs) {
                    streamClient.disconnect().getOrThrow()
                } ?: logger.e {
                    "[cleanup] StreamClient.disconnect timed out " +
                        "after ${cleanupDisconnectTimeoutMs}ms"
                }
            }.onFailure { logger.e(it) { "[cleanup] StreamClient.disconnect failed" } }
            scope.cancel()
        }
        val mainLooper = Looper.getMainLooper()
        if (mainLooper != null && Looper.myLooper() === mainLooper) {
            CoroutineScope(SupervisorJob() + DispatcherProvider.IO)
                .launch(CoroutineName("cleanup#streamClient.disconnect")) {
                    disconnectStreamClientThenCancelScope()
                }
        } else {
            runBlocking { disconnectStreamClientThenCancelScope() }
        }
        // call cleanup on the active call
        val activeCall = state.activeCall.value
        // Stop the call service if it was running

        val callConfig = callServiceConfigRegistry.get(activeCall?.type ?: ANY_MARKER)
        val runCallServiceInForeground = callConfig.runCallServiceInForeground
        if (runCallServiceInForeground) {
            safeCall {
                // buildStopIntent returns null when the service is not running.
                ServiceIntentBuilder().buildStopIntent(
                    context = context,
                    StopServiceParam(callServiceConfiguration = callConfig),
                )?.let { serviceIntent ->
                    context.stopService(serviceIntent)
                }
            }
        }
        activeCall?.leave(
            CallLeaveReason.SdkDriven(cause = SdkCause.CLIENT_CLEANUP),
        )
        audioExecutionContext.release()
        analytics.coordinatorAnalytics.endObserver()
    }

    /**
     * @see StreamVideo.createDevice
     */
    override suspend fun createDevice(pushDevice: PushDevice): Result<Device> {
        // The SDK can register an installation ID before Firebase Messaging knows it, and a push sent in that window
        // makes the backend disable the device. Firebase delivers the installation ID here once it knows it.
        val skipIfRegistered = pushDevice.idType != PushDeviceIdType.FID
        // Wait for the guest setup, so the device is registered for the guest user.
        try {
            guestUserJob?.await()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            return Failure(Error.ThrowableError("Guest user setup failed", e))
        }
        return streamNotificationManager.createDevice(pushDevice, skipIfRegistered)
    }

    /**
     * @see StreamVideo.getDevice
     */
    override fun getDevice(): Flow<Device?> {
        return streamNotificationManager.getDevice()
    }

    /**
     * @see StreamVideo.updateDevice
     */
    override suspend fun updateDevice(device: Device?) {
        return streamNotificationManager.updateDevice(device)
    }

    /**
     * Ensure that every API call runs on the IO dispatcher and has correct error handling
     */
    internal suspend fun <T : Any> apiCall(
        apiCall: suspend () -> T,
    ): Result<T> {
        return try {
            // Guest users have an asynchronous setup (createGuest) that fetches their JWT.
            // Any authenticated request that fires before that completes goes out without
            // an Authorization header and stream-auth-type "anonymous", so the backend
            // can't associate it with the guest — push device registration silently lands
            // on the wrong identity. Wait here so every API call sees the right auth.
            // Skip the wait when this apiCall is itself running inside the guest setup,
            // otherwise createGuestUser would await its own enclosing job. Let the
            // await throw if setupGuestUser failed — caught below as Result.Failure,
            // which is the right outcome (the caller didn't get a valid guest session,
            // so the request can't proceed).
            guestUserJob?.takeIf { currentCoroutineContext()[Job] !== it }?.await()
            val value = try {
                apiCall()
            } catch (e: HttpException) {
                val parsedError = parseError(e)
                // Retry once with a new token if the token is expired. Anonymous users have no
                // provider to refresh from (AnonymousStreamTokenProvider always throws), so the
                // original auth error is the result instead of a confusing IllegalStateException.
                // REST-side: tokenRepository update stays for CoordinatorAuthInterceptor until
                // HTTP is unified through core. WS-side: handled by core's StreamTokenManager
                // via the StreamTokenProvider wired at builder time.
                if (parsedError.isAuthError() && user.type != UserType.Anonymous) {
                    val newToken = tokenProvider.loadToken(StreamUserId.fromString(userId)).rawValue
                    tokenRepository.updateToken(newToken)
                    token = newToken
                    apiCall()
                } else {
                    logger.e(e) { "[apiCall] HTTP error: ${parsedError.message}" }
                    return Failure(parsedError)
                }
            }
            Success(value)
        } catch (e: HttpException) {
            val parsedError = parseError(e)
            logger.e(e) { "[apiCall] HTTP error: ${parsedError.message}" }
            Failure(parsedError)
        } catch (e: IOException) {
            val contextual = e.restoreCoordinatorRequestContextFromCause()
            logger.e(contextual) { "[apiCall] IO error: ${contextual.message}" }
            Failure(Error.ThrowableError("Safe call failed with ${contextual.message}", contextual))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.e(e) { "[apiCall] Exception occurred: ${e.message}" }
            Failure(Error.ThrowableError("Safe call failed with ${e.message}", e))
        }
    }

    /**
     * Closes the idle connections of the coordinator HTTP client so the next request opens a
     * new one. OkHttp keeps an HTTP/2 connection pooled after a request on it times out, so a
     * retry would otherwise go out on the same dead connection. Connections with a request in
     * flight, including the coordinator WebSocket, are left open.
     */
    internal suspend fun evictIdleCoordinatorConnections() {
        withContext(Dispatchers.IO) {
            coordinatorConnectionModule.http.connectionPool.evictAll()
        }
    }

    private fun Error.NetworkError.isAuthError(): Boolean = when (serverErrorCode) {
        VideoErrorCode.AUTHENTICATION_ERROR.code,
        VideoErrorCode.TOKEN_EXPIRED.code,
        VideoErrorCode.TOKEN_NOT_VALID.code,
        VideoErrorCode.TOKEN_DATE_INCORRECT.code,
        VideoErrorCode.TOKEN_SIGNATURE_INCORRECT.code,
        -> true

        else -> false
    }

    /**
     * @see StreamVideo.updateCall
     */
    suspend fun updateCall(
        type: String,
        id: String,
        request: UpdateCallRequest,
    ): Result<UpdateCallResponse> {
        logger.d { "[updateCall] type: $type, id: $id, request: $request" }
        return apiCall {
            coordinatorConnectionModule.api.updateCall(
                type = type,
                id = id,
                updateCallRequest = request,
            )
        }
    }

    private fun parseError(e: HttpException): Error.NetworkError {
        val httpStatusCode = e.code()
        val fallbackMessage = e.message?.takeIf { it.isNotBlank() } ?: "HTTP $httpStatusCode"
        val errorBody = e.peekErrorBody()
        if (errorBody.isNullOrBlank()) {
            return Error.NetworkError(
                message = fallbackMessage,
                serverErrorCode = VideoErrorCode.NO_ERROR_BODY.code,
                statusCode = httpStatusCode,
                cause = e,
            )
        }
        val jsonObject = try {
            Json.parseToJsonElement(errorBody) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return Error.NetworkError(
            message = fallbackMessage,
            serverErrorCode = VideoErrorCode.PARSER_ERROR.code,
            statusCode = httpStatusCode,
            cause = e,
        )
        val serverMessage = (jsonObject["message"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.takeIf { it.isNotBlank() }
            ?: fallbackMessage
        val serverCode = (jsonObject["code"] as? JsonPrimitive)?.intOrNull ?: -1
        val bodyStatusCode = (jsonObject["StatusCode"] as? JsonPrimitive)?.intOrNull ?: -1
        return Error.NetworkError(
            message = serverMessage,
            serverErrorCode = serverCode,
            statusCode = httpStatusCode.takeIf { it > 0 } ?: bodyStatusCode,
            cause = e,
        )
    }

    override suspend fun connectIfNotAlreadyConnected() = safeSuspendingCall {
        // Anonymous users never open a coordinator socket (iOS parity).
        if (user.type == UserType.Anonymous) return@safeSuspendingCall
        if (streamClient.connectionState.value !is StreamConnectionState.Connected) {
            streamClient.connect()
        }
    }

    init {
        // Subscribe once to the StreamClient's listener stream. Events cast to VideoEvent
        // are forwarded to the existing fireEvent(...) dispatch pipeline; connection state
        // routes through ClientState.handleStreamState (see streamClientListener.onState).
        streamClientSubscription = streamClient.subscribe(streamClientListener).getOrThrow()

        // Coordinator WS analytics now observe core's StreamClient connection state
        // (legacy VideoSocketState flow was removed with CoordinatorSocketConnection).
        scope.launch {
            analytics.coordinatorAnalytics.startObserver(streamClient.connectionState)
        }
        // Re-watch active calls whenever the coordinator socket (re)connects.
        scope.launch(CoroutineName("init#streamClient.connectionState.collect")) {
            streamClient.connectionState.collect { coreState ->
                val watchedCalls = calls
                if (coreState is StreamConnectionState.Connected && watchedCalls.isNotEmpty()) {
                    val filter = Filters.`in`("cid", watchedCalls.values.map { it.cid }).toMap()
                    queryCalls(filters = filter, watch = true).also {
                        if (it is Failure) {
                            logger.e { "Failed to re-watch calls (${it.value}" }
                        }
                    }
                }
            }
        }

        scope.launch {
            /**
             * Invoke the reject API only when the busy check is triggered from the video client.
             *
             * Network calls initiated from background notification flows may be suspended
             * by the OS, so API calls are intentionally avoided in those cases.
             */
            callBusyHandler.callBusyHandlerState.filterNotNull()
                .filter { it.source == CallBusyHandler.CallBusyHandlerCheckerSource.VIDEO_CLIENT }
                .map { it.streamCallId }.collect { streamCallId ->
                    call(streamCallId.type, streamCallId.id).reject(RejectReason.Busy)
                }
        }
    }

    var location: String? = null

    internal suspend fun getCachedLocation(): Result<String> {
        val job = loadLocationAsync()
        job.join()
        location?.let {
            return Success(it)
        }
        return selectLocation()
    }

    internal fun loadLocationAsync(): Deferred<Result<String>> {
        if (locationJob != null) return locationJob as Deferred<Result<String>>
        locationJob = scope.async { selectLocation() }
        return locationJob as Deferred<Result<String>>
    }

    internal suspend fun selectLocation(): Result<String> {
        var attempts = 0
        var lastResult: Result<String>?
        while (attempts < 3) {
            attempts += 1
            lastResult = _selectLocation()
            if (lastResult is Success) {
                location = lastResult.value
                return lastResult
            }
            delay(100L)
            if (attempts == 3) {
                return lastResult
            }
        }

        return Failure(Error.GenericError("failed to select location"))
    }

    override suspend fun connectAsync(): Deferred<Result<Long>> {
        return scope.async {
            // Anonymous users never open a coordinator socket. Fail fast without
            // touching the network — iOS parity with `connectUser` throwing MissingPermissions.
            if (user.type == UserType.Anonymous) {
                return@async Failure(
                    Error.GenericError("Anonymous users cannot connect to the coordinator WS."),
                )
            }
            val startTime = System.currentTimeMillis()
            val result = streamClient.connect()
            val duration = System.currentTimeMillis() - startTime
            result.fold(
                onSuccess = { Success(duration) },
                onFailure = { Failure(Error.ThrowableError("Error to connect user", it)) },
            )
        }
    }

    override suspend fun connect(): Result<Long> {
        return connectAsync().await()
    }

    /**
     * @see StreamVideo.deleteDevice
     */
    override suspend fun deleteDevice(device: Device): Result<Unit> {
        return streamNotificationManager.deleteDevice(device)
    }

    /**
     * Starts guest token setup through [tokenProvider] and stores the work in [guestUserJob].
     *
     * The builder calls this for guest users so [createDevice], [registerPushDevice], [apiCall]
     * and join wait until the guest JWT is on the REST auth path.
     */
    internal fun startGuestUserSetup() {
        if (guestUserJob != null) return
        guestUserJob = scope.async {
            val loadedToken = tokenProvider.loadToken(StreamUserId.fromString(user.id)).rawValue
            if (loadedToken.isBlank()) {
                throw IllegalStateException("Failed to create guest user")
            }
            tokenRepository.updateToken(loadedToken)
            token = loadedToken
            coordinatorConnectionModule.updateAuthType("jwt")
            coordinatorConnectionModule.updateToken(loadedToken)
        }
    }

    // TODO : Check if we need this block in v2
    fun setupGuestUser(user: User) {
        coordinatorConnectionModule.updateToken("")
        guestUserJob = scope.async {
            val response = createGuestUser(
                userRequest = UserRequest(
                    id = user.id,
                    image = user.image,
                    name = user.name,
                    custom = user.custom,
                ),
            )
            if (response.isFailure) {
                throw IllegalStateException("Failed to create guest user")
            }
            response.onSuccess {
                coordinatorConnectionModule.updateAuthType("jwt")
                coordinatorConnectionModule.updateToken(it.accessToken)
                // Adopt the server-issued user identity so the SDK's local user.id
                // can't drift from the JWT's user_id claim (parity with the JS SDK,
                // which connects with response.user from createGuest). Writing through
                // the repository propagates to every reader (socket, ClientState, …) at
                // once — no further mirrors required.
                userRepository.setUser(it.user.toUser().copy(type = UserType.Guest))
            }
        }
    }

    suspend fun createGuestUser(userRequest: UserRequest): Result<CreateGuestResponse> {
        return apiCall {
            coordinatorConnectionModule.api.createGuest(
                createGuestRequest = CreateGuestRequest(userRequest),
            )
        }
    }

    internal suspend fun registerPushDevice() {
        // createDevice() inside StreamNotificationManager calls api.createDevice() directly
        // rather than going through apiCall {}, so it doesn't inherit the guestUserJob await
        // guard. Wait here instead — once guestUserJob completes, the coordinator module's
        // auth headers are set to JWT, so the later (async) createDevice request lands on
        // the guest identity instead of !anon. AND-1202.
        guestUserJob?.takeIf { currentCoroutineContext()[Job] !== it }?.await()
        streamNotificationManager.registerPushDevice()
    }

    /**
     * Domain - Coordinator.
     */

    /**
     * Internal function that fires the event. It updates the client state, emits the event to
     * [events], then forwards it to the matching call (call events, then call state).
     */

    internal fun fireEvent(event: VideoEvent, cid: String = "") {
        logger.d { "Event received $event" }

        // Before the busy check: a ring dropped because this user is busy is still rejected,
        // and that reject has to name the ring it answers.
        if (event is CallRingEvent) recordRingId(event.callCid, event.ringId)

        if (!shouldProcessEvent(event)) return

        propagateEventToClientState(event)

        val selectedCid = resolveSelectedCid(event, cid)

        emitClientEvent(event)

        if (selectedCid.isEmpty()) return

        forwardToCallSubscriptions(selectedCid, event)

        if (!shouldProcessCallAcceptedEvent(event)) return

        propagateEventToCall(selectedCid, event)

        deliverToDestroyedCalls(event)
    }

    /**
     * Records a newer ring of a call (a `call.ring` event or ring push), so that accept, reject
     * and join can send its id back. A ring without an id clears the id of an older ring, and
     * creates no call object for it. A ring push without an id is not recorded at all.
     */
    internal fun recordRingId(callCid: String, ringId: String?) {
        val streamCallId = StreamCallId.fromCallCid(callCid)
        if (ringId.isNullOrBlank()) {
            calls[streamCallId.cid]?.state?.onRingReceived(null)
        } else {
            call(streamCallId.type, streamCallId.id).state.onRingReceived(ringId)
        }
    }

    internal fun shouldProcessEvent(event: VideoEvent): Boolean {
        return when (event) {
            is CallRingEvent -> callBusyHandler.shouldPropagateEvent(event)
            else -> true
        }
    }

    internal fun propagateEventToClientState(event: VideoEvent) {
        state.handleEvent(event)
    }

    internal fun resolveSelectedCid(event: VideoEvent, cid: String): String {
        if (cid.isNotEmpty()) return cid

        val callEvent = event as? WSCallEvent
        return callEvent?.getCallCID().orEmpty()
    }

    internal fun emitClientEvent(event: VideoEvent) {
        if (!_events.tryEmit(event)) {
            logger.e { "Failed to emit event to observers: [event: $event]" }
        }
    }

    internal fun forwardToCallSubscriptions(cid: String, event: VideoEvent) {
        calls[cid]?.fireEvent(event)
        notifyDestroyedCalls(event)
    }

    internal fun shouldProcessCallAcceptedEvent(event: VideoEvent): Boolean {
        if (event !is CallAcceptedEvent) return true

        val currentRingingCall = state.ringingCall.value ?: return true
        val ringingState = currentRingingCall.state.ringingState.value

        val isOutgoingOrIdle =
            ringingState is RingingState.Outgoing ||
                ringingState == RingingState.Idle

        val isDifferentCall = currentRingingCall.cid != event.callCid

        return !(isOutgoingOrIdle && isDifferentCall)
    }

    internal fun propagateEventToCall(cid: String, event: VideoEvent) {
        calls[cid]?.let { call ->
            call.state.handleEvent(event)
            call.session.value?.handleEvent(event)
            call.handleEvent(event)
        }
    }

    internal fun deliverToDestroyedCalls(event: VideoEvent) {
        deliverIntentToDestroyedCalls(event)
    }

    private fun shouldProcessDestroyedCall(event: VideoEvent, callCid: String): Boolean {
        return when (event) {
            is WSCallEvent -> event.getCallCID() == callCid
            else -> true
        }
    }

    private fun deliverIntentToDestroyedCalls(event: VideoEvent) {
        safeCall {
            destroyedCalls.snapshot().forEach { (_, call) ->
                call.let {
                    if (shouldProcessDestroyedCall(event, call.cid)) {
                        it.state.handleEvent(event)
                        it.handleEvent(event)
                    }
                }
            }
        }
    }

    private fun notifyDestroyedCalls(event: VideoEvent) {
        safeCall {
            destroyedCalls.snapshot().forEach { (_, call) ->
                if (shouldProcessDestroyedCall(event, call.cid)) {
                    call.fireEvent(event)
                }
            }
        }
    }

    internal suspend fun getCall(type: String, id: String): Result<GetCallResponse> {
        return apiCall {
            coordinatorConnectionModule.api.getCall(
                type = type,
                id = id,
                connectionId = waitForConnectionId(),
            )
        }
    }

    // caller: DIAL and wait answer
    internal suspend fun getOrCreateCall(
        type: String,
        id: String,
        memberIds: List<String>? = null,
        custom: Map<String, Any>? = null,
        settingsOverride: CallSettingsRequest? = null,
        startsAt: kotlin.time.Instant? = null,
        team: String? = null,
        ring: Boolean,
        notify: Boolean,
        video: Boolean?,
    ): Result<GetOrCreateCallResponse> {
        val members = memberIds?.map {
            MemberRequest(
                userId = it,
            )
        }

        return getOrCreateCallFullMembers(
            type = type,
            id = id,
            members = members,
            custom = custom,
            settingsOverride = settingsOverride,
            startsAt = startsAt,
            team = team,
            ring = ring,
            notify = notify,
            video = video,
        )
    }

    internal suspend fun getOrCreateCallFullMembers(
        type: String,
        id: String,
        members: List<MemberRequest>? = null,
        custom: Map<String, Any>? = null,
        settingsOverride: CallSettingsRequest? = null,
        startsAt: kotlin.time.Instant? = null,
        team: String? = null,
        ring: Boolean,
        notify: Boolean,
        video: Boolean?,
    ): Result<GetOrCreateCallResponse> {
        logger.d { "[getOrCreateCall] type: $type, id: $id, members: $members" }

        return apiCall {
            coordinatorConnectionModule.api.getOrCreateCall(
                type = type,
                id = id,
                getOrCreateCallRequest = GetOrCreateCallRequest(
                    data = CallRequest(
                        members = members,
                        custom = custom,
                        settingsOverride = settingsOverride,
                        startsAt = startsAt,
                        team = team,
                    ),
                    ring = ring,
                    notify = notify,
                    video = video,
                ),
                connectionId = waitForConnectionId(),
            )
        }
    }

    private suspend fun waitForConnectionId(): String? {
        // The Coordinator WS connection can take a moment to set up - this can be an issue
        // if we jump right into the call from a deep link and we connect the call quickly.
        // We return null on timeout. The Coordinator WS will update the connectionId later
        // after it reconnects (it will call queryCalls)
        val connectionId = withTimeoutOrNull(timeMillis = WAIT_FOR_CONNECTION_ID_TIMEOUT) {
            val connected = streamClient.connectionState
                .first { it is StreamConnectionState.Connected } as StreamConnectionState.Connected
            connected.connectionId
        }.also {
            logger.d { "[waitForConnectionId]: $it" }
        }
        return connectionId ?: testSessionId
    }

    internal suspend fun inviteUsers(
        type: String,
        id: String,
        users: List<User>,
    ): Result<Unit> {
        logger.d { "[inviteUsers] users: $users" }

        return apiCall {
            error("TODO: not support yet")
        }
    }

    /**
     * Measures and prepares the latency which describes how much time it takes to ping the server.
     *
     *
     * @return [List] of [Float] values which represent measurements from ping connections.
     */
    internal suspend fun measureLatency(edgeUrls: List<String>): List<LatencyResult> =
        withContext(scope.coroutineContext) {
            val jobs = edgeUrls.map {
                async {
                    getLatencyMeasurementsOKHttp(it)
                }
            }
            val results = jobs.awaitAll().sortedBy { it.average }
            results
        }

    suspend fun joinCall(
        type: String,
        id: String,
        create: Boolean = false,
        members: List<MemberRequest>? = null,
        custom: Map<String, Any>? = null,
        settingsOverride: CallSettingsRequest? = null,
        startsAt: kotlin.time.Instant? = null,
        team: String? = null,
        ring: Boolean = false,
        notify: Boolean = false,
        location: String,
        migratingFrom: String? = null,
        migratingFromList: List<String>? = null,
        hintHighScaleLivestreamPublisher: Boolean? = null,
        e2ee: Boolean? = null,
        playbackCapabilities: List<String>? = null,
        unifiedSessionId: String? = null,
        ringId: String? = null,
    ): Result<JoinCallResponse> {
        val joinCallRequest = JoinCallRequest(
            create = create,
            e2ee = e2ee,
            data = CallRequest(
                members = members,
                custom = custom,
                settingsOverride = settingsOverride,
                startsAt = startsAt,
                team = team,
            ),
            ring = ring,
            notify = notify,
            location = location,
            migratingFrom = migratingFrom,
            migratingFromList = migratingFromList,
            hintHighScaleLivestreamPublisher = hintHighScaleLivestreamPublisher,
            playbackCapabilities = playbackCapabilities,
            unifiedSessionId = unifiedSessionId,
            ringId = ringId,
        )

        val result = apiCall {
            coordinatorConnectionModule.api.joinCall(
                type = type,
                id = id,
                joinCallRequest = joinCallRequest,
                connectionId = waitForConnectionId(),
            )
        }
        return result
    }

    suspend fun reportHlsStats(
        type: String,
        id: String,
        request: ReportHLSStatsRequest,
    ): Result<ReportHLSStatsResponse> = apiCall {
        coordinatorConnectionModule.api.reportHLSStats(
            type = type,
            id = id,
            reportHLSStatsRequest = request,
        )
    }

    suspend fun updateMembers(
        type: String,
        id: String,
        request: UpdateCallMembersRequest,
    ): Result<UpdateCallMembersResponse> {
        return apiCall {
            coordinatorConnectionModule.api.updateCallMembers(type, id, request)
        }
    }

    internal suspend fun sendCustomEvent(
        type: String,
        id: String,
        dataJson: Map<String, Any>,
    ): Result<SendCallEventResponse> {
        logger.d { "[sendCustomEvent] callCid: $type:$id, dataJson: $dataJson" }

        return apiCall {
            coordinatorConnectionModule.api.sendCallEvent(
                type,
                id,
                SendCallEventRequest(custom = dataJson),
            )
        }
    }

    internal suspend fun queryMembersInternal(
        type: String,
        id: String,
        filter: Map<String, Any>?,
        sort: List<SortField>,
        prev: String?,
        next: String?,
        limit: Int,
    ): Result<QueryCallMembersResponse> {
        return apiCall {
            coordinatorConnectionModule.api.queryCallMembers(
                QueryCallMembersRequest(
                    type = type,
                    id = id,
                    filterConditions = filter,
                    sort = sort.map { it.toRequest() },
                    prev = prev,
                    next = next,
                    limit = limit,
                ),
            )
        }
    }

    override suspend fun queryMembers(
        type: String,
        id: String,
        filter: Map<String, Any>?,
        sort: List<SortField>,
        prev: String?,
        next: String?,
        limit: Int,
    ): Result<QueriedMembers> {
        return queryMembersInternal(
            type = type,
            id = id,
            filter = filter,
            sort = sort,
            prev = prev,
            next = next,
            limit = limit,
        ).map { it.toQueriedMembers() }
    }

    suspend fun blockUser(type: String, id: String, userId: String): Result<BlockUserResponse> {
        logger.d { "[blockUser] callCid: $type:$id, userId: $userId" }

        return apiCall {
            coordinatorConnectionModule.api.blockUser(
                type,
                id,
                BlockUserRequest(userId),
            )
        }
    }

    suspend fun unblockUser(type: String, id: String, userId: String): Result<Unit> {
        logger.d { "[unblockUser] callCid: $type:$id, userId: $userId" }

        return apiCall {
            coordinatorConnectionModule.api.unblockUser(
                type,
                id,
                UnblockUserRequest(userId),
            )
        }
    }

    suspend fun pinForEveryone(type: String, callId: String, sessionId: String, userId: String) =
        apiCall {
            coordinatorConnectionModule.api.videoPin(
                type,
                callId,
                PinRequest(
                    sessionId,
                    userId,
                ),
            )
        }

    suspend fun unpinForEveryone(type: String, callId: String, sessionId: String, userId: String) =
        apiCall {
            coordinatorConnectionModule.api.videoUnpin(
                type,
                callId,
                UnpinRequest(
                    sessionId,
                    userId,
                ),
            )
        }

    suspend fun endCall(type: String, id: String): Result<Unit> {
        return apiCall { coordinatorConnectionModule.api.endCall(type, id) }
    }

    suspend fun goLive(
        type: String,
        id: String,
        startHls: Boolean,
        startRecording: Boolean,
        startTranscription: Boolean,
    ): Result<GoLiveResponse> {
        logger.d { "[goLive] callCid: $type:$id" }

        return apiCall {
            coordinatorConnectionModule.api.goLive(
                type = type,
                id = id,
                goLiveRequest = GoLiveRequest(
                    startHls = startHls,
                    startRecording = startRecording,
                    startTranscription = startTranscription,
                ),
            )
        }
    }

    suspend fun stopLive(type: String, id: String): Result<StopLiveResponse> {
        return apiCall { coordinatorConnectionModule.api.stopLive(type, id, StopLiveRequest()) }
    }

    suspend fun muteUsers(
        type: String,
        id: String,
        muteUsersData: MuteUsersData,
    ): Result<MuteUsersResponse> {
        val request = muteUsersData.toRequest()
        return apiCall {
            coordinatorConnectionModule.api.muteUsers(type, id, request)
        }
    }

    /**
     * @see StreamVideo.queryCalls
     */
    override suspend fun queryCalls(
        filters: Map<String, Any>,
        sort: List<SortField>,
        limit: Int,
        prev: String?,
        next: String?,
        watch: Boolean,
    ): Result<QueriedCalls> {
        logger.d { "[queryCalls] filters: $filters, sort: $sort, limit: $limit, watch: $watch" }
        val request = QueryCallsRequest(
            filterConditions = filters,
            sort = sort.map { it.toRequest() },
            limit = limit,
            prev = prev,
            next = next,
            watch = watch,
        )
        val result = apiCall {
            coordinatorConnectionModule.api.queryCalls(
                queryCallsRequest = request,
                connectionId = waitForConnectionId(),
            )
        }
        if (result.isSuccess) {
            // update state for these calls
            result.onSuccess {
                it.calls.forEach { callData ->
                    val call = this.call(callData.call.type, callData.call.id)
                    call.state.updateFromResponse(callData)
                }
            }
        }

        return result.map { it.toQueriedCalls() }
    }

    suspend fun kickUser(type: String, id: String, userId: String, block: Boolean = false) = apiCall {
        coordinatorConnectionModule.api.kickUser(
            type,
            id,
            KickUserRequest(userId, block),
        )
    }

    suspend fun requestPermissions(
        type: String,
        id: String,
        permissions: List<String>,
    ): Result<Unit> {
        logger.d { "[requestPermissions] callCid: $type:$id, permissions: $permissions" }

        return apiCall {
            coordinatorConnectionModule.api.requestPermission(
                type,
                id,
                RequestPermissionRequest(permissions),
            )
        }
    }

    suspend fun startBroadcasting(type: String, id: String): Result<StartHLSBroadcastingResponse> {
        logger.d { "[startBroadcasting] callCid: $type $id" }

        return apiCall { coordinatorConnectionModule.api.startHLSBroadcasting(type, id) }
    }

    suspend fun stopBroadcasting(type: String, id: String): Result<Unit> {
        return apiCall { coordinatorConnectionModule.api.stopHLSBroadcasting(type, id) }
    }

    suspend fun startRecording(
        type: String,
        id: String,
        externalStorage: String? = null,
        recordingType: RecordingType = RecordingType.Composite,
    ): Result<Unit> {
        return apiCall {
            val req = StartRecordingRequest(externalStorage)
            coordinatorConnectionModule.api.startRecording(type, id, recordingType.toString(), req)
        }
    }

    suspend fun stopRecording(type: String, id: String, recordingType: RecordingType = RecordingType.Composite): Result<Unit> {
        return apiCall {
            coordinatorConnectionModule.api.stopRecording(type, id, recordingType.toString())
        }
    }

    suspend fun updateUserPermissions(
        type: String,
        id: String,
        updateUserPermissionsData: UpdateUserPermissionsData,
    ): Result<UpdateUserPermissionsResponse> {
        return apiCall {
            coordinatorConnectionModule.api.updateUserPermissions(
                type,
                id,
                updateUserPermissionsData.toRequest(),
            )
        }
    }

    suspend fun listRecordings(
        type: String,
        id: String,
        sessionId: String?,
    ): Result<ListRecordingsResponse> {
        return apiCall {
            coordinatorConnectionModule.api.listRecordings(type, id)
        }
    }

    suspend fun getCallRingState(
        callType: String,
        id: String,
        callSessionId: String,
    ): Result<GetCallRingStateResponse> {
        return apiCall {
            coordinatorConnectionModule.api.getCallRingState(callType, id, callSessionId)
        }
    }

    suspend fun sendReaction(
        callType: String,
        id: String,
        type: String,
        emoji: String? = null,
        custom: Map<String, Any>? = null,
    ): Result<SendVideoReactionResponse> {
        val request = SendVideoReactionRequest(type, custom = custom, emojiCode = emoji)

        logger.d { "[sendVideoReaction] callCid: $type:$id, sendReactionData: $request" }

        return apiCall {
            coordinatorConnectionModule.api.sendVideoReaction(callType, id, request)
        }
    }

    internal suspend fun collectFeedback(
        callType: String,
        id: String,
        sessionId: String,
        rating: Int,
        reason: String?,
        custom: Map<String, Any>?,
    ) = apiCall {
        coordinatorConnectionModule.api.collectUserFeedback(
            type = callType,
            id = id,
            collectUserFeedbackRequest = CollectUserFeedbackRequest(
                rating = rating,
                sdk = "stream-video-android",
                userSessionId = sessionId,
                sdkVersion = BuildConfig.STREAM_VIDEO_VERSION,
                reason = reason,
                custom = custom,
            ),
        )
    }

    /**
     * @see StreamVideo.getEdges
     */
    override suspend fun getEdges(): Result<List<EdgeData>> {
        logger.d { "[getEdges] no params" }

        return apiCall {
            val result = coordinatorConnectionModule.api.getEdges()

            result.edges.map { it.toEdge() }
        }
    }

    override fun call(type: String, id: String): Call {
        val idOrRandom = id.ifEmpty { UUID.randomUUID().toString() }

        val cid = "$type:$idOrRandom"
        return if (calls.contains(cid)) {
            calls[cid]!!
        } else {
            val call = Call(this, type, idOrRandom, user)
            calls[cid] = call
            call
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    suspend fun _selectLocation(): Result<String> {
        return apiCall {
            val url = "https://hint.stream-io-video.com/"
            val request: Request = Request.Builder().url(url).method("HEAD", null).build()
            val call = coordinatorConnectionModule.http.newCall(request)
            // Each try is bounded on its own: the join waits on this lookup, which would
            // otherwise get the coordinator's full timeout on every one of its tries.
            call.timeout().timeout(LOCATION_HINT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val response = suspendCancellableCoroutine { continuation ->
                call.enqueue(object : Callback {
                    override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                        continuation.tryResumeWithException(e)?.let {
                            continuation.completeResume(it)
                        }
                    }

                    override fun onResponse(call: okhttp3.Call, response: Response) {
                        continuation.resume(response) {
                            call.cancel()
                        }
                    }
                })
            }

            if (!response.isSuccessful) {
                throw Error("Unexpected code $response")
            }
            val locationHeader = response.headers["X-Amz-Cf-Pop"]
            locationHeader?.take(3) ?: MISSING_LOCATION
        }
    }

    /**
     * Accepts a ring. With a [ringId] the request names the ring being answered. Without one the
     * request has no body, as before ring ids existed, and the backend picks the newest pending
     * ring for this user.
     */
    internal suspend fun accept(
        type: String,
        id: String,
        ringId: String? = null,
    ): Result<AcceptCallResponse> {
        return apiCall {
            if (ringId == null) {
                coordinatorConnectionModule.api.acceptCall(type, id)
            } else {
                coordinatorConnectionModule.api.acceptCall(type, id, AcceptCallRequest(ringId))
            }
        }
    }

    internal suspend fun reject(
        type: String,
        id: String,
        reason: RejectReason? = null,
        ringId: String? = null,
    ): Result<RejectCallResponse> {
        return apiCall {
            coordinatorConnectionModule.api.rejectCall(
                type,
                id,
                RejectCallRequest(reason = reason?.alias, ringId = ringId),
            )
        }
    }

    internal suspend fun notify(type: String, id: String): Result<GetCallResponse> {
        return apiCall {
            coordinatorConnectionModule.api.getCall(type = type, id = id, notify = true)
        }
    }

    internal suspend fun ring(type: String, id: String): Result<GetCallResponse> {
        return apiCall {
            coordinatorConnectionModule.api.getCall(type = type, id = id, ring = true)
        }
    }

    internal suspend fun ring(type: String, id: String, ringCallRequest: RingCallRequest): Result<RingCallResponse> {
        return apiCall {
            coordinatorConnectionModule.api.ringCall(type = type, id = id, ringCallRequest)
        }
    }

    suspend fun startTranscription(
        type: String,
        id: String,
        externalStorage: String? = null,
    ): Result<StartTranscriptionResponse> {
        return apiCall {
            val startTranscriptionRequest =
                StartTranscriptionRequest(transcriptionExternalStorage = externalStorage)
            coordinatorConnectionModule.api.startTranscription(type, id, startTranscriptionRequest)
        }
    }

    suspend fun stopTranscription(type: String, id: String): Result<StopTranscriptionResponse> {
        return apiCall {
            coordinatorConnectionModule.api.stopTranscription(type, id, StopTranscriptionRequest())
        }
    }

    suspend fun listTranscription(type: String, id: String): Result<ListTranscriptionsResponse> {
        return apiCall {
            coordinatorConnectionModule.api.listTranscriptions(type, id)
        }
    }

    suspend fun startClosedCaptions(type: String, id: String): Result<StartClosedCaptionsResponse> {
        return apiCall {
            coordinatorConnectionModule.api.startClosedCaptions(
                type,
                id,
                StartClosedCaptionsRequest(),
            )
        }
    }

    suspend fun stopClosedCaptions(type: String, id: String): Result<StopClosedCaptionsResponse> {
        return apiCall {
            coordinatorConnectionModule.api.stopClosedCaptions(
                type,
                id,
                StopClosedCaptionsRequest(),
            )
        }
    }
}
