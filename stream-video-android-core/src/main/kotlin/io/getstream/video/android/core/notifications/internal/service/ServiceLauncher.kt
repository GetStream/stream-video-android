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

/*
 * Copyright (c) 2014-2024 Stream.io Inc. All rights reserved.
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

import android.annotation.SuppressLint
import android.app.Notification
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import io.getstream.log.taggedLogger
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.dispatchers.DispatcherProvider
import io.getstream.video.android.core.notifications.internal.Throttler
import io.getstream.video.android.core.notifications.internal.VideoPushDelegate.Companion.DEFAULT_CALL_TEXT
import io.getstream.video.android.core.notifications.internal.service.incomingcallcoordinator.Android17IncomingCallCoordinator
import io.getstream.video.android.core.notifications.internal.service.incomingcallcoordinator.PreAndroid17IncomingCallCoordinator
import io.getstream.video.android.core.notifications.internal.service.models.ServiceRoute
import io.getstream.video.android.core.notifications.internal.telecom.TelecomCallController
import io.getstream.video.android.core.notifications.internal.telecom.TelecomHelper
import io.getstream.video.android.core.notifications.internal.telecom.TelecomPermissions
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.JetpackTelecomRepository
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCall
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCallAction
import io.getstream.video.android.core.utils.isAndroid17OrHigher
import io.getstream.video.android.model.StreamCallId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class ServiceLauncher(private val client: StreamVideoClient) {

    private val logger by taggedLogger("ServiceTriggers")

    private val context = client.context
    private val serviceIntentBuilder = ServiceIntentBuilder()
    private val incomingCallPresenter = IncomingCallPresenter(client, serviceIntentBuilder)
    private val telecomHelper = TelecomHelper()
    private val telecomPermissions = TelecomPermissions()
    private val jetpackTelecomRepositoryProvider = JetpackTelecomRepositoryProvider(client)
    private val throttler = Throttler()
    private val preAndroid17IncomingCallCoordinator = PreAndroid17IncomingCallCoordinator(
        context = context,
        client = client,
        incomingCallPresenter = incomingCallPresenter,
        serviceIntentBuilder = serviceIntentBuilder,
        telecomPermissions = telecomPermissions,
        telecomHelper = telecomHelper,
        jetpackTelecomRepositoryProvider = jetpackTelecomRepositoryProvider,
    )
    private val android17IncomingCallCoordinator = Android17IncomingCallCoordinator(
        context = context,
        client = client,
        incomingCallPresenter = incomingCallPresenter,
        telecomPermissions = telecomPermissions,
        telecomHelper = telecomHelper,
        jetpackTelecomRepositoryProvider = jetpackTelecomRepositoryProvider,
        fallbackCoordinator = preAndroid17IncomingCallCoordinator,
        telecomCallController = TelecomCallController(context),
    )

    @SuppressLint("MissingPermission", "NewApi")
    fun showIncomingCall(
        callId: StreamCallId,
        callDisplayName: String?,
        callServiceConfiguration: CallServiceConfig,
        isVideo: Boolean,
        payload: Map<String, Any?>,
        notificationProvider: () -> Notification?,
    ) {
        val initialIncomingCallCoordinator = if (isAndroid17OrHigher()) {
            android17IncomingCallCoordinator
        } else {
            preAndroid17IncomingCallCoordinator
        }

        initialIncomingCallCoordinator.showIncomingCall(
            IncomingCallRequest(
                callId = callId,
                callDisplayName = callDisplayName,
                callServiceConfiguration = callServiceConfiguration,
                isVideo = isVideo,
                payload = payload,
                notificationProvider = notificationProvider,
            ),
        )
    }

    fun showOnGoingCall(call: Call, trigger: String) {
        val callConfig = client.callServiceConfigRegistry.get(call.type)
        if (!callConfig.runCallServiceInForeground) {
            return
        }
        if (call.state.serviceRoute.value == ServiceRoute.UNDECIDED) {
            call.state.updateServiceRoute(ServiceRoute.LEGACY_CALL_SERVICE)
        }
        val callId = StreamCallId.fromCallCid(call.cid)
        val serviceIntent = ServiceIntentBuilder().buildStartIntent(
            context,
            StartServiceParam(
                callId,
                trigger,
                callServiceConfiguration = callConfig,
            ),
        )
        ContextCompat.startForegroundService(context, serviceIntent)
    }

    @SuppressLint("NewApi")
    fun showOutgoingCall(call: Call, trigger: String) {
        val callConfig = client.callServiceConfigRegistry.get(call.type)
        if (!callConfig.runCallServiceInForeground) {
            return
        }
        val callId = StreamCallId.fromCallCid(call.cid)
        val serviceIntent = ServiceIntentBuilder().buildStartIntent(
            context,
            StartServiceParam(
                callId,
                trigger,
                callServiceConfiguration = callConfig,
            ),
        )

        ContextCompat.startForegroundService(context, serviceIntent)

        /**
         * TODO We don't have api to directly render text as display name. Need more research
         */
        val callDisplayName = "NOT SET YET"

        if (telecomPermissions.canUseTelecom(callConfig, context)) {
            if (telecomHelper.canUseJetpackTelecom()) {
                val existingRegistration = call.state.outgoingTelecomRegistration
                val existingRepository = call.state.jetpackTelecomRepository
                val alreadyRegisteredOrInFlight =
                    existingRepository?.isRegistered() == true ||
                        existingRepository?.isRegistrationInFlight() == true
                if (existingRegistration?.isActive == true ||
                    alreadyRegisteredOrInFlight ||
                    !call.scope.isActive
                ) {
                    return
                }

                var jetpackTelecomRepository: JetpackTelecomRepository? = null
                var registration: CompletableDeferred<Boolean>? = null
                var registrationToken: Any? = null
                try {
                    val repository = jetpackTelecomRepositoryProvider.get(callId)
                    jetpackTelecomRepository = repository

                    val appSchema = client.telecomConfig?.schema
                    val addressUri = "$appSchema:${callId.id}".toUri()
                    val formattedCallDisplayName =
                        callDisplayName?.takeIf { it.isNotBlank() } ?: DEFAULT_CALL_TEXT

                    val deferred = CompletableDeferred<Boolean>()
                    registration = deferred
                    val token = repository.beginPendingRegistration()
                    registrationToken = token
                    call.state.outgoingTelecomRegistration = deferred
                    call.state.jetpackTelecomRepository = repository

                    val registrationExceptionHandler = CoroutineExceptionHandler { _, throwable ->
                        logger.e(throwable) {
                            "[showOutgoingCall] Uncaught exception in outgoing Telecom registration"
                        }
                    }
                    val registrationJob =
                        call.scope.launch(
                            DispatcherProvider.Default + registrationExceptionHandler,
                        ) {
                            launch {
                                try {
                                    repository.registerCall(
                                        displayName = formattedCallDisplayName,
                                        address = addressUri,
                                        isIncoming = false,
                                        isVideoCall = call.state.isVideoEnabled(),
                                        onRegistered = { deferred.complete(true) },
                                        onException = { deferred.complete(false) },
                                    )
                                } finally {
                                    deferred.complete(false)
                                }
                            }
                            launch {
                                delay(2000L)
                                val result =
                                    (repository.currentCall.value as? TelecomCall.Registered)?.processAction(
                                        TelecomCallAction.Activate,
                                    )
                                logger.d { "Telecom is activated: $result" }
                            }
                        }
                    registrationJob.invokeOnCompletion {
                        repository.clearPendingRegistration(token)
                        deferred.complete(false)
                    }
                } catch (t: CancellationException) {
                    registrationToken?.let {
                        jetpackTelecomRepository?.clearPendingRegistration(
                            it,
                        )
                    }
                    registration?.complete(false)
                    throw t
                } catch (t: Throwable) {
                    logger.e(
                        t,
                    ) { "[showOutgoingCall] Failed to start outgoing Telecom registration" }
                    registrationToken?.let {
                        jetpackTelecomRepository?.clearPendingRegistration(
                            it,
                        )
                    }
                    registration?.complete(false)
                }
            }
        }
    }

    fun removeIncomingCall(
        call: Call,
        config: CallServiceConfig = DefaultCallConfigurations.default,
    ) {
        val incomingCallCoordinator = if (call.state.serviceRoute.value == ServiceRoute.TELECOM) {
            android17IncomingCallCoordinator
        } else {
            preAndroid17IncomingCallCoordinator
        }
        incomingCallCoordinator.dismissIncomingCall(StreamCallId.fromCallCid(call.cid), config)
    }

    /**
     * Throttling the service by [CallService.SERVICE_DESTROY_THROTTLE_TIME_MS] such that the stop
     * service is invoked once (at least less frequently)
     */
    fun stopService(call: Call) {
        logger.d { "[stopService]" }
        throttler.throttleFirst(CallService.SERVICE_DESTROY_THROTTLE_TIME_MS) {
            stopCallServiceInternal(call)
        }
    }

    private fun stopCallServiceInternal(call: Call) {
        logger.d { "[stopCallServiceInternal]" }
        val callConfig = client.callServiceConfigRegistry.get(call.type)
        if (isAndroid17OrHigher() &&
            call.state.serviceRoute.value == ServiceRoute.TELECOM &&
            !serviceIntentBuilder.isServiceRunning(context, callConfig.serviceClass)
        ) {
            android17IncomingCallCoordinator.finishIncomingCall(call)
            return
        }
        if (callConfig.runCallServiceInForeground) {
            val serviceIntent = serviceIntentBuilder.buildStopIntent(
                context,
                StopServiceParam(call, callConfig),
            )
            serviceIntent?.let {
                logger.d {
                    "Building stop intent, class: ${serviceIntent.component?.className} for call_id: ${call.cid}"
                }
                serviceIntent.extras?.let { logBundle(it) }
                context.startService(serviceIntent)
            }
        }
    }

    private fun logBundle(bundle: Bundle) {
        val keys = bundle.keySet()
        if (keys != null) {
            val sb = StringBuilder()
            for (key in keys) {
                val itemInBundle = bundle[key]
                val text = "key:$key, value=$itemInBundle"
                sb.append(text)
                sb.append("\n")
            }
            if (sb.toString().isNotEmpty()) {
                logger.d { " [maybeStopForegroundService], stop intent extras: $sb" }
            }
        }
    }
}
