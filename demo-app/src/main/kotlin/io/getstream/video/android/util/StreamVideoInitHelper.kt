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

package io.getstream.video.android.util

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.util.Log
import io.getstream.android.core.api.authentication.StreamTokenProvider
import io.getstream.android.core.api.model.value.StreamToken
import io.getstream.android.push.firebase.FirebasePushDeviceGenerator
import io.getstream.chat.android.client.ChatClient
import io.getstream.chat.android.client.logger.ChatLogLevel
import io.getstream.chat.android.offline.plugin.factory.StreamOfflinePluginFactory
import io.getstream.chat.android.state.plugin.config.StatePluginConfig
import io.getstream.chat.android.state.plugin.factory.StreamStatePluginFactory
import io.getstream.log.Priority
import io.getstream.video.android.BuildConfig
import io.getstream.video.android.app
import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.core.StreamVideoBuilder
import io.getstream.video.android.core.call.CallType
import io.getstream.video.android.core.config.StreamConnectionConfig
import io.getstream.video.android.core.config.StreamDiagnosticsConfig
import io.getstream.video.android.core.config.StreamMediaConfig
import io.getstream.video.android.core.config.StreamNotificationsConfig
import io.getstream.video.android.core.internal.InternalStreamVideoApi
import io.getstream.video.android.core.logging.LoggingLevel
import io.getstream.video.android.core.model.VideoCodec
import io.getstream.video.android.core.moderations.ModerationConfig
import io.getstream.video.android.core.moderations.ModerationWarningConfig
import io.getstream.video.android.core.moderations.VideoModerationConfig
import io.getstream.video.android.core.notifications.DefaultNotificationIntentBundleResolver
import io.getstream.video.android.core.notifications.DefaultStreamIntentResolver
import io.getstream.video.android.core.notifications.NotificationConfig
import io.getstream.video.android.core.notifications.handlers.CompatibilityStreamNotificationHandler
import io.getstream.video.android.core.notifications.internal.service.CallServiceConfigRegistry
import io.getstream.video.android.core.notifications.internal.service.DefaultCallConfigurations
import io.getstream.video.android.core.notifications.internal.telecom.TelecomConfig
import io.getstream.video.android.core.sounds.enableRingingCallVibrationConfig
import io.getstream.video.android.data.services.stream.GetAuthDataResponse
import io.getstream.video.android.data.services.stream.StreamService
import io.getstream.video.android.datastore.delegate.StreamUserDataStore
import io.getstream.video.android.hls.ExoHlsPlayerFactory
import io.getstream.video.android.model.ApiKey
import io.getstream.video.android.model.StreamCallId
import io.getstream.video.android.model.User
import io.getstream.video.android.model.UserType
import io.getstream.video.android.noise.cancellation.NoiseCancellation
import io.getstream.video.android.notification.LiveStreamMediaNotificationInterceptor
import io.getstream.video.android.notification.PausePlayMediaSessionCallback
import io.getstream.video.android.ui.common.StreamCallActivity
import io.getstream.video.android.ui.common.StreamCallActivityConfiguration
import io.getstream.video.android.util.config.AppConfig
import io.getstream.webrtc.Logging
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking

public enum class InitializedState {
    NOT_STARTED, RUNNING, FINISHED, FAILED
}

/**
 * Configuration for connecting to a local dev environment instead of the cloud.
 * Set [StreamVideoInitHelper.localDevConfig] before calling [StreamVideoInitHelper.loadSdk].
 *
 * Provide either [token] directly or [secret] to auto-generate a signed JWT.
 * The SFU address is resolved automatically by the local coordinator's join response.
 *
 * @property coordinatorAddress Local coordinator IP:port (e.g. "192.168.1.2:3030").
 * @property apiKey API key from the local coordinator database.
 * @property secret API secret from the local coordinator — used to sign a JWT for [userId].
 * @property userId User ID to connect as.
 * @property token Pre-generated JWT token. If null, one is generated from [secret].
 * @property sfuId Coordinator edge pin (`?sfu_id=` / `WithPinToSFUID`). When set,
 * every join / rejoin / migrate asks the coordinator for this SFU.
 */
data class LocalDevConfig(
    val coordinatorAddress: String,
    val apiKey: String,
    val userId: String,
    val secret: String? = null,
    val token: String? = null,
    val sfuId: String? = null,
) {
    init {
        require(secret != null || token != null) {
            "LocalDevConfig requires either 'secret' (to generate a token) or a pre-generated 'token'."
        }
    }

    fun resolveToken(): String = token ?: generateSignedToken()

    private fun generateSignedToken(): String {
        val secret = requireNotNull(secret)
        fun base64Url(data: ByteArray): String =
            android.util.Base64.encodeToString(
                data,
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING,
            )

        val header = base64Url(
            "{\"alg\":\"HS256\",\"typ\":\"JWT\"}".toByteArray(Charsets.UTF_8),
        )
        val now = System.currentTimeMillis() / 1000
        val payload = base64Url(
            "{\"user_id\":\"$userId\",\"iat\":$now,\"exp\":${now + 86_400}}"
                .toByteArray(Charsets.UTF_8),
        )
        val signingInput = "$header.$payload"
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val signature = base64Url(mac.doFinal(signingInput.toByteArray(Charsets.UTF_8)))
        return "$signingInput.$signature"
    }
}

@SuppressLint("StaticFieldLeak")
object StreamVideoInitHelper {

    private var isInitialising = false
    private lateinit var context: Context
    private val _initState = MutableStateFlow(InitializedState.NOT_STARTED)
    public val initializedState: StateFlow<InitializedState> = _initState
    private var testNotificationConfig: NotificationConfig? = null

    /**
     * The [CallServiceConfigRegistry] passed to the active [StreamVideo] client.
     *
     * It is exposed here so debug UI (e.g. the in-app Call Settings screen) can read and mutate
     * the live registry.
     */
    var callServiceConfigRegistry: CallServiceConfigRegistry? = null
        private set

    /**
     * Camera codec chosen on the demo Call Settings screen. Null leaves the SDK default in place.
     * [io.getstream.video.android.CallActivity] applies it on the next join.
     */
    var preferredVideoCodec: VideoCodec? = null

    fun init(appContext: Context, testNotificationConfig: NotificationConfig? = null) {
        context = appContext.applicationContext
        this.testNotificationConfig = testNotificationConfig
    }

    suspend fun reloadSdk(
        dataStore: StreamUserDataStore,
        useRandomUserAsFallback: Boolean = true,
        localDevConfig: LocalDevConfig? = null,
    ) {
        StreamVideo.removeClient()
        loadSdk(dataStore, useRandomUserAsFallback, localDevConfig)
    }

    /**
     * A helper function that will initialise the [StreamVideo] SDK and also the [ChatClient].
     * Set [useRandomUserAsFallback] to true if you want to use a guest fallback if the user is not
     * logged in.
     * Pass [localDevConfig] to bypass cloud auth and connect to a local coordinator instead.
     */
    suspend fun loadSdk(
        dataStore: StreamUserDataStore,
        useRandomUserAsFallback: Boolean = true,
        localDevConfig: LocalDevConfig? = null,
    ) = AppConfig.load(context) {
        if (StreamVideo.isInstalled) {
            _initState.value = InitializedState.FINISHED
            Log.w("StreamVideoInitHelper", "[initStreamVideo] StreamVideo is already initialised.")
            return@load
        }

        if (isInitialising) {
            _initState.value = InitializedState.RUNNING
            Log.d("StreamVideoInitHelper", "[initStreamVideo] StreamVideo is already initialising")
            return@load
        }

        isInitialising = true
        _initState.value = InitializedState.RUNNING

        try {
            if (localDevConfig != null) {
                val localCfg = localDevConfig
                val loggedInUser = User(id = localCfg.userId, role = "admin")
                dataStore.updateUser(loggedInUser)

                ChatClient.Builder(localCfg.apiKey, context)
                    .logLevel(if (BuildConfig.DEBUG) ChatLogLevel.ALL else ChatLogLevel.NOTHING)
                    .build()

                initializeStreamVideo(
                    context = context,
                    apiKey = localCfg.apiKey,
                    user = loggedInUser,
                    token = localCfg.resolveToken(),
                    loggingLevel = LoggingLevel(priority = Priority.VERBOSE),
                    localCoordinatorAddress = localCfg.coordinatorAddress,
                    sfuId = localCfg.sfuId,
                    localTokenProvider = StreamTokenProvider {
                        StreamToken.fromString(localCfg.resolveToken())
                    },
                )
            } else {
                // Load the signed-in user (can be null)
                var loggedInUser = dataStore.data.firstOrNull()?.user
                var authData: GetAuthDataResponse? = null

                // Create and login a random new user if user is null and we allow a random user login
                if (loggedInUser == null && useRandomUserAsFallback) {
                    val userId = UserHelper.generateRandomString()

                    authData = StreamService.instance.getAuthData(
                        environment = AppConfig.currentEnvironment.value!!.env,
                        userId = userId,
                        StreamService.TOKEN_EXPIRY_TIME,
                    )

                    loggedInUser = User(id = authData.userId, role = "admin")

                    // Store the data (note that this datastore belongs to the client - it's not
                    // used by the SDK directly in any way)
                    dataStore.updateUser(loggedInUser)
                }

                // If we have a logged in user (from the data store or randomly created above)
                // then we can initialise the SDK
                if (loggedInUser != null) {
                    if (authData == null) {
                        authData = StreamService.instance.getAuthData(
                            environment = AppConfig.currentEnvironment.value!!.env,
                            userId = loggedInUser.id,
                            StreamService.TOKEN_EXPIRY_TIME,
                        )
                    }

                    initializeStreamChat(
                        context = context,
                        apiKey = authData.apiKey,
                        user = loggedInUser,
                    )

                    initializeStreamVideo(
                        context = context,
                        apiKey = authData.apiKey,
                        user = loggedInUser,
                        token = authData.token,
                        loggingLevel = LoggingLevel(
                            priority = Priority.VERBOSE,
                            webRtcLoggingLevel = Logging.Severity.LS_WARNING,
                        ),
                    )
                }
            }
            /**
             * The `connectOnInit` flag in `StreamVideoInitHelper` is set to `false` to give us
             * manual control over the connection.
             *
             * We explicitly call `connect()` here to establish a WebSocket connection at startup.
             * This is required for end-to-end (E2E) tests, which rely on WebSocket events
             * to receive calls instead of Push Notifications (PN).
             */
            StreamVideo.instanceOrNull()?.connect()
            Log.i("StreamVideoInitHelper", "Init successful.")
            _initState.value = InitializedState.FINISHED
        } catch (e: Exception) {
            _initState.value = InitializedState.FAILED
            Log.e("StreamVideoInitHelper", "Init failed.", e)
        }

        isInitialising = false
    }

    /**
     * Initialises the [StreamVideo] SDK for a [UserType.Guest] user.
     * No server-side token is required — the SDK automatically calls the `/video/guest`
     * endpoint to obtain a short-lived JWT token.
     */
    suspend fun loadSdkForGuest(
        dataStore: StreamUserDataStore,
        guestUser: User,
    ) = AppConfig.load(context) {
        if (StreamVideo.isInstalled) {
            _initState.value = InitializedState.FINISHED
            return@load
        }

        isInitialising = true
        _initState.value = InitializedState.RUNNING

        try {
            // Fetch the apiKey from the backend; the returned token is intentionally discarded.
            val authData = StreamService.instance.getAuthData(
                environment = AppConfig.currentEnvironment.value!!.env,
                userId = guestUser.id,
                StreamService.TOKEN_EXPIRY_TIME,
            )
            dataStore.updateUser(guestUser)

            // Pass an empty token — the fixed StreamVideoBuilder will call /video/guest
            // automatically because user.type == UserType.Guest.
            initializeStreamVideo(
                context = context,
                apiKey = authData.apiKey,
                user = guestUser,
                token = "",
                loggingLevel = LoggingLevel(
                    priority = Priority.VERBOSE,
                    webRtcLoggingLevel = Logging.Severity.LS_WARNING,
                ),
            )

            StreamVideo.instanceOrNull()?.connect()
            _initState.value = InitializedState.FINISHED
        } catch (e: Exception) {
            _initState.value = InitializedState.FAILED
            Log.e("StreamVideoInitHelper", "Guest init failed.", e)
            throw e
        }

        isInitialising = false
    }

    private fun initializeStreamChat(
        context: Context,
        apiKey: String,
        user: User,
    ) {
        val offlinePlugin = StreamOfflinePluginFactory(context)
        val statePluginFactory = StreamStatePluginFactory(
            config = StatePluginConfig(
                backgroundSyncEnabled = true,
                userPresence = true,
            ),
            appContext = context,
        )

        val logLevel = if (BuildConfig.DEBUG) ChatLogLevel.ALL else ChatLogLevel.NOTHING
        val chatClient = ChatClient.Builder(apiKey, context)
            .withPlugins(offlinePlugin, statePluginFactory)
            .logLevel(logLevel)
            .build()

        val chatUser = io.getstream.chat.android.models.User(
            id = user.id,
            name = user.name.orEmpty(),
            image = user.image.orEmpty(),
        )

        chatClient.connectUser(
            user = chatUser,
            tokenProvider = object : io.getstream.chat.android.client.token.TokenProvider {
                override fun loadToken(): String {
                    return runBlocking {
                        val authData = StreamService.instance.getAuthData(
                            environment = AppConfig.currentEnvironment.value!!.env,
                            userId = chatUser.id,
                            StreamService.TOKEN_EXPIRY_TIME,
                        )
                        authData.token
                    }
                }
            },
        ).enqueue()
    }

    /** Sets up and returns the [StreamVideo] required to connect to the API. */
    @OptIn(InternalStreamVideoApi::class)
    private fun initializeStreamVideo(
        context: Context,
        apiKey: ApiKey,
        user: User,
        token: String,
        loggingLevel: LoggingLevel,
        localCoordinatorAddress: String? = null,
        sfuId: String? = null,
        localTokenProvider: StreamTokenProvider? = null,
    ): StreamVideo {
        val callServiceConfigRegistry = CallServiceConfigRegistry()
        callServiceConfigRegistry.apply {
            register(DefaultCallConfigurations.getLivestreamGuestCallServiceConfig())
            register(
                CallType.AudioCall.name,
                DefaultCallConfigurations.audioCall.copy(enableTelecom = true),
            )
            register(CallType.AnyMarker.name) {
                setModerationConfig(
                    ModerationConfig(
                        moderationWarningConfig = ModerationWarningConfig(
                            enable = true,
                            displayTime = 5_000L,
                        ),
                        videoModerationConfig = VideoModerationConfig(
                            enable = true,
                            blurDuration = 25_000L,
                        ),
                    ),
                )
            }
        }
        this.callServiceConfigRegistry = callServiceConfigRegistry

        return StreamVideoBuilder(
            context = context,
            apiKey = apiKey,
            user = user,
            token = token,
            notifications = StreamNotificationsConfig(
                notificationConfig = testNotificationConfig ?: NotificationConfig(
                    pushDeviceGenerators = listOf(
                        FirebasePushDeviceGenerator(
                            context = context,
                            providerName = "firebase",
                        ),
                    ),
                    hideRingingNotificationInForeground = true,
                    notificationHandler = CompatibilityStreamNotificationHandler(
                        application = context.app,
                        mediaSessionCallback = PausePlayMediaSessionCallback(),
                        updateNotificationBuilderInterceptor = LiveStreamMediaNotificationInterceptor(context),
                        hideRingingNotificationInForeground = true,
                        intentResolver = DefaultStreamIntentResolver(
                            context,
                            object : DefaultNotificationIntentBundleResolver() {

                                override fun getIncomingCallBundle(
                                    callId: StreamCallId,
                                    notificationId: Int,
                                    payload: Map<String, Any?>,
                                ): Bundle {
                                    return StreamCallActivity.callIntentBundle(
                                        callId,
                                        configuration = StreamCallActivityConfiguration(
                                            closeScreenOnCallEnded = true,
                                        ),
                                        leaveWhenLastInCall = true,
                                    )
                                }

                                override fun getOngoingCallBundle(
                                    callId: StreamCallId,
                                    notificationId: Int,
                                    payload: Map<String, Any?>,
                                ): Bundle {
                                    return StreamCallActivity.callIntentBundle(
                                        callId,
                                        configuration = StreamCallActivityConfiguration(
                                            closeScreenOnCallEnded = true,
                                        ),
                                        leaveWhenLastInCall = true,
                                    )
                                }

                                override fun getAcceptCallBundle(
                                    callId: StreamCallId,
                                    notificationId: Int,
                                    payload: Map<String, Any?>,
                                ): Bundle {
                                    return StreamCallActivity.callIntentBundle(
                                        callId,
                                        configuration = StreamCallActivityConfiguration(
                                            closeScreenOnCallEnded = true,
                                        ),
                                        leaveWhenLastInCall = true,
                                    )
                                }

                                override fun getRejectCallBundle(
                                    callId: StreamCallId,
                                    payload: Map<String, Any?>,
                                ): Bundle {
                                    return StreamCallActivity.callIntentBundle(
                                        callId,
                                        configuration = StreamCallActivityConfiguration(
                                            closeScreenOnCallEnded = true,
                                        ),
                                        leaveWhenLastInCall = true,
                                    )
                                }
                            },
                        ),
                    ),
                ),
                callServiceConfigRegistry = callServiceConfigRegistry,
                vibrationConfig = enableRingingCallVibrationConfig(),
                telecomConfig = TelecomConfig(context.packageName),
                rejectCallWhenBusy = false,
            ),
            tokenProvider = localTokenProvider ?: StreamTokenProvider {
                val authData = StreamService.instance.getAuthData(
                    environment = AppConfig.currentEnvironment.value!!.env,
                    userId = user.id,
                    StreamService.TOKEN_EXPIRY_TIME,
                )
                StreamToken.fromString(authData.token)
            },
            media = StreamMediaConfig(
                audioProcessing = NoiseCancellation(context),
                hlsPlayerFactory = ExoHlsPlayerFactory(),
            ),
            connection = StreamConnectionConfig(
                connectOnInit = false,
                callUpdatesAfterLeave = true,
                ensureSingleInstance = false,
            ),
            diagnostics = StreamDiagnosticsConfig(
                loggingLevel = loggingLevel,
                appName = "Stream Video Demo App",
            ),
        ).apply {
            localCoordinatorAddress?.let(::forceLocalCoordinatorAddress)
            sfuId?.takeIf { it.isNotBlank() }?.let(::forceSfuId)
        }.build()
    }
}
