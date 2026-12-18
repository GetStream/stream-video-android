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
import androidx.core.content.edit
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
import io.getstream.video.android.core.socket.common.token.TokenProvider
import io.getstream.video.android.core.sounds.enableRingingCallVibrationConfig
import io.getstream.video.android.data.services.stream.StreamService
import io.getstream.video.android.datastore.delegate.StreamUserDataStore
import io.getstream.video.android.datastore.model.StreamUserPreferences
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.webrtc.Logging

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

    private const val AUTH_CACHE_PREF_NAME = "stream_demo_auth_cache"
    private const val KEY_CACHED_AUTH_ENV = "cached_auth_env"
    private const val KEY_CACHED_AUTH_USER_ID = "cached_auth_user_id"

    private var isInitialising = false

    /** Observes the deferred connect started by `loadSdk(awaitConnect = false)`. */
    private val connectObserverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val credentialCacheGate = CredentialCacheGate()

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

    /**
     * Persists [user], [apiKey], and [token] in [dataStore] together with the [environment] they
     * belong to so cold starts (including background FCM wakes) can build [StreamVideo] without
     * making a network call first.
     */
    suspend fun cacheCredentials(
        dataStore: StreamUserDataStore,
        user: User,
        apiKey: ApiKey,
        token: String,
        environment: String,
        writeGeneration: Int = credentialCacheGate.currentGeneration(),
    ) {
        credentialCacheGate.writeIfCurrent(writeGeneration) {
            dataStore.updateData { preferences ->
                (preferences ?: StreamUserPreferences()).copy(
                    user = user,
                    apiKey = apiKey,
                    userToken = token,
                )
            }
            if (::context.isInitialized) {
                context.getSharedPreferences(AUTH_CACHE_PREF_NAME, Context.MODE_PRIVATE).edit {
                    putString(KEY_CACHED_AUTH_ENV, environment)
                    putString(KEY_CACHED_AUTH_USER_ID, user.id)
                }
            }
        }
    }

    private fun hasCachedCredentialsFor(userId: String, environment: String): Boolean {
        if (!::context.isInitialized) return false
        val prefs = context.getSharedPreferences(AUTH_CACHE_PREF_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_CACHED_AUTH_ENV, null) == environment &&
            prefs.getString(KEY_CACHED_AUTH_USER_ID, null) == userId
    }

    /**
     * Removes the environment and user id that mark the cached credentials as valid.
     * Sign-out should call [discardCachedCredentials] so this clear cannot race a token refresh.
     */
    fun clearCachedCredentialMetadata() {
        if (!::context.isInitialized) return
        context.getSharedPreferences(AUTH_CACHE_PREF_NAME, Context.MODE_PRIVATE).edit {
            clear()
        }
    }

    /**
     * Forgets the signed-in user after [io.getstream.video.android.core.StreamVideo.removeClient].
     *
     * The generation captured by the live token provider is closed first, under the same lock as
     * [cacheCredentials], and only then is storage cleared. A refresh that already entered
     * [cacheCredentials] either finishes before this clear or is dropped.
     */
    suspend fun discardCachedCredentials(dataStore: StreamUserDataStore) {
        credentialCacheGate.invalidate {
            dataStore.clear()
            clearCachedCredentialMetadata()
        }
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
     * Set [awaitConnect] to false when called from [android.app.Application.onCreate] so a blocked
     * background network does not stall startup or drop an incoming push notification.
     */
    suspend fun loadSdk(
        dataStore: StreamUserDataStore,
        useRandomUserAsFallback: Boolean = true,
        localDevConfig: LocalDevConfig? = null,
        awaitConnect: Boolean = true,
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
                clearCachedCredentialMetadata()

                ChatClient.Builder(localCfg.apiKey, context)
                    .logLevel(if (BuildConfig.DEBUG) ChatLogLevel.ALL else ChatLogLevel.NOTHING)
                    .build()

                initializeStreamVideo(
                    context = context,
                    apiKey = localCfg.apiKey,
                    user = loggedInUser,
                    token = localCfg.resolveToken(),
                    loggingLevel = LoggingLevel(priority = Priority.VERBOSE),
                    dataStore = dataStore,
                    localCoordinatorAddress = localCfg.coordinatorAddress,
                    sfuId = localCfg.sfuId,
                    localTokenProvider = object : TokenProvider {
                        override suspend fun loadToken(): String = localCfg.resolveToken()
                    },
                )
            } else {
                val currentEnv = AppConfig.currentEnvironment.value!!.env
                // Load the signed-in user and any cached credentials (can be null/blank)
                val preferences = dataStore.data.firstOrNull()
                var loggedInUser = preferences?.user
                var apiKey = preferences?.apiKey.orEmpty()
                var token = preferences?.userToken.orEmpty()
                var credentialsReady = loggedInUser != null &&
                    apiKey.isNotBlank() &&
                    (loggedInUser.type == UserType.Guest || token.isNotBlank()) &&
                    hasCachedCredentialsFor(loggedInUser.id, currentEnv)

                // Create and login a random new user if user is null and we allow a random user login
                if (loggedInUser == null && useRandomUserAsFallback) {
                    val userId = UserHelper.generateRandomString()

                    val authData = StreamService.instance.getAuthData(
                        environment = currentEnv,
                        userId = userId,
                        StreamService.TOKEN_EXPIRY_TIME,
                    )

                    loggedInUser = User(id = authData.userId, role = "admin")
                    apiKey = authData.apiKey
                    token = authData.token
                    credentialsReady = true

                    // Store the data (note that this datastore belongs to the client - it's not
                    // used by the SDK directly in any way)
                    cacheCredentials(
                        dataStore = dataStore,
                        user = loggedInUser,
                        apiKey = apiKey,
                        token = token,
                        environment = currentEnv,
                    )
                }

                // If we have a logged in user (from the data store or randomly created above)
                // then we can initialise the SDK
                if (loggedInUser != null) {
                    if (!credentialsReady) {
                        val authData = StreamService.instance.getAuthData(
                            environment = currentEnv,
                            userId = loggedInUser.id,
                            StreamService.TOKEN_EXPIRY_TIME,
                        )
                        apiKey = authData.apiKey
                        token = if (loggedInUser.type == UserType.Guest) "" else authData.token
                        cacheCredentials(
                            dataStore = dataStore,
                            user = loggedInUser,
                            apiKey = apiKey,
                            token = token,
                            environment = currentEnv,
                        )
                    } else {
                        Log.d(
                            "StreamVideoInitHelper",
                            "Initialising SDK with cached credentials for user=${loggedInUser.id}, env=$currentEnv",
                        )
                    }

                    initializeStreamChat(
                        context = context,
                        apiKey = apiKey,
                        user = loggedInUser,
                    )

                    initializeStreamVideo(
                        context = context,
                        apiKey = apiKey,
                        user = loggedInUser,
                        token = token,
                        loggingLevel = LoggingLevel(
                            priority = Priority.VERBOSE,
                            webRtcLoggingLevel = Logging.Severity.LS_WARNING,
                        ),
                        dataStore = dataStore,
                    )
                }
            }
            /**
             * The `connectOnInit` flag in `StreamVideoInitHelper` is set to `false` to give us
             * manual control over the connection.
             *
             * We explicitly connect here to establish a WebSocket connection at startup.
             * This is required for end-to-end (E2E) tests, which rely on WebSocket events
             * to receive calls instead of Push Notifications (PN).
             */
            val streamVideo = StreamVideo.instanceOrNull()
            if (streamVideo == null) {
                publishConnectOutcome(ConnectOutcome.Succeeded)
            } else if (awaitConnect) {
                publishConnectOutcome(awaitConnectOutcome { streamVideo.connect() })
            } else {
                // Stay RUNNING until this connect settles. Writing FINISHED here would overwrite
                // a fast failure, and writing FAILED afterwards would emit a second terminal state.
                connectObserverScope.launch {
                    val outcome = awaitConnectOutcome { streamVideo.connectAsync().await() }
                    if (StreamVideo.instanceOrNull() !== streamVideo) return@launch
                    publishConnectOutcome(outcome)
                }
            }
        } catch (e: Exception) {
            _initState.value = InitializedState.FAILED
            Log.e("StreamVideoInitHelper", "Init failed.", e)
        } finally {
            isInitialising = false
        }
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
            val currentEnv = AppConfig.currentEnvironment.value!!.env
            // Fetch the apiKey from the backend; the returned token is intentionally discarded.
            val authData = StreamService.instance.getAuthData(
                environment = currentEnv,
                userId = guestUser.id,
                StreamService.TOKEN_EXPIRY_TIME,
            )
            cacheCredentials(
                dataStore = dataStore,
                user = guestUser,
                apiKey = authData.apiKey,
                token = "",
                environment = currentEnv,
            )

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
                dataStore = dataStore,
            )

            val streamVideo = StreamVideo.instanceOrNull()
            val outcome = if (streamVideo == null) {
                ConnectOutcome.Succeeded
            } else {
                awaitConnectOutcome { streamVideo.connect() }
            }
            publishConnectOutcome(outcome)
            if (outcome is ConnectOutcome.Failed) throw outcome.error
        } catch (e: Exception) {
            _initState.value = InitializedState.FAILED
            Log.e("StreamVideoInitHelper", "Guest init failed.", e)
            throw e
        } finally {
            isInitialising = false
        }
    }

    private fun publishConnectOutcome(outcome: ConnectOutcome) {
        when (outcome) {
            ConnectOutcome.Succeeded -> {
                Log.i("StreamVideoInitHelper", "Init successful.")
                _initState.value = InitializedState.FINISHED
            }
            is ConnectOutcome.Failed -> {
                Log.e("StreamVideoInitHelper", "Connect failed.", outcome.error)
                _initState.value = InitializedState.FAILED
            }
        }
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
        dataStore: StreamUserDataStore,
        localCoordinatorAddress: String? = null,
        sfuId: String? = null,
        localTokenProvider: TokenProvider? = null,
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
            loggingLevel = loggingLevel,
            ensureSingleInstance = false,
            localCoordinatorAddress = localCoordinatorAddress,
            callServiceConfigRegistry = callServiceConfigRegistry,
            vibrationConfig = enableRingingCallVibrationConfig(),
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
            tokenProvider = localTokenProvider ?: credentialCacheGate.currentGeneration().let { generation ->
                object : TokenProvider {
                    override suspend fun loadToken(): String {
                        val env = AppConfig.currentEnvironment.value!!.env
                        val authData = StreamService.instance.getAuthData(
                            environment = env,
                            userId = user.id,
                            StreamService.TOKEN_EXPIRY_TIME,
                        )
                        cacheCredentials(
                            dataStore = dataStore,
                            user = user,
                            apiKey = authData.apiKey,
                            token = authData.token,
                            environment = env,
                            writeGeneration = generation,
                        )
                        return authData.token
                    }
                }
            },
            callUpdatesAfterLeave = true,
            appName = "Stream Video Demo App",
            audioProcessing = NoiseCancellation(context),
            telecomConfig = TelecomConfig(context.packageName),
            connectOnInit = false,
            rejectCallWhenBusy = false,
            hlsPlayerFactory = ExoHlsPlayerFactory(),
        ).apply {
            sfuId?.takeIf { it.isNotBlank() }?.let(::forceSfuId)
        }.build()
    }
}
