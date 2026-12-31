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

import android.app.Notification
import android.content.Context
import android.os.Build
import androidx.lifecycle.ProcessLifecycleOwner
import io.getstream.android.core.api.StreamClient
import io.getstream.android.core.api.authentication.StreamTokenProvider
import io.getstream.android.core.api.log.StreamLoggerProvider
import io.getstream.android.core.api.model.StreamUser
import io.getstream.android.core.api.model.config.StreamClientSerializationConfig
import io.getstream.android.core.api.model.config.StreamComponentProvider
import io.getstream.android.core.api.model.config.StreamSocketConfig
import io.getstream.android.core.api.model.value.StreamApiKey
import io.getstream.android.core.api.model.value.StreamHttpClientInfoHeader
import io.getstream.android.core.api.model.value.StreamToken
import io.getstream.android.core.api.model.value.StreamUserId
import io.getstream.android.core.api.model.value.StreamWsUrl
import io.getstream.android.core.api.observers.lifecycle.StreamLifecycleMonitor
import io.getstream.android.core.api.subscribe.StreamSubscriptionManager
import io.getstream.log.AndroidStreamLogger
import io.getstream.log.StreamLog
import io.getstream.log.streamLog
import io.getstream.video.android.core.call.hls.HlsPlayerFactory
import io.getstream.video.android.core.internal.InternalStreamVideoApi
import io.getstream.video.android.core.internal.module.CoordinatorConnectionModule
import io.getstream.video.android.core.logging.LoggingLevel
import io.getstream.video.android.core.model.PreferredVideoPublishOptions
import io.getstream.video.android.core.notifications.NotificationConfig
import io.getstream.video.android.core.notifications.internal.StreamNotificationManager
import io.getstream.video.android.core.notifications.internal.service.CallServiceConfigRegistry
import io.getstream.video.android.core.notifications.internal.storage.DeviceTokenStorage
import io.getstream.video.android.core.notifications.internal.telecom.TelecomConfig
import io.getstream.video.android.core.permission.android.DefaultStreamPermissionCheck
import io.getstream.video.android.core.permission.android.StreamPermissionCheck
import io.getstream.video.android.core.ringing.RingStatePollingConfig
import io.getstream.video.android.core.socket.common.scope.ClientScope
import io.getstream.video.android.core.socket.common.scope.UserScope
import io.getstream.video.android.core.socket.common.token.TokenRepository
import io.getstream.video.android.core.socket.coordinator.v2.AnonymousStreamTokenProvider
import io.getstream.video.android.core.socket.coordinator.v2.GuestStreamTokenProvider
import io.getstream.video.android.core.socket.coordinator.v2.VideoEventSerialization
import io.getstream.video.android.core.socket.coordinator.v2.WritableUserRepository
import io.getstream.video.android.core.sounds.MutedRingingConfig
import io.getstream.video.android.core.sounds.RingingCallVibrationConfig
import io.getstream.video.android.core.sounds.RingingConfig
import io.getstream.video.android.core.sounds.defaultResourcesRingingConfig
import io.getstream.video.android.core.sounds.disableVibrationConfig
import io.getstream.video.android.core.user.StreamUserRepositoryImpl
import io.getstream.video.android.core.utils.isAndroid17OrHigher
import io.getstream.video.android.model.ApiKey
import io.getstream.video.android.model.User
import io.getstream.video.android.model.UserToken
import io.getstream.video.android.model.UserType
import io.getstream.webrtc.ManagedAudioProcessingFactory
import kotlinx.coroutines.launch
import java.net.ConnectException
import java.util.concurrent.atomic.AtomicReference

/**
 * The [StreamVideoBuilder] is used to create a new instance of the [StreamVideo] client. This is the
 * most essential class to connect to the Stream server and initialize everything you need to implement audio/video calls.
 *
 * ```kotlin
 * val client = StreamVideoBuilder(
 *      context = context,
 *      apiKey = apiKey,
 *      user = user,
 *      token = token,
 *      ringingConfig = defaultResourcesRingingConfig(context),
 *      mutedRingingConfig = defaultMutedRingingConfig(true, true),
 *      loggingLevel = LoggingLevel.BODY,
 *
 *      // ...
 * ).build()
 *```
 *
 * @property context Android [Context] to be used for initializing Android resources.
 * @property apiKey Your Stream API Key. You can find it in the dashboard.
 * @property user The user object. Can be an authenticated user, guest user or anonymous.
 * @property token The token for this user, generated using your API secret on your server.
 * @property tokenProvider Loads a new user token when the current one expires. The same provider
 * authenticates the coordinator connection and the SFU socket.
 * @property loggingLevel Represents and wraps SDK logging levels for Stream logger, HTTP interceptor and native WebRTC logging.
 * @property notificationConfig The configurations for handling push notification.
 * @property ringNotification Overwrite the default notification logic for incoming calls.
 * @property connectionTimeoutInMs Connection timeout in milliseconds. Applies both to the
 * coordinator/SFU OkHttp clients (HTTP and WebSocket upgrade) and to the SFU join-response
 * wait (time allowed for the SFU to deliver its JoinCallResponse after the socket opens).
 * Defaults to 10s.
 * @property ensureSingleInstance Verify that only 1 version of the video client exists. Prevents integration mistakes.
 * @property videoDomain URL overwrite to allow for testing against a local instance of video.
 * @property localCoordinatorAddress Local coordinator address (IP:port) to be used for testing. Leave null if not needed.
 * @property ringingConfig Sounds played for incoming and outgoing calls. See [io.getstream.video.android.core.sounds.RingingConfig].
 * @property mutedRingingConfig Whether those sounds play while the device is muted. Null keeps the default of staying silent.
 * @property permissionCheck Used to check for system permission based on call capabilities. See [StreamPermissionCheck].
 * @property crashOnMissingPermission Throw an exception or just log an error if [permissionCheck] fails.
 * @property appName Optional name for the application that is using the Stream Video SDK. Used for logging and debugging purposes.
 * @property audioProcessing The audio processor used for custom modifications to audio data within WebRTC.
 * @property callServiceConfigRegistry The audio processor used for custom modifications to audio data within WebRTC.
 * @property leaveAfterDisconnectSeconds The number of seconds to wait before leaving the call after the connection is disconnected.
 * @property ringStatePolling How an outgoing ring falls back to reading its state when the websocket stops delivering ring events. Null disables the fallback.
 * @property callUpdatesAfterLeave Whether to update the call state after leaving the call.
 * @property connectOnInit Determines whether the socket should automatically connect as soon as a user is set.
 *          If `false`, the connection is established only when explicitly requested or when core SDK features
 *          (such as audio or video calls) are used.
 *          When `false` and the socket is not connected, incoming calls will not be delivered via WebSocket events;
 *          the SDK will rely on push notifications instead.
 *          To start receiving WebSocket events, explicitly invoke `client.connect()`.
 * @property rejectCallWhenBusy Automatically rejects incoming calls when the user is already in another call.
 *          When enabled, the SDK suppresses incoming call notifications.
 *          CallRingEvent will not be propagated if there is an active or ongoing ringing call.
 * @property hlsPlayerFactory Builds the player when [io.getstream.video.android.core.Call.join]
 *          is called with `enableHlsPlayback` and the backend serves the call as HLS. Register
 *          `ExoHlsPlayerFactory` from `stream-video-android-hls`. Null by default. The factory
 *          is the player, not the opt-in: a join asks for HLS with `enableHlsPlayback`, and
 *          without a factory that flag is ignored because an HLS grant carries no SFU
 *          credentials. A call joined over HLS stays on HLS until it is left: if the host stops
 *          the HLS broadcast, or the viewer is granted permission to publish, the call is not
 *          moved to WebRTC: leave it and join a new call from [StreamVideo.call] with the same
 *          type and id.
 *
 * @see build
 * @see ClientState.connection
 *
 */

public class StreamVideoBuilder @JvmOverloads constructor(
    context: Context,
    private val apiKey: ApiKey,
    private var user: User = User.anonymous(),
    private val token: UserToken = "",
    private val tokenProvider: StreamTokenProvider = StreamTokenProvider {
        StreamToken.fromString(tokenRepository.getToken().ifBlank { token })
    },
    private val loggingLevel: LoggingLevel = LoggingLevel(),
    private val notificationConfig: NotificationConfig = NotificationConfig(),
    private val ringNotification: ((call: Call) -> Notification?)? = null,
    private val connectionTimeoutInMs: Long = DEFAULT_CONNECTION_TIMEOUT_MS,
    private var ensureSingleInstance: Boolean = true,
    private val videoDomain: String = "video.stream-io-api.com",
    private val callServiceConfigRegistry: CallServiceConfigRegistry? = null,
    private val localCoordinatorAddress: String? = null,
    private val ringingConfig: RingingConfig = defaultResourcesRingingConfig(context),
    private val mutedRingingConfig: MutedRingingConfig? = null,
    private val vibrationConfig: RingingCallVibrationConfig = disableVibrationConfig(),
    private val crashOnMissingPermission: Boolean = false,
    private val permissionCheck: StreamPermissionCheck = DefaultStreamPermissionCheck(),
    private val appName: String? = null,
    private val audioProcessing: ManagedAudioProcessingFactory? = null,
    private val leaveAfterDisconnectSeconds: Long = 30,
    private val callUpdatesAfterLeave: Boolean = false,
    private val enableStatsReporting: Boolean = true,
    @InternalStreamVideoApi
    private val enableStereoForSubscriber: Boolean = true,
    private val telecomConfig: TelecomConfig? = null,
    private val connectOnInit: Boolean = true,
    private val rejectCallWhenBusy: Boolean = false,
    private val ringStatePolling: RingStatePollingConfig? = RingStatePollingConfig(),
    private val hlsPlayerFactory: HlsPlayerFactory? = null,
    /**
     * Codec, bitrate and simulcast depth to prefer for the camera on every call.
     * A call replaces this with [Call.updatePreferredPublishOptions] before [Call.join].
     * H.264 is requested as baseline, packetization-mode 1.
     * Currently only the codec has an effect; bitrate and simulcast depth are hints the SFU may
     * ignore.
     */
    private val preferredVideoPublishOptions: PreferredVideoPublishOptions? = null,
) {
    private val context: Context = context.applicationContext
    private val scope = UserScope(ClientScope())

    private var apiUrl: String? = null
    private var wssUrl: String? = null
    private var sfuId: String? = null

    /**
     * Seam that constructs the core [StreamClient] instance. Tests substitute this lambda so they
     * can assert factory arguments without invoking core's Android-service-dependent
     * initialisation.
     */
    @InternalStreamVideoApi
    internal var streamClientFactory: (StreamClientFactoryArgs) -> StreamClient =
        ::defaultStreamClientFactory

    /**
     * Substitute the [StreamClient] factory used by [build]. Intended for preview/snapshot
     * harnesses that instantiate the video client under Paparazzi's layoutlib bridge, where
     * core's default factory reaches Android system services (e.g. WifiManager) that are
     * unavailable in the test environment.
     */
    @InternalStreamVideoApi
    public fun streamClientFactory(
        factory: (StreamClientFactoryArgs) -> StreamClient,
    ): StreamVideoBuilder = apply { streamClientFactory = factory }

    /**
     * Set the API URL to be used for the video client.
     *
     * For testing purposes only.
     */
    @InternalStreamVideoApi
    public fun forceApiUrl(value: String): StreamVideoBuilder = apply {
        apiUrl = value
    }

    /**
     * Set the WSS URL to be used for the video client.
     *
     * For testing purposes only.
     */
    @InternalStreamVideoApi
    public fun forceWssUrl(value: String): StreamVideoBuilder = apply {
        wssUrl = value
    }

    /**
     * Set the SFU id the coordinator should pin every join, rejoin and migrate to.
     *
     * For testing purposes only.
     */
    @InternalStreamVideoApi
    public fun forceSfuId(value: String): StreamVideoBuilder = apply {
        sfuId = value
    }

    /**
     * Builds the [StreamVideo] client.
     *
     * @return The [StreamVideo] client.
     *
     * @throws RuntimeException If an instance of the client already exists and [ensureSingleInstance] is set to true.
     * @throws IllegalArgumentException If [apiKey] is blank.
     * @throws IllegalArgumentException If [user] type is [UserType.Authenticated] and the [user] id is blank.
     * @throws IllegalArgumentException If [user] type is [UserType.Authenticated] and [token] is empty.
     * @throws ConnectException If the WebSocket connection fails.
     */
    public fun build(): StreamVideo {
        val lifecycle = ProcessLifecycleOwner.get().lifecycle

        val existingInstance = StreamVideo.instanceOrNull()
        if (existingInstance != null && ensureSingleInstance) {
            throw RuntimeException(
                "Creating 2 instance of the video client will cause bugs with call.state. Before creating a new client, please remove the old one. You can remove the old client using StreamVideo.removeClient()",
            )
        }

        if (apiKey.isBlank()) {
            throw IllegalArgumentException("The API key cannot be blank")
        }

        if (user.type == UserType.Authenticated && token.isBlank()) {
            throw IllegalArgumentException("The token cannot be blank for authenticated users")
        }

        if (user.type == UserType.Authenticated && user.id.isBlank()) {
            throw IllegalArgumentException(
                "The user ID cannot be empty for authenticated users",
            )
        }

        if (user.role.isNullOrBlank()) {
            user = user.copy(role = "user")
        }

        setupStreamLog()

        tokenRepository.updateToken(token)
        // This connection module class exposes the connections to the various retrofit APIs.
        val resolvedApiUrl = localCoordinatorAddress?.let {
            "http://${it.trimEnd('/')}"
        } ?: apiUrl ?: "https:///$videoDomain"
        val resolvedWssUrl = localCoordinatorAddress?.let {
            "ws://${it.trimEnd('/')}/video/connect"
        } ?: wssUrl ?: "wss://$videoDomain/video/connect"

        // Single source of truth for the SDK user. Shared with the coordinator module
        // (vestigial constructor slot) and StreamVideoClient so guest identity adoption
        // and ClientState.user stay in sync without local mirrors.
        val userRepository = StreamUserRepositoryImpl(user)

        val coordinatorConnectionModule = CoordinatorConnectionModule(
            context = context,
            scope = scope,
            apiUrl = resolvedApiUrl,
            wssUrl = resolvedWssUrl,
            connectionTimeoutInMs = connectionTimeoutInMs,
            loggingLevel = loggingLevel,
            userRepository = userRepository,
            apiKey = apiKey,
            lifecycle = lifecycle,
            tokenRepository = tokenRepository,
            pinnedSfuId = sfuId,
        )

        // Deferred write sink for GuestStreamTokenProvider: the provider is created
        // before StreamVideoClient exists, so adoption is buffered until [bind] below.
        // iOS analog: `state.user = guestInfo.user`.
        val guestUserAdoptionSink = BindableWritableUserRepository()

        // Select the core token provider based on user type — mirrors iOS's
        // `initialConnectIfRequired` dispatch.
        //  - Authenticated: the integration-supplied StreamTokenProvider.
        //  - Guest: SDK obtains the JWT via createGuest REST call. Until the token
        //    arrives, REST auth runs as "anonymous" (same as iOS's AnonymousAuth transport for
        //    createGuest); GuestStreamTokenProvider flips it to "jwt" and syncs the token into
        //    the legacy Retrofit path the moment the server issues it.
        //  - Anonymous: REST-only. Construction succeeds; connect attempts fail.
        val streamTokenProvider: StreamTokenProvider = when (user.type) {
            UserType.Authenticated -> tokenProvider
            UserType.Guest -> {
                coordinatorConnectionModule.updateAuthType("anonymous")
                GuestStreamTokenProvider(
                    api = coordinatorConnectionModule.api,
                    initialUser = user,
                    userRepository = guestUserAdoptionSink,
                    onTokenIssued = { issuedToken ->
                        coordinatorConnectionModule.updateAuthType("jwt")
                        coordinatorConnectionModule.updateToken(issuedToken)
                    },
                )
            }
            UserType.Anonymous -> {
                coordinatorConnectionModule.updateAuthType("anonymous")
                AnonymousStreamTokenProvider()
            }
        }

        // Build the core client and eagerly inject it into StreamVideoClient.
        val streamClient = streamClientFactory.invoke(
            StreamClientFactoryArgs(
                scope = scope,
                context = context,
                user = user,
                apiKey = apiKey,
                resolvedWssUrl = resolvedWssUrl,
                appName = appName,
                appVersion = null,
                lifecycle = lifecycle,
                tokenProvider = streamTokenProvider,
            ),
        )

        val deviceTokenStorage = DeviceTokenStorage(context)

        // Install the StreamNotificationManager to configure push notifications.
        val streamNotificationManager = StreamNotificationManager.install(
            context = context,
            scope = scope,
            notificationConfig = notificationConfig,
            api = coordinatorConnectionModule.api,
            deviceTokenStorage = deviceTokenStorage,
        )

        // Set call configuration
        val callConfigRegistry = createCallConfigurationRegistry(
            callServiceConfigRegistry,
        )

        // Create the client
        val client = StreamVideoClient(
            context = context,
            scope = scope,
            initialUser = user,
            apiKey = apiKey,
            token = token,
            lifecycle = lifecycle,
            coordinatorConnectionModule = coordinatorConnectionModule,
            streamClient = streamClient,
            tokenProvider = streamTokenProvider,
            streamNotificationManager = streamNotificationManager,
            userRepository = userRepository,
            enableCallNotificationUpdates = notificationConfig.enableCallNotificationUpdates,
            callServiceConfigRegistry = callConfigRegistry,
            ringingConfig = ringingConfig,
            mutedRingingConfig = mutedRingingConfig,
            permissionCheck = permissionCheck,
            crashOnMissingPermission = crashOnMissingPermission,
            appName = appName,
            audioProcessing = audioProcessing,
            loggingLevel = loggingLevel,
            connectionTimeoutInMs = connectionTimeoutInMs,
            leaveAfterDisconnectSeconds = leaveAfterDisconnectSeconds,
            ringStatePolling = ringStatePolling,
            enableCallUpdatesAfterLeave = callUpdatesAfterLeave,
            enableStatsCollection = enableStatsReporting,
            vibrationConfig = vibrationConfig,
            enableStereoForSubscriber = enableStereoForSubscriber,
            telecomConfig = telecomConfig ?: if (isAndroid17OrHigher()) {
                TelecomConfig(context.packageName)
            } else {
                null
            },
            tokenRepository = tokenRepository,
            rejectCallWhenBusy = rejectCallWhenBusy,
            hlsPlayerFactory = hlsPlayerFactory,
            preferredVideoPublishOptions = preferredVideoPublishOptions,
        )

        // Route guest identity adoption into the shared UserRepository now that the client
        // exists. Bound before the connect launch below, so no token load can race the binding.
        guestUserAdoptionSink.bind { adoptedUser -> client.state.updateUser(adoptedUser) }

        // Guest JWT is loaded through GuestStreamTokenProvider. Start that load now so
        // guestUserJob is set before registerPushDevice() and createDevice() wait on it.
        if (user.type == UserType.Guest) {
            client.startGuestUserSetup()
        }

        // Auto-register push and open the coordinator WS for any user with an
        // identity. Anonymous users don't have one, so neither path applies.
        // Guest setup runs asynchronously inside StreamVideoClient — both
        // registerPushDevice() and connectAsync() await guestUserJob before
        // touching the coordinator, so the auth headers are set by then.
        if (user.type == UserType.Authenticated || user.type == UserType.Guest) {
            scope.launch {
                try {
                    if (notificationConfig.autoRegisterPushDevice) {
                        client.registerPushDevice()
                    }
                    if (connectOnInit) {
                        val result = client.connectAsync().await()
                        result.onSuccess {
                            streamLog { "Connection succeeded! (duration: ${result.getOrNull()})" }
                        }.onError {
                            streamLog { it.message }
                        }
                    }
                } catch (e: Throwable) {
                    // If the connect continuation was resumed with an exception, we catch it here.
                    streamLog { e.message.orEmpty() }
                }
            }
        }

        // See which location is best to connect to
        scope.launch {
            val location = client.loadLocationAsync().await()
            streamLog { "location initialized: ${location.getOrNull()}" }
        }

        // Installs Stream Video instance
        StreamVideo.install(client)

        return client
    }

    private fun setupStreamLog() {
        if (!StreamLog.isInstalled) {
            // Initialize Stream internal loggers
            StreamLog.install(AndroidStreamLogger())
            StreamLog.setValidator { priority, _ -> priority.level >= loggingLevel.priority.level }
        }
    }

    internal fun createCallConfigurationRegistry(
        callServiceConfigRegistry: CallServiceConfigRegistry? = null,
    ): CallServiceConfigRegistry {
        return callServiceConfigRegistry ?: CallServiceConfigRegistry()
    }
}

/**
 * Refactor Later
 */
internal val tokenRepository = TokenRepository("")

/**
 * Aggregates the arguments handed to [StreamClient]'s factory function. Grouping them makes the
 * `streamClientFactory` seam a single-parameter lambda that is easy to substitute in tests.
 */
@InternalStreamVideoApi
public data class StreamClientFactoryArgs(
    val scope: kotlinx.coroutines.CoroutineScope,
    val context: Context,
    val user: User,
    val apiKey: ApiKey,
    val resolvedWssUrl: String,
    val appName: String?,
    val appVersion: String?,
    val lifecycle: androidx.lifecycle.Lifecycle,
    val tokenProvider: StreamTokenProvider,
)

private fun defaultStreamClientFactory(args: StreamClientFactoryArgs): StreamClient {
    val logProvider: StreamLoggerProvider = StreamLoggerProvider.defaultAndroidLogger()

    val clientInfoHeader = StreamHttpClientInfoHeader.create(
        product = "video",
        productVersion = BuildConfig.STREAM_VIDEO_VERSION,
        os = "Android",
        apiLevel = Build.VERSION.SDK_INT,
        deviceModel = Build.MODEL,
        app = args.appName ?: "unknown",
        appVersion = args.appVersion ?: "unknown",
    )

    // Guest users authenticate via jwt (JWT obtained via createGuest);
    // never use the anonymous factory for the coordinator socket.
    val socketConfig = StreamSocketConfig.jwt(
        url = StreamWsUrl.fromString(args.resolvedWssUrl),
        apiKey = StreamApiKey.fromString(args.apiKey),
        clientInfoHeader = clientInfoHeader,
    )

    val serializationConfig = StreamClientSerializationConfig.default(
        productEvents = VideoEventSerialization(),
    )

    // Route the integration-supplied Lifecycle through core's LifecycleMonitor so that the
    // legacy StreamLifecycleObserver is no longer needed on the coordinator path.
    val streamLifecycleMonitor = StreamLifecycleMonitor(
        logger = logProvider.taggedLogger("SVLifecycleMonitor"),
        lifecycle = args.lifecycle,
        subscriptionManager = StreamSubscriptionManager(
            logger = logProvider.taggedLogger("SVLifecycleSubs"),
        ),
    )

    return StreamClient(
        scope = args.scope,
        context = args.context.applicationContext,
        user = StreamUser(
            id = StreamUserId.fromString(args.user.id),
            name = args.user.name,
            imageURL = args.user.image,
            customData = args.user.custom ?: emptyMap(),
        ),
        tokenProvider = args.tokenProvider,
        products = listOf("video"),
        socketConfig = socketConfig,
        serializationConfig = serializationConfig,
        // Keep video's separate Retrofit OkHttpClient; HTTP unification through core comes later.
        httpConfig = null,
        components = StreamComponentProvider(
            logProvider = logProvider,
            lifecycleMonitor = streamLifecycleMonitor,
        ),
    )
}

/**
 * [WritableUserRepository] whose sink is bound after the [StreamVideoClient] is constructed
 * (the guest token provider is created before the client exists). A user written before
 * [bind] is buffered and delivered on binding, so no adoption is lost even if a token load
 * completes first.
 */
internal class BindableWritableUserRepository : WritableUserRepository {
    @Volatile
    private var sink: ((User) -> Unit)? = null
    private val pending = AtomicReference<User?>(null)

    fun bind(sink: (User) -> Unit) {
        this.sink = sink
        pending.getAndSet(null)?.let(sink)
    }

    override fun setUser(user: User) {
        val target = sink
        if (target != null) {
            target(user)
        } else {
            pending.set(user)
        }
    }
}
