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

import android.content.Context.POWER_SERVICE
import android.content.Intent
import android.graphics.Bitmap
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Stable
import io.getstream.android.video.generated.models.AcceptCallResponse
import io.getstream.android.video.generated.models.BlockUserResponse
import io.getstream.android.video.generated.models.CallSettingsRequest
import io.getstream.android.video.generated.models.GetCallResponse
import io.getstream.android.video.generated.models.GetOrCreateCallResponse
import io.getstream.android.video.generated.models.GoLiveResponse
import io.getstream.android.video.generated.models.JoinCallResponse
import io.getstream.android.video.generated.models.KickUserResponse
import io.getstream.android.video.generated.models.ListRecordingsResponse
import io.getstream.android.video.generated.models.ListTranscriptionsResponse
import io.getstream.android.video.generated.models.MemberRequest
import io.getstream.android.video.generated.models.MuteUsersResponse
import io.getstream.android.video.generated.models.OwnCapability
import io.getstream.android.video.generated.models.PinResponse
import io.getstream.android.video.generated.models.RejectCallResponse
import io.getstream.android.video.generated.models.RingCallRequest
import io.getstream.android.video.generated.models.RingCallResponse
import io.getstream.android.video.generated.models.SendCallEventResponse
import io.getstream.android.video.generated.models.SendReactionResponse
import io.getstream.android.video.generated.models.StartTranscriptionResponse
import io.getstream.android.video.generated.models.StopLiveResponse
import io.getstream.android.video.generated.models.StopTranscriptionResponse
import io.getstream.android.video.generated.models.UnpinResponse
import io.getstream.android.video.generated.models.UpdateCallMembersResponse
import io.getstream.android.video.generated.models.UpdateCallResponse
import io.getstream.android.video.generated.models.UpdateUserPermissionsResponse
import io.getstream.android.video.generated.models.VideoEvent
import io.getstream.log.taggedLogger
import io.getstream.result.Error
import io.getstream.result.Result
import io.getstream.result.Result.Failure
import io.getstream.video.android.core.analytics.call.CallAnalytics
import io.getstream.video.android.core.analytics.call.observer.model.JoinAnalyticsModel
import io.getstream.video.android.core.call.EmptyRtcSession
import io.getstream.video.android.core.call.RtcSession
import io.getstream.video.android.core.call.audio.InputAudioFilter
import io.getstream.video.android.core.call.components.CallApiClient
import io.getstream.video.android.core.call.components.CallConnectivityMonitor
import io.getstream.video.android.core.call.components.CallEventManager
import io.getstream.video.android.core.call.components.CallIceConnectionMonitor
import io.getstream.video.android.core.call.components.CallJoinCoordinator
import io.getstream.video.android.core.call.components.CallLifecycleManager
import io.getstream.video.android.core.call.components.CallMediaManager
import io.getstream.video.android.core.call.components.CallReconnector
import io.getstream.video.android.core.call.components.CallRenderer
import io.getstream.video.android.core.call.components.CallSessionManager
import io.getstream.video.android.core.call.components.CallStatsReporter
import io.getstream.video.android.core.call.components.ClientCallRegistry
import io.getstream.video.android.core.call.components.MediaManagerFactory
import io.getstream.video.android.core.call.components.NoiseCancellationPolicy
import io.getstream.video.android.core.call.components.RtcSessionFactory
import io.getstream.video.android.core.call.components.SessionMonitor
import io.getstream.video.android.core.call.connection.StreamPeerConnectionFactory
import io.getstream.video.android.core.call.hls.CoordinatorHlsStatsDelivery
import io.getstream.video.android.core.call.hls.HlsPlayer
import io.getstream.video.android.core.call.hls.HlsStatsConfig
import io.getstream.video.android.core.call.hls.HlsStatsReporter
import io.getstream.video.android.core.call.scope.ScopeProvider
import io.getstream.video.android.core.call.scope.ScopeProviderImpl
import io.getstream.video.android.core.call.video.VideoFilter
import io.getstream.video.android.core.closedcaptions.ClosedCaptionsSettings
import io.getstream.video.android.core.e2ee.E2EEManager
import io.getstream.video.android.core.e2ee.StreamEncryptionManager
import io.getstream.video.android.core.events.VideoEventListener
import io.getstream.video.android.core.internal.InternalStreamVideoApi
import io.getstream.video.android.core.model.PreferredVideoPublishOptions
import io.getstream.video.android.core.model.PreferredVideoResolution
import io.getstream.video.android.core.model.QueriedMembers
import io.getstream.video.android.core.model.RejectReason
import io.getstream.video.android.core.model.SortField
import io.getstream.video.android.core.model.VideoTrack
import io.getstream.video.android.core.notifications.internal.telecom.TelecomCallController
import io.getstream.video.android.core.recording.RecordingType
import io.getstream.video.android.core.ringing.RingJoinSource
import io.getstream.video.android.core.ringing.RingStatePoller
import io.getstream.video.android.core.socket.common.scope.ClientScope
import io.getstream.video.android.core.socket.common.scope.UserScope
import io.getstream.video.android.core.socket.sfu.state.SfuSocketState
import io.getstream.video.android.core.trace.PeerConnectionTraceKey
import io.getstream.video.android.core.utils.SerialProcessor
import io.getstream.video.android.core.utils.StreamRefCountedSingleFlightProcessor
import io.getstream.video.android.core.utils.debugOnly
import io.getstream.video.android.core.utils.safeCall
import io.getstream.video.android.core.utils.safeCallWithDefault
import io.getstream.video.android.model.User
import io.getstream.webrtc.android.ui.VideoTextureViewRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.threeten.bp.OffsetDateTime
import org.webrtc.EglBase
import org.webrtc.audio.JavaAudioDeviceModule.AudioSamples
import stream.video.sfu.models.ClientCapability
import stream.video.sfu.models.PublishOption
import stream.video.sfu.models.TrackType
import stream.video.sfu.models.WebsocketReconnectStrategy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@Deprecated(
    message = "No longer used internally. The reconnect deadline is now driven by the server's " +
        "fastReconnectDeadlineSeconds. This constant will be removed in a future release.",
    level = DeprecationLevel.WARNING,
)
const val sfuReconnectTimeoutMillis = 30_000

/**
 * The call class gives you access to all call level API calls
 *
 * @sample
 *
 * val call = client.call("default", "123")
 * val result = call.create() // update, get etc.
 * // join the call and get audio/video
 * val result = call.join()
 *
 */
@Stable
public class Call(
    internal val client: StreamVideo,
    val type: String,
    val id: String,
    val user: User,
) {
    internal val clientImpl = client as StreamVideoClient
    internal val scopeProvider: ScopeProvider = ScopeProviderImpl(clientImpl.scope)

    private val logger by taggedLogger("Call:$type:$id")
    private val supervisorJob = SupervisorJob()
    internal var powerManager: PowerManager? = null

    internal val scope = CoroutineScope(clientImpl.scope.coroutineContext + supervisorJob)

    private val acceptFlight = StreamRefCountedSingleFlightProcessor(scope)
    private val acceptJoinAnswerFlight = StreamRefCountedSingleFlightProcessor(scope)
    private val acceptedOnce = AtomicReference<Result.Success<AcceptCallResponse>?>(null)
    private val answeredJoin = AtomicReference<Result.Success<RtcSession>?>(null)
    private val joinStartReported = AtomicBoolean(false)

    /** Delegate that owns the live RTC session state and reconnect bookkeeping. */
    private val sessionManager = CallSessionManager()

    /**
     * Session handles all real time communication for video and audio.
     *
     * This is the read path for collaborators outside the decomposition — `CallStats`,
     * `StreamVideoClient`, `ActiveStateGate`, the media session controller and [Debug]. Components
     * under `call.components` take [CallSessionManager] directly rather than reading it from here.
     */
    // TODO(v2): hand those consumers the CallSessionManager and drop this accessor. Blocked on
    //  binary compatibility today: CallStats' constructor is published ABI, and adding a parameter
    //  replaces it rather than overloading it (defaults are source-level only). CallSessionManager
    //  is also internal, so it cannot appear in a public signature at all.
    internal val session: StateFlow<RtcSession?> get() = sessionManager.session

    /**
     * Plays the call's HLS broadcast. Set while [CallState.playbackType] is
     * [io.getstream.video.android.core.model.PlaybackType.Hls], null otherwise. Read by the HLS
     * renderer in `stream-video-android-hls`.
     */
    @InternalStreamVideoApi
    public val hlsPlayer: StateFlow<HlsPlayer?> get() = sessionManager.hlsPlayer

    /**
     * Whether the viewer has paused the HLS broadcast with [setHlsPlaybackPaused]. False unless
     * it was set. [leave] clears it, including a pause made before [join]. A renderer uses it
     * to show the pause, so the icon survives the renderer leaving the screen, for example while
     * the host is backstage.
     *
     * This is the viewer's own pause, not [CallState.hlsPlaybackState]: that is also
     * [io.getstream.video.android.core.call.hls.HlsPlaybackState.Paused] when the system holds
     * playback, such as during a phone call.
     */
    public val hlsPlaybackPaused: StateFlow<Boolean> get() = sessionManager.hlsPaused

    var sessionId: String
        get() = sessionManager.sessionId
        set(value) {
            sessionManager.sessionId = value
        }

    // Unit-test only hook for replacing RtcSession construction.
    // TODO(v2): replace this with a proper dependency injection boundary.
    internal var unitTestRtcSessionFactory: (() -> RtcSession)? = null

    /**
     * Creates [RtcSession] instances for join / rejoin / migrate. Captures `this` so the
     * session's Call dependency never leaks into the join/reconnect orchestrators, and hands it
     * the [CallSessionManager] directly so session identity and reconnect timings are read from
     * their owner rather than routed back through this facade.
     */
    private val sessionFactory = RtcSessionFactory {
            sessionId, sessionCounter, sfuUrl, sfuWsUrl, sfuToken, sfuName, iceServers ->
        unitTestRtcSessionFactory?.invoke() ?: RtcSession(
            client = clientImpl,
            sessionCounter = sessionCounter,
            powerManager = powerManager,
            call = this,
            sessionManager = sessionManager,
            sessionId = sessionId,
            apiKey = clientImpl.apiKey,
            lifecycle = clientImpl.coordinatorConnectionModule.lifecycle,
            sfuUrl = sfuUrl,
            sfuWsUrl = sfuWsUrl,
            sfuToken = sfuToken,
            sfuName = sfuName,
            remoteIceServers = iceServers,
            sfuAnalytics = callAnalytics.sfuAnalytics.apply {
                sfuAnalyticsStateHolder.updateSfuId(sfuName)
            },
        )
    }

    /** Creates the [EmptyRtcSession] that the first join returns for HLS playback. */
    private val playbackSessionFactory: () -> RtcSession = {
        EmptyRtcSession(
            client = clientImpl,
            call = this,
            sessionManager = sessionManager,
            sessionId = sessionManager.sessionId,
            apiKey = clientImpl.apiKey,
            lifecycle = clientImpl.coordinatorConnectionModule.lifecycle,
            sfuAnalytics = callAnalytics.sfuAnalytics,
        )
    }

    /**
     * The call's registration in the client-level ringing / active / telecom registries. Every
     * operation needs this instance, which the extracted components deliberately don't hold.
     */
    private val callRegistry = object : ClientCallRegistry {
        override fun markRinging() {
            clientImpl.state._ringingCall.value = this@Call
        }

        override fun registerOutgoingRing() {
            client.state.addRingingCall(this@Call, RingingState.Outgoing())
        }

        override suspend fun awaitOutgoingTelecomRegistration() {
            state.awaitOutgoingTelecomRegistration()
        }

        override fun markActive() {
            client.state.setActiveCall(this@Call)
        }

        override fun markAccepted() {
            clientImpl.state.transitionToAcceptCall(this@Call)
        }

        override fun detach() {
            if (id == client.state.activeCall.value?.id) {
                client.state.removeActiveCall(this@Call) // Will also stop CallService
            }
            if (id == client.state.ringingCall.value?.id) {
                client.state.removeRingingCall(this@Call)
            }
            TelecomCallController(client.context).leaveCall(this@Call)
            clientImpl.onCallCleanUp(this@Call)
        }
    }

    // ---------------------------------------------------------------------------------------
    // Component graph. Declaration order is load-bearing: Kotlin initialises properties top to
    // bottom, so a component can only take a collaborator directly if that collaborator is
    // declared above it.
    //
    // A `() -> T` parameter below is never an ordering accident; it is one of three things:
    //  - a cycle: two components need each other, so the later one is injected as a provider
    //  - a deferral: `eglBase` stays lazy so the native EGL context is only created if used
    //  - a live read: mutable state such as `reconnectDeadlineMillis`, where the component needs
    //    the current value rather than a snapshot taken at construction
    // ---------------------------------------------------------------------------------------

    /**
     * EGL base context shared between peerConnectionFactory and mediaManager
     * to break circular dependency.
     *
     * Child contexts (capture helpers, video renderers) keep this alive. [requestEglBaseRelease]
     * runs after leave teardown; the context is destroyed once the last renderer detaches.
     */
    private val eglLock = Any()
    private var eglBaseOrNull: EglBase? = null
    private var eglUsers = 0
    private var eglReleaseRequested = false
    internal var eglBaseFactory: () -> EglBase = { EglBase.create() }

    internal val eglBase: EglBase
        get() = synchronized(eglLock) {
            eglBaseOrNull ?: eglBaseFactory().also {
                eglBaseOrNull = it
            }
        }

    /**
     * Returns the shared [EglBase] for a video renderer, incrementing the active user count only
     * when [registerRelease] returns true (first init for that view). Returns null once
     * [requestEglBaseRelease] has run so teardown cannot create a context that is never freed.
     */
    internal fun retainEglBaseForRenderer(registerRelease: () -> Boolean): EglBase? =
        synchronized(eglLock) {
            if (eglReleaseRequested) return null
            val base = eglBaseOrNull ?: eglBaseFactory().also { eglBaseOrNull = it }
            if (registerRelease()) {
                eglUsers++
            }
            base
        }

    /** A video renderer released the child context created from [eglBase]. */
    internal fun releaseEglBaseUser() {
        val toRelease = synchronized(eglLock) {
            eglUsers = (eglUsers - 1).coerceAtLeast(0)
            if (eglUsers == 0 && eglReleaseRequested) {
                eglBaseOrNull.also { eglBaseOrNull = null }
            } else {
                null
            }
        }
        toRelease?.let { safeCall { it.release() } }
    }

    /**
     * Drops this call's reference to [eglBase]. No-op while a renderer still holds a child
     * context; that renderer releases the root when it detaches.
     */
    internal fun requestEglBaseRelease() {
        val toRelease = synchronized(eglLock) {
            eglReleaseRequested = true
            if (eglUsers == 0) {
                eglBaseOrNull.also { eglBaseOrNull = null }
            } else {
                null
            }
        }
        toRelease?.let { safeCall { it.release() } }
    }

    /** Recreates the shared EGL context after a previous leave released it. */
    internal fun resetEglAfterRelease() {
        synchronized(eglLock) {
            if (!eglReleaseRequested && eglBaseOrNull != null) return
            // Keep a still-attached renderer context; only drop the user count once leave
            // already released the root.
            if (eglBaseOrNull == null) {
                eglUsers = 0
            }
            eglReleaseRequested = false
        }
    }

    /** Delegate that restarts ICE when the publisher/subscriber connections drop. */
    private val iceMonitor: CallIceConnectionMonitor =
        CallIceConnectionMonitor(type, id, scope, sessionManager)

    /** Delegate that owns the event flow, subscriptions and event dispatch. */
    private val eventManager = CallEventManager(
        type,
        id,
        scope,
        reconnector = { reconnector },
        onHlsBroadcastingStarted = { joinCoordinator.onHlsBroadcastingStarted(it) },
    )

    // Must be initialized before `state` — CallState → SortedParticipantsState
    // launches a coroutine that reads `call.events` (leaking-this race).
    val events: MutableSharedFlow<VideoEvent> = eventManager.events

    /** The call state contains all state such as the participant list, reactions etc */
    val state = CallState(client, this, user, scope)

    internal val callAnalytics =
        CallAnalytics(
            clientImpl.context,
            this.id,
            this.type,
            state.me,
            state.connection,
            state.participants,
            client.state.clientEventReporter,
            scope,
        )

    /** Delegate that periodically collects and reports WebRTC stats. */
    private val statsReporter = CallStatsReporter(type, id, scope, sessionManager, state)

    /** Delegate that wraps all coordinator (REST) API calls for this call. */
    private val apiClient = CallApiClient(
        type = type,
        id = id,
        state = state,
        clientImpl = clientImpl,
        scope = scope,
        callSessionId = { sessionId },
        callRegistry = callRegistry,
        callAnalytics = callAnalytics,
        sessionManager = sessionManager,
        e2eeRequested = { e2eeManager != null },
        hasLeaveStarted = { lifecycle.hasLeaveStarted() },
        withLeaveLock = { block -> lifecycle.withLeaveLock(block) },
    )

    /**
     * Set immediately before a ring drives a join, and read once when the join lifecycle opens.
     *
     * A local-only value: it never reaches the coordinator with the join request, and reading it
     * clears it, so a source can only ever be attributed to the join it was set for. A later
     * reconnect opening its own lifecycle inherits nothing.
     */
    private val pendingJoinSource = AtomicReference<RingJoinSource?>(null)

    internal fun setJoinSource(source: RingJoinSource) {
        pendingJoinSource.set(source)
    }

    internal fun consumeJoinSource(): RingJoinSource? = pendingJoinSource.getAndSet(null)

    /**
     * Delegate that reads the ring state when an outgoing ring stops hearing from the websocket.
     * Driven by [CallState], which owns the ringing lifecycle.
     */
    private var _ringStatePoller: RingStatePoller? = null

    /**
     * Created on first use rather than with the call: only an outgoing ring ever polls, and most
     * calls never ring at all.
     */
    internal val ringStatePoller: RingStatePoller
        get() = _ringStatePoller ?: RingStatePoller(
            // The call's job, so polling dies with the call it belongs to, but a real IO
            // dispatcher rather than the call scope's own: this is a wall-clock watchdog bounded
            // by a wall-clock ring window, and DispatcherProvider.IO is replaceable, so on a test
            // scheduler its delays collapse and its network reads become someone else's to
            // drain. Only the dispatcher is overridden; cancellation still follows the call.
            scope = CoroutineScope(scope.coroutineContext + Dispatchers.IO),
            config = clientImpl.ringStatePolling,
            now = { SystemClock.elapsedRealtime() },
            fetch = { callSessionId -> apiClient.getRingState(callSessionId) },
            onRingState = { state.updateFromRingState(it) },
        ).also { _ringStatePoller = it }

    /** Stops polling if it was ever started, without creating a poller just to stop it. */
    internal fun stopRingStatePolling() {
        _ringStatePoller?.stop()
    }

    /**
     * Records that a ring event arrived. A no-op before the first poller exists, which is correct:
     * [RingStatePoller.start] begins its own quiet period.
     */
    internal fun recordRingParticipantStatusUpdate() {
        _ringStatePoller?.onRingParticipantStatusUpdate()
    }

    /**
     * Creates [MediaManagerImpl] for this call. Captures `this` (and the test hook) so
     * [CallMediaManager] never needs a Call reference.
     */
    private val mediaManagerFactory = MediaManagerFactory { audioUsage, audioUsageProvider ->
        testInstanceProvider.mediaManagerCreator?.invoke()
            ?: MediaManagerImpl(
                clientImpl.context,
                this,
                scope,
                eglBase.eglBaseContext,
                audioUsage,
                audioUsageProvider,
            )
    }

    /** Delegate that owns the peer-connection factory, media manager and audio pipeline. */
    private val media = CallMediaManager(
        type = type,
        id = id,
        clientImpl = clientImpl,
        scope = scope,
        state = state,
        sessionManager = sessionManager,
        eglBase = { eglBase },
        mediaManagerFactory = mediaManagerFactory,
        resetEglAfterRelease = { resetEglAfterRelease() },
    )

    /** Delegate that owns leave / end / cleanup teardown and the destroyed flag. */
    private val lifecycle: CallLifecycleManager = CallLifecycleManager(
        clientImpl = clientImpl,
        sessionManager = sessionManager,
        scopeProvider = scopeProvider,
        callRegistry = callRegistry,
        // Lets the REST calls queued before leave finish before the scope is torn down.
        shutDownJobs = {
            UserScope(ClientScope()).launch {
                supervisorJob.children.forEach { it.join() }
                supervisorJob.cancel()
            }
            scope.cancel()
            // Cancelling the scope already reaches the poller, which runs on the call's job.
            // Stopping it explicitly also clears the job reference, so a call torn down and
            // re-armed does not see a cancelled job as a running one.
            stopRingStatePolling()
        },
        state = state,
        callAnalytics = callAnalytics,
        statsReporter = statsReporter,
        media = media,
        iceMonitor = iceMonitor,
        sessionMonitor = { sessionMonitor },
        connectivityMonitor = { connectivityMonitor },
        type = type,
        id = id,
        onLeaveStarted = { clearIncomingAcceptState() },
        onCleanup = { joinCoordinator.clearJoinInterceptors() },
        teardownScope = UserScope(ClientScope()),
    )

    @Volatile
    private var preferredVideoPublishOptionsOverride: PreferredVideoPublishOptions? = null

    @Volatile
    private var hasPreferredVideoPublishOptionsOverride: Boolean = false

    /**
     * Publish options the last SFU join was sent with. A rejoin or migration falls back to the
     * camera option here when the publisher has not published a camera yet.
     */
    @Volatile
    private var joinPublishOptions: List<PublishOption> = emptyList()

    /** Delegate that owns the unified reconnect state machine (fast / rejoin / migrate). */
    private val reconnector: CallReconnector = CallReconnector(
        clientImpl = clientImpl,
        sessionManager = sessionManager,
        sessionFactory = sessionFactory,
        lifecycle = lifecycle,
        apiClient = apiClient,
        state = state,
        callAnalytics = callAnalytics,
        sessionMonitor = { sessionMonitor },
        type = type,
        id = id,
        joinPublishOptions = { joinPublishOptions },
    )

    /** Delegate that reacts to device connectivity changes (reconnect / leave-on-timeout). */
    private val connectivityMonitor: CallConnectivityMonitor = CallConnectivityMonitor(
        type = type,
        id = id,
        clientImpl = clientImpl,
        scope = scope,
        state = state,
        reconnector = reconnector,
        lifecycle = lifecycle,
        reconnectDeadlineMillis = { reconnectDeadlineMillis },
    )

    /** Delegate that owns the SFU signal/event observers and (re)wires per-session monitoring. */
    private val sessionMonitor: SessionMonitor = SessionMonitor(
        type = type,
        id = id,
        scope = scope,
        state = state,
        sessionManager = sessionManager,
        statsReporter = statsReporter,
        iceMonitor = iceMonitor,
        connectivityMonitor = connectivityMonitor,
        callAnalytics = callAnalytics,
    )

    /** Camera gives you access to the local camera */
    val camera get() = mediaManager.camera
    val microphone get() = mediaManager.microphone
    val speaker get() = mediaManager.speaker
    val screenShare get() = mediaManager.screenShare

    /** The cid is type:id */
    val cid = "$type:$id"

    /**
     * Set a custom [VideoFilter] that will be applied to the video stream coming from your device.
     */
    var videoFilter: VideoFilter? = null

    /**
     * Set a custom [InputAudioFilter] that will be applied to the audio stream recorded on your device.
     */
    var audioFilter: InputAudioFilter? = null

    /**
     * This returns the local microphone volume level. The audio volume is a linear
     * value between 0 (no sound) and 1 (maximum volume). This is not a raw output -
     * it is a smoothed-out volume level that gradually goes to the highest measured level
     * and will then gradually over 250ms return back to 0 or next measured value. This value
     * can be used directly in your UI for displaying a volume/speaking indicator for the local
     * participant.
     * Note: Doesn't return any values until the session is established!
     */
    val localMicrophoneAudioLevel: StateFlow<Float> get() = media.localMicrophoneAudioLevel

    /**
     * Contains stats events for observation.
     */
    val statsReport: MutableStateFlow<CallStatsReport?> get() = statsReporter.statsReport

    /**
     * Contains stats history.
     */
    val statLatencyHistory: MutableStateFlow<List<Int>> get() = statsReporter.statLatencyHistory

    internal var peerConnectionFactory: StreamPeerConnectionFactory
        get() = media.peerConnectionFactory
        set(value) {
            media.peerConnectionFactory = value
        }

    /** Delegate that binds video tracks to renderers and handles media-quality overrides. */
    private val callRenderer = CallRenderer(
        type = type,
        id = id,
        scope = scope,
        sessionManager = sessionManager,
        callAnalytics = callAnalytics,
        retainEglBaseForRenderer = { registerRelease -> retainEglBaseForRenderer(registerRelease) },
        callSessionId = { sessionId },
        hasLeaveStarted = { lifecycle.hasLeaveStarted() },
        withLeaveLock = { block -> lifecycle.withLeaveLock(block) },
        releaseEglBaseUser = { releaseEglBaseUser() },
    )

    internal val clientCapabilities = ConcurrentHashMap<String, ClientCapability>().apply {
        put(
            ClientCapability.CLIENT_CAPABILITY_SUBSCRIBER_VIDEO_PAUSE.name,
            ClientCapability.CLIENT_CAPABILITY_SUBSCRIBER_VIDEO_PAUSE,
        )
    }

    internal val mediaManager get() = media.mediaManager

    /** Delegate that drives the join flow (permissions, retry loop, session creation). */
    private val joinCoordinator = CallJoinCoordinator(
        clientImpl = clientImpl,
        state = state,
        callAnalytics = callAnalytics,
        type = type,
        id = id,
        scope = scope,
        sessionManager = sessionManager,
        sessionFactory = sessionFactory,
        media = media,
        lifecycle = lifecycle,
        apiClient = apiClient,
        reconnector = reconnector,
        sessionMonitor = sessionMonitor,
        callRegistry = callRegistry,
        hasRequiredPermissions = {
            clientImpl.permissionCheck
                .checkAndroidPermissionsGroup(clientImpl.context, this@Call).first
        },
        createPlaybackSession = playbackSessionFactory,
        consumeJoinSource = { consumeJoinSource() },
        hlsPlayerFactory = {
            clientImpl.hlsPlayerFactory?.let { factory ->
                {
                        playlistUrl ->
                    factory.create(clientImpl.context, playlistUrl)
                }
            }
        },
        preferredPublishOptions = { this@Call.preferredPublishOptionsForJoin() },
        createHlsStatsReporter = { player, joinResponse ->
            HlsStatsConfig.from(
                response = joinResponse,
                unifiedSessionId = sessionManager.unifiedSessionId,
                statsReportingEnabled = clientImpl.enableStatsCollection,
            )?.let { config ->
                HlsStatsReporter(
                    config = config,
                    player = player,
                    delivery = CoordinatorHlsStatsDelivery(clientImpl, type, id),
                    // The ended report outlives the call scope, which leave cancels.
                    scope = clientImpl.scope,
                )
            }
        },
    )

    internal var reconnectDeadlineMillis: Int
        get() = sessionManager.reconnectDeadlineMillis
        set(value) {
            sessionManager.reconnectDeadlineMillis = value
        }

    /**
     * Serializes noise-cancellation signals to the SFU. Without it each signal races on its own
     * coroutine, and a retried start can land after a stop — leaving the SFU holding a state the
     * client left behind.
     */
    private val noiseCancellationSignals = SerialProcessor(scope)

    /**
     * Latest requested noise-cancellation state, written synchronously on the caller's thread so
     * a queued signal always sends the most recent request regardless of the order the queued
     * coroutines happened to start in.
     */
    @Volatile
    private var desiredNoiseCancellationEnabled: Boolean = false

    /**
     * Set when a signal had nowhere to go because the SFU has not accepted this session yet, so
     * the state can be sent once [JoinCallResponseEvent] arrives.
     */
    @Volatile
    private var noiseCancellationSignalPending: Boolean = false

    private val noiseCancellationPolicy = NoiseCancellationPolicy()

    /** Guards the call type's auto-on default so it is applied at most once per call. */
    private var autoOnApplied: Boolean = false

    init {
        media.startAudioLevelMonitoring()
        powerManager = safeCallWithDefault(null) {
            clientImpl.context.getSystemService(POWER_SERVICE) as? PowerManager
        }
        observeNoiseCancellationSignalTarget()
        observeNoiseCancellationPolicy()
    }

    /** Basic crud operations */
    suspend fun get(): Result<GetCallResponse> = apiClient.get()

    /**
     * Create a call. You can create a call client side, many apps prefer to do this server side though.
     *
     * Cancelling the caller does not abort create. Only [leave] does. When [ring] is true,
     * outgoing ring registration and the Telecom wait still finish after the caller is gone.
     */
    suspend fun create(
        memberIds: List<String>? = null,
        members: List<MemberRequest>? = null,
        custom: Map<String, Any>? = null,
        settings: CallSettingsRequest? = null,
        startsAt: OffsetDateTime? = null,
        team: String? = null,
        ring: Boolean = false,
        notify: Boolean = false,
        video: Boolean? = null,
    ): Result<GetOrCreateCallResponse> = runOnCallScopeResult {
        apiClient.create(
            memberIds = memberIds,
            members = members,
            custom = custom,
            settings = settings,
            startsAt = startsAt,
            team = team,
            ring = ring,
            notify = notify,
            video = video,
        )
    }

    /** Update a call */
    suspend fun update(
        custom: Map<String, Any>? = null,
        settingsOverride: CallSettingsRequest? = null,
        startsAt: OffsetDateTime? = null,
    ): Result<UpdateCallResponse> = apiClient.update(custom, settingsOverride, startsAt)

    /**
     * Joins the call. Concurrent callers share one in-flight attempt.
     *
     * Cancelling this coroutine does not abort that attempt — only [leave] does.
     *
     * Join flags (`create`, `ring`, [enableHlsPlayback], and the rest) come from the caller
     * that created the in-flight attempt. [CallJoinInterceptor] is first-non-cancelled-wins:
     * the first waiter whose coroutine is not cancelled supplies it. A later
     * `join(interceptor)` is used only if every earlier waiter has been cancelled.
     * `join(null)` does not erase an earlier interceptor.
     *
     * @param enableHlsPlayback Asks the backend to serve this call as HLS. True on the first
     * join declares HLS playback. A rejoin or a migration never declares it again. The client
     * also needs an [io.getstream.video.android.core.call.hls.HlsPlayerFactory] on
     * [StreamVideoBuilder]; that factory plays the broadcast, and without one this flag is
     * ignored, because an HLS grant carries no SFU credentials. Default is false, so a call
     * joins over WebRTC.
     */
    suspend fun join(
        create: Boolean = false,
        createOptions: CreateCallOptions? = null,
        ring: Boolean = false,
        notify: Boolean = false,
        hintHighScaleLivestreamPublisher: Boolean? = null,
        callJoinInterceptor: CallJoinInterceptor? = null,
        enableHlsPlayback: Boolean = false,
    ): Result<RtcSession> = joinCoordinator.join(
        create,
        createOptions,
        ring,
        notify,
        hintHighScaleLivestreamPublisher,
        enableHlsPlayback,
        callJoinInterceptor,
    )

    /**
     * Asks the SFU to publish the camera with [options].
     *
     * Takes effect on the next join. A value set here replaces the default from
     * [StreamVideoBuilder], including when [options] has no fields set, which clears the
     * preference for the next join. A rejoin or migration resends the options the publisher
     * negotiated, and the camera option of the last join if the publisher has no camera yet, so
     * set it before [join]. Calling it after the call has joined logs a warning and leaves the
     * running call as it is. During a join in progress, the change applies only if the join has
     * not read the preference yet, so it may or may not reach that join. The value is kept for
     * the next join either way.
     * H.264 is requested as baseline, packetization-mode 1, which is the profile moved to the
     * front when the device offers it.
     *
     * This is a request to the SFU. Currently only [PreferredVideoPublishOptions.codec] has an
     * effect; the bitrate and simulcast layer values are hints that may be ignored.
     */
    fun updatePreferredPublishOptions(options: PreferredVideoPublishOptions) {
        if (isJoiningOrJoined()) {
            logger.w {
                "[updatePreferredPublishOptions] A join is in progress or the call has joined, so " +
                    "this may not change the running call. It applies on the next join."
            }
        }
        preferredVideoPublishOptionsOverride = options
        hasPreferredVideoPublishOptionsOverride = true
    }

    private fun isJoiningOrJoined(): Boolean = when (state.connection.value) {
        is RealtimeConnection.InProgress,
        is RealtimeConnection.Joined,
        is RealtimeConnection.Connected,
        is RealtimeConnection.Reconnecting,
        is RealtimeConnection.Migrating,
        -> true
        else -> false
    }

    /** Reads the preference for a join and remembers what that join asked the SFU for. */
    private fun preferredPublishOptionsForJoin(): List<PublishOption> =
        preferredPublishOptions().also { joinPublishOptions = it }

    internal fun preferredPublishOptions(): List<PublishOption> {
        val options = if (hasPreferredVideoPublishOptionsOverride) {
            preferredVideoPublishOptionsOverride
        } else {
            clientImpl.preferredVideoPublishOptions
        }
        return listOfNotNull(options?.toCameraPublishOption())
    }

    suspend fun joinAndRing(
        members: List<String>,
        createOptions: CreateCallOptions? = CreateCallOptions(members),
        video: Boolean = isVideoEnabled(),
        callJoinInterceptor: CallJoinInterceptor? = null,
    ): Result<RtcSession> = joinCoordinator.joinAndRing(
        members,
        createOptions,
        video,
        callJoinInterceptor,
    )

    /**
     * Accepts an incoming ring and joins the call.
     *
     * Cancelling the caller does not abort accept or join. [leave] or call cleanup does.
     * Concurrent callers share one accept and one join. [callJoinInterceptor] follows the
     * same first-non-cancelled-wins rule as [join]. After a successful join this also
     * answers the Telecom connection, so a recreated [android.app.Activity] is not required
     * to finish incoming-call setup.
     *
     * @param callJoinInterceptor interceptor supplied by this waiter. A cancelled waiter
     * yields to the next still-active waiter.
     */
    suspend fun acceptAndJoin(
        callJoinInterceptor: CallJoinInterceptor? = null,
    ): Result<RtcSession> {
        return try {
            // Own accept, join, and Telecom answer on the call job so a cancelled waiter
            // cannot stop the sequence after accept returns.
            startAcceptJoinAndAnswer()
            when (val acceptResult = acceptOnce()) {
                is Result.Failure -> acceptResult
                is Result.Success -> joinAfterAccept(callJoinInterceptor)
            }
        } catch (ce: CancellationException) {
            currentCoroutineContext().ensureActive()
            Failure(Error.ThrowableError("Call was left before accept and join finished", ce))
        }
    }

    private suspend fun acceptOnce(): Result<AcceptCallResponse> {
        if (lifecycle.hasLeaveStarted()) {
            return Failure(Error.GenericError("Call was left before accept finished"))
        }
        acceptedOnce.get()?.let { return it }
        return acceptFlight.run(
            key = "accept",
            cancelIfLastWaiter = false,
        ) {
            if (lifecycle.hasLeaveStarted()) {
                return@run Failure(Error.GenericError("Call was left before accept finished"))
            }
            acceptedOnce.get()?.let { return@run it }
            when (val result = apiClient.accept()) {
                is Result.Success -> {
                    lifecycle.withLeaveLock {
                        if (!lifecycle.hasLeaveStarted()) {
                            acceptedOnce.set(result)
                        }
                    }
                    result
                }
                else -> result
            }
        }.fold(
            onSuccess = { it },
            onFailure = { error ->
                Failure(
                    Error.ThrowableError(
                        message = error.message ?: "Accept single-flight failed",
                        cause = error,
                    ),
                )
            },
        )
    }

    private fun startAcceptJoinAndAnswer() {
        if (answeredJoin.get() != null) return
        // UNDISPATCHED so accept starts before this waiter awaits it; otherwise a fast
        // accept can finish and drop the flight before the call-scoped job attaches.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            acceptJoinAnswerFlight.run(
                key = "acceptJoinAnswer",
                cancelIfLastWaiter = false,
            ) {
                answeredJoin.get()?.let { return@run it }
                when (val acceptResult = acceptOnce()) {
                    is Result.Failure -> Failure(
                        Error.GenericError(acceptResult.value.message),
                    )
                    is Result.Success -> {
                        // The first join, waiter or call-scoped, claims JOIN_INITIATED.
                        // A cancelled waiter that never reaches join leaves the claim open
                        // for this call-scoped join.
                        val joinResult = joinAfterAccept(callJoinInterceptor = null)
                        if (joinResult is Result.Success) {
                            lifecycle.withLeaveLock {
                                if (!lifecycle.hasLeaveStarted()) {
                                    TelecomCallController(clientImpl.context).onAnswer(this@Call)
                                    answeredJoin.set(joinResult)
                                }
                            }
                        } else if (joinResult is Result.Failure && !lifecycle.hasLeaveStarted()) {
                            // A later retry is a new join attempt and must mint a new
                            // JOIN_INITIATED id. Reset only here so the waiter join cannot
                            // reopen the claim while this flight is still running.
                            joinStartReported.set(false)
                        }
                        joinResult
                    }
                }
            }
        }
    }

    private suspend fun joinAfterAccept(
        callJoinInterceptor: CallJoinInterceptor?,
    ): Result<RtcSession> {
        if (lifecycle.hasLeaveStarted()) {
            return Failure(Error.GenericError("Call was left before accept and join finished"))
        }
        return joinCoordinator.join(
            callJoinInterceptor = callJoinInterceptor,
            reportJoinStart = claimJoinStartReport(),
            resetLeaveGuard = false,
        )
    }

    private fun claimJoinStartReport(): Boolean = joinStartReported.compareAndSet(false, true)

    private fun clearIncomingAcceptState() {
        acceptedOnce.set(null)
        answeredJoin.set(null)
        joinStartReported.set(false)
    }

    // region End-to-end encryption

    @Volatile
    private var _e2eeManager: E2EEManager? = null

    /** Read by [RtcSession] when it builds the publisher and the subscriber. */
    internal val e2eeManager: E2EEManager? get() = _e2eeManager

    /**
     * Attaches an end-to-end encryption manager, so that media published from and received by this
     * call is encrypted before it reaches Stream's infrastructure.
     *
     * Must be called before [join]. The publisher and subscriber capture the manager when they are
     * built, and the join request tells the coordinator whether this call is encrypted — a
     * mismatch there is rejected server side. The manager survives rejoins and migrations, so it
     * only needs to be set once.
     *
     * Pass [StreamEncryptionManager] for Stream's default AES-GCM implementation, or your own
     * [E2EEManager] to keep the SDK out of your encryption entirely:
     *
     * ```
     * StreamEncryptionManager.create(myUserId).onSuccess { e2ee ->
     *     e2ee.setSharedKey(keyIndex = 0, key = myKeyBytes)
     *     call.setE2EEManager(e2ee)
     *     call.join()
     * }
     * ```
     *
     * Keys stay on the manager, deliberately: keep your reference to it to add, remove and rotate
     * keys, during the call as well as before it. Generating and distributing key material has to
     * stay outside Stream's infrastructure, so the SDK never holds or transports it.
     *
     * You own the manager's lifecycle too — the SDK does not dispose it, since the same instance is
     * normally reused across rejoins and often across calls.
     *
     * Note that an encrypted call cannot be recorded, transcribed, closed-captioned, thumbnailed
     * or broadcast over HLS: none of that content is readable by Stream, so the coordinator
     * rejects those requests.
     *
     * @param manager The manager to use, or `null` to join unencrypted.
     * @return Success when the manager was updated, or a failure if the call has already joined.
     */
    public fun setE2EEManager(manager: E2EEManager?): kotlin.Result<Unit> {
        session.value?.let { activeSession ->
            // Too late to encrypt this call, and the app may not check the result. Record it, since
            // the SFU otherwise just sees a call that stayed unencrypted for no stated reason.
            activeSession.sfuTracer.trace(
                PeerConnectionTraceKey.E2EE_SET_MANAGER.value,
                "rejected: call already joined",
            )
            return kotlin.Result.failure(
                IllegalStateException(
                    "setE2EEManager must be called before join(). The publisher and subscriber " +
                        "capture the manager when the session is created, and the coordinator " +
                        "validates the call's encryption mode against the join request.",
                ),
            )
        }
        _e2eeManager = manager
        state.setE2eeEnabled(manager != null)
        logger.i { "[setE2EEManager] manager: ${manager?.javaClass?.simpleName ?: "none"}" }
        return kotlin.Result.success(Unit)
    }

    /**
     * Drops only this call's reference to the app-owned manager. The active RTC session captured
     * its own reference when it was created, so terminal teardown can finish safely. The app
     * remains responsible for disposing the manager once it no longer uses it.
     */
    private fun detachE2EEManager() {
        _e2eeManager = null
        state.setE2eeEnabled(false)
        logger.i { "[detachE2EEManager] detached app-owned manager" }
    }

    // endregion

    // region Reconnection — unified loop

    /**
     * Unified reconnection entry point. Delegates to [CallReconnector], which owns the
     * FAST / REJOIN / MIGRATE state machine and the single-flight reconnect mutex.
     */
    internal suspend fun reconnect(
        strategy: WebsocketReconnectStrategy,
        reason: String,
    ) = reconnector.reconnect(strategy, reason)

    // Keep public wrappers for backward compatibility and Debug class
    suspend fun fastReconnect(reason: String = "unknown") = reconnector.fastReconnect(reason)

    suspend fun rejoin(reason: String = "unknown") = reconnector.rejoin(reason)

    suspend fun migrate() = reconnector.migrate()

    // endregion

    @InternalStreamVideoApi
    fun leave(reason: CallLeaveReason) {
        clearIncomingAcceptState()
        detachE2EEManager()
        lifecycle.leave(reason)
    }

    fun leave(reason: String = "user") {
        clearIncomingAcceptState()
        detachE2EEManager()
        lifecycle.leave(reason)
    }

    /**
     * Ends the call for yourself as well as other users.
     *
     * Cancelling the caller cancels this suspend function, but it does not abort the end
     * request or the following [leave]. Those continue on the client scope because [leave]
     * cancels the call scope during teardown. If client cleanup later cancels that work,
     * the client-side end retries the request.
     */
    suspend fun end(): Result<Unit> {
        suspend fun finishEndOnCaller(): Result<Unit> =
            withContext(NonCancellable) { lifecycle.end() }

        val clientJob = clientImpl.scope.coroutineContext[Job]
        if (clientJob?.isActive == false) {
            // removeClient() cancels the client scope before leave. An async launched there
            // never runs, so finish end + leave on the caller instead of dropping teardown.
            return finishEndOnCaller()
        }
        val started = AtomicBoolean(false)
        val retried = AtomicBoolean(false)

        suspend fun finishInterruptedEnd(): Result<Unit> {
            if (!retried.compareAndSet(false, true)) {
                return lifecycle.endCallResult()
                    ?: Result.Failure(Error.GenericError("Call end was interrupted"))
            }
            val completed = lifecycle.endCallResult()
            val result = when {
                completed != null -> completed
                !lifecycle.hasLeaveStarted() -> lifecycle.end()
                else -> {
                    // The cancelled async already left locally. Retry only the end request
                    // when the first endCall never returned.
                    clientImpl.endCall(type, id)
                }
            }
            lifecycle.recordEndCallResult(result)
            return result
        }

        val ending = clientImpl.scope.async(start = CoroutineStart.UNDISPATCHED) {
            started.set(true)
            try {
                lifecycle.end()
            } catch (ce: CancellationException) {
                // Client cleanup can cancel this async after the caller has already been
                // released. Finish or retry the end request on the client side.
                withContext(NonCancellable) { finishInterruptedEnd() }
                throw ce
            }
        }
        return try {
            ending.await()
        } catch (ce: CancellationException) {
            // Release a cancelled caller immediately. The client-scoped async keeps running
            // and owns any later cleanup retry.
            currentCoroutineContext().ensureActive()
            val clientInactive = clientImpl.scope.coroutineContext[Job]?.isActive == false
            if (clientInactive) {
                withContext(NonCancellable) {
                    if (!started.get()) {
                        lifecycle.end()
                    } else {
                        lifecycle.endCallResult() ?: finishInterruptedEnd()
                    }
                }
            } else {
                throw ce
            }
        }
    }

    suspend fun pinForEveryone(sessionId: String, userId: String): Result<PinResponse> =
        apiClient.pinForEveryone(sessionId, userId)

    suspend fun unpinForEveryone(sessionId: String, userId: String): Result<UnpinResponse> =
        apiClient.unpinForEveryone(sessionId, userId)

    suspend fun sendReaction(
        type: String,
        emoji: String? = null,
        custom: Map<String, Any>? = null,
    ): Result<SendReactionResponse> = apiClient.sendReaction(type, emoji, custom)

    suspend fun queryMembers(
        filter: Map<String, Any>,
        sort: List<SortField> = mutableListOf(SortField.Desc("created_at")),
        limit: Int = 25,
        prev: String? = null,
        next: String? = null,
    ): Result<QueriedMembers> = apiClient.queryMembers(filter, sort, limit, prev, next)

    suspend fun muteAllUsers(
        audio: Boolean = true,
        video: Boolean = false,
        screenShare: Boolean = false,
    ): Result<MuteUsersResponse> = apiClient.muteAllUsers(audio, video, screenShare)

    fun setVisibility(
        sessionId: String,
        trackType: TrackType,
        visible: Boolean,
        viewportId: String = sessionId,
    ) = callRenderer.setVisibility(sessionId, trackType, visible, viewportId)

    fun setVisibility(
        sessionId: String,
        trackType: TrackType,
        visible: Boolean,
        viewportId: String = sessionId,
        width: Int,
        height: Int,
    ) = callRenderer.setVisibility(sessionId, trackType, visible, viewportId, width, height)

    fun handleEvent(event: VideoEvent) = eventManager.handleEvent(event)

    // TODO: review this
    /**
     * Perhaps it would be nicer to have an interface. Any UI elements that renders video should implement it
     *
     * And call a callback for
     * - visible/hidden
     * - resolution changes
     */
    public fun initRenderer(
        videoRenderer: VideoTextureViewRenderer,
        sessionId: String,
        trackType: TrackType,
        onRendered: (VideoTextureViewRenderer) -> Unit = {},
        viewportId: String = sessionId,
    ) = callRenderer.initRenderer(videoRenderer, sessionId, trackType, onRendered, viewportId)

    /**
     * Enables the provided client capabilities.
     */
    fun enableClientCapabilities(capabilities: List<ClientCapability>) {
        capabilities.forEach {
            this.clientCapabilities[it.name] = it
        }
    }

    /**
     * Disables the provided client capabilities.
     */
    fun disableClientCapabilities(capabilities: List<ClientCapability>) {
        capabilities.forEach {
            this.clientCapabilities.remove(it.name)
        }
    }

    suspend fun goLive(
        startHls: Boolean = false,
        startRecording: Boolean = false,
        startTranscription: Boolean = false,
    ): Result<GoLiveResponse> = apiClient.goLive(startHls, startRecording, startTranscription)

    suspend fun stopLive(): Result<StopLiveResponse> = apiClient.stopLive()

    suspend fun sendCustomEvent(data: Map<String, Any>): Result<SendCallEventResponse> =
        apiClient.sendCustomEvent(data)

    /** Permissions */
    suspend fun requestPermissions(vararg permission: String): Result<Unit> =
        apiClient.requestPermissions(*permission)

    suspend fun startRecording(): Result<Any> {
        return startRecording(RecordingType.Composite)
    }
    suspend fun startRecording(recordingType: RecordingType): Result<Any> =
        apiClient.startRecording(recordingType)

    suspend fun stopRecording(): Result<Any> {
        return stopRecording(RecordingType.Composite)
    }

    suspend fun stopRecording(recordingType: RecordingType): Result<Any> =
        apiClient.stopRecording(recordingType)

    /**
     * User needs to have [OwnCapability.Screenshare] capability in order to start screen
     * sharing.
     *
     * @param mediaProjectionPermissionResultData - intent data returned from the
     * activity result after asking for screen sharing permission by launching
     * MediaProjectionManager.createScreenCaptureIntent().
     * See https://developer.android.com/guide/topics/large-screens/media-projection#recommended_approach
     */
    fun startScreenSharing(
        mediaProjectionPermissionResultData: Intent,
        includeAudio: Boolean = false,
    ) = media.startScreenSharing(mediaProjectionPermissionResultData, includeAudio)

    fun stopScreenSharing() = media.stopScreenSharing()

    suspend fun startHLS(): Result<Any> = apiClient.startHLS()

    suspend fun stopHLS(): Result<Any> = apiClient.stopHLS()

    public fun subscribeFor(
        vararg eventTypes: Class<out VideoEvent>,
        listener: VideoEventListener<VideoEvent>,
    ): EventSubscription = eventManager.subscribeFor(*eventTypes, listener = listener)

    @Deprecated(
        level = DeprecationLevel.WARNING,
        message = "Deprecated in favor of the `events` flow.",
        replaceWith = ReplaceWith("events.collect { }"),
    )
    public fun subscribe(
        listener: VideoEventListener<VideoEvent>,
    ): EventSubscription = eventManager.subscribe(listener)

    @Deprecated(
        level = DeprecationLevel.WARNING,
        message = "Deprecated in favor of the `events` flow.",
        replaceWith = ReplaceWith("events.collect { }"),
    )
    public fun unsubscribe(eventSubscription: EventSubscription) =
        eventManager.unsubscribe(eventSubscription)

    public suspend fun blockUser(userId: String): Result<BlockUserResponse> =
        apiClient.blockUser(userId)

    // TODO: add removeMember (single)

    public suspend fun removeMembers(userIds: List<String>): Result<UpdateCallMembersResponse> =
        apiClient.removeMembers(userIds)

    public suspend fun grantPermissions(
        userId: String,
        permissions: List<String>,
    ): Result<UpdateUserPermissionsResponse> = apiClient.grantPermissions(userId, permissions)

    public suspend fun revokePermissions(
        userId: String,
        permissions: List<String>,
    ): Result<UpdateUserPermissionsResponse> = apiClient.revokePermissions(userId, permissions)

    public suspend fun updateMembers(memberRequests: List<MemberRequest>): Result<UpdateCallMembersResponse> =
        apiClient.updateMembers(memberRequests)

    fun fireEvent(event: VideoEvent) = eventManager.fireEvent(event)

    /**
     * List the recordings for this call.
     *
     * @param sessionId - if session ID is supplied, only recordings for that session will be loaded.
     */
    suspend fun listRecordings(sessionId: String? = null): Result<ListRecordingsResponse> =
        apiClient.listRecordings(sessionId)

    /**
     * Kick a user from the call.
     *
     * @param userId - the user to kick
     * @param block - if true, the user will be blocked from rejoining the call
     */
    suspend fun kickUser(
        userId: String,
        block: Boolean = false,
    ): Result<KickUserResponse> = apiClient.kickUser(userId, block)

    suspend fun muteUser(
        userId: String,
        audio: Boolean = true,
        video: Boolean = false,
        screenShare: Boolean = false,
    ): Result<MuteUsersResponse> = apiClient.muteUser(userId, audio, video, screenShare)

    suspend fun muteUsers(
        userIds: List<String>,
        audio: Boolean = true,
        video: Boolean = false,
        screenShare: Boolean = false,
    ): Result<MuteUsersResponse> = apiClient.muteUsers(userIds, audio, video, screenShare)

    /**
     * Called by [RtcSession] when connection to the SFU is established successfully.
     * Clears the failed SFU list so we don't exclude this SFU on future requests.
     */
    internal fun onSfuConnectionEstablished() {
        sessionManager.clearFailedSfuIds()
    }

    @VisibleForTesting
    internal suspend fun joinRequest(
        create: CreateCallOptions? = null,
        location: String,
        migratingFrom: String? = null,
        migratingFromList: List<String>? = null,
        ring: Boolean = false,
        notify: Boolean = false,
        hintHighScaleLivestreamPublisher: Boolean? = null,
        joinAnalyticsModel: JoinAnalyticsModel,
    ): Result<JoinCallResponse> = apiClient.joinRequest(
        create,
        location,
        migratingFrom,
        migratingFromList,
        ring,
        notify,
        hintHighScaleLivestreamPublisher,
        joinAnalyticsModel,
        e2ee = e2eeManager != null,
    ).also {
        logger.i {
            "[joinRequest] e2ee=${e2eeManager != null} " +
                "encryptionMode=${state.settings.value?.encryption?.mode}"
        }
    }

    fun cleanup() {
        clearIncomingAcceptState()
        lifecycle.cleanup()
        // After the peer connections, the factory, and the capture helpers. Renderers that are
        // still attached keep the context until they detach.
        requestEglBaseRelease()
    }

    suspend fun ring(): Result<GetCallResponse> = apiClient.ring()

    suspend fun ring(ringCallRequest: RingCallRequest): Result<RingCallResponse> =
        apiClient.ring(ringCallRequest)

    suspend fun notify(): Result<GetCallResponse> = apiClient.notify()

    /**
     * Accepts an incoming ring.
     *
     * Cancelling the caller does not abort the accept request. [leave] or call cleanup does.
     * Concurrent callers share one in-flight accept.
     */
    suspend fun accept(): Result<AcceptCallResponse> {
        return try {
            acceptOnce()
        } catch (ce: CancellationException) {
            currentCoroutineContext().ensureActive()
            Failure(Error.ThrowableError("Call was left before the request finished", ce))
        }
    }

    /**
     * Runs [block] as a child of the call job. Cancelling the caller does not abort it;
     * [leave] does.
     *
     * The caller dispatcher is kept so create/accept bookkeeping does not hop onto
     * [DispatcherProvider.IO]. Failures after the caller has stopped waiting are logged
     * because an unawaited [kotlinx.coroutines.Deferred] on a [SupervisorJob] is otherwise
     * silent.
     */
    private suspend fun <T> runOnCallScope(block: suspend () -> T): T {
        val workScope = CoroutineScope(currentCoroutineContext().minusKey(Job) + supervisorJob)
        val deferred = workScope.async {
            try {
                block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logger.e(t) { "[runOnCallScope] Call-scoped work failed" }
                throw t
            }
        }
        return deferred.await()
    }

    /**
     * Same as [runOnCallScope], but a still-active caller gets [Result.Failure] when
     * [leave] or cleanup cancels the call job. Public create/accept APIs return [Result]
     * and must not throw [CancellationException] unless the caller itself was cancelled.
     */
    private suspend fun <T : Any> runOnCallScopeResult(block: suspend () -> Result<T>): Result<T> {
        return try {
            runOnCallScope(block)
        } catch (ce: CancellationException) {
            currentCoroutineContext().ensureActive()
            Failure(Error.ThrowableError("Call was left before the request finished", ce))
        }
    }

    /**
     * Should outlive both the call scope and the service scope and needs to be executed in the client-level scope.
     * Because the call scope or service scope may be cancelled or finished while the network request is still in flight
     * TODO: Run this in clientImpl.scope internally
     */
    suspend fun reject(reason: RejectReason? = null): Result<RejectCallResponse> =
        apiClient.reject(reason)

    // For debugging
    internal suspend fun reject(
        source: String = "n/a",
        reason: RejectReason? = null,
    ): Result<RejectCallResponse> {
        logger.d { "[reject] source: $source" }
        return reject(reason)
    }

    fun processAudioSample(audioSample: AudioSamples) = media.processAudioSample(audioSample)

    fun collectUserFeedback(
        rating: Int,
        reason: String? = null,
        custom: Map<String, Any>? = null,
    ) = apiClient.collectUserFeedback(rating, reason, custom)

    suspend fun takeScreenshot(track: VideoTrack): Bitmap? = callRenderer.takeScreenshot(track)

    fun isPinnedParticipant(sessionId: String): Boolean =
        state.pinnedParticipants.value.containsKey(
            sessionId,
        )

    fun isServerPin(sessionId: String): Boolean = state.pinManager.serverPins.value.containsKey(
        sessionId,
    )

    fun isLocalPin(sessionId: String): Boolean = state.pinManager.localPins.value.containsKey(
        sessionId,
    )

    fun hasCapability(vararg capability: OwnCapability): Boolean {
        val elements = capability.toList()
        return state.ownCapabilities.value.containsAll(elements)
    }

    fun isVideoEnabled(): Boolean {
        return state.settings.value?.video?.enabled ?: false
    }

    /**
     * Whether noise cancellation is running for this call.
     *
     * The audio processor supplied to [StreamVideoBuilder] is a single instance shared by every
     * call, so this state is only meaningful for the call currently in progress. Two calls in
     * progress at once cannot have different noise-cancellation states.
     */
    fun isAudioProcessingEnabled(): Boolean = media.isAudioProcessingEnabled()

    /**
     * Turns noise cancellation on or off for this call, and tells the SFU about it.
     *
     * Takes effect for the call in progress; see [isAudioProcessingEnabled] for why the state
     * cannot differ between two calls running at the same time.
     */
    fun setAudioProcessingEnabled(enabled: Boolean) {
        if (enabled && !isNoiseCancellationAllowed()) {
            logger.w {
                "[setAudioProcessingEnabled] #sfu; rejected, noise cancellation is not " +
                    "available for this call"
            }
            return
        }
        media.setAudioProcessingEnabled(enabled)
        // Publishes and signals what was actually applied, not what was asked for: with no audio
        // processor configured the request is a no-op locally, and neither the state flow nor the
        // SFU must be told otherwise.
        publishAudioProcessingState()
        notifyNoiseCancellationState(media.isAudioProcessingEnabledIfCreated())
    }

    // Audio bitrate profile bridges. [MicrophoneManager.setAudioBitrateProfile] is the public
    // entry point and can reach neither the media component nor the session from there.

    internal fun setHardwareNoiseSuppressorEnabled(enabled: Boolean): Boolean =
        media.setHardwareNoiseSuppressorEnabled(enabled)

    internal fun setHardwareAcousticEchoCancelerEnabled(enabled: Boolean): Boolean =
        media.setHardwareAcousticEchoCancelerEnabled(enabled)

    /** Must not be called from the main thread: the module rebuilds AudioRecord. */
    internal fun setCaptureAudioSource(audioSource: Int): Boolean =
        media.setCaptureAudioSource(audioSource)

    /**
     * Rebuilds the audio source and track so audio-source constraints take effect mid-call. With
     * no session the source is built lazily from current constraints, so the change already holds.
     */
    internal fun rebuildAudioCapturePipeline(): Boolean =
        session.value?.rebuildAudioCapturePipeline() ?: true

    internal fun setAudioMaxBitrate(maxBitrateBps: Int): Boolean =
        session.value?.setAudioMaxBitrate(maxBitrateBps) ?: false

    /** Whether an audio sender exists to take a live profile change. */
    internal fun hasLiveAudioSender(): Boolean =
        session.value?.hasLiveAudioSender() ?: false

    internal fun audioMaxBitrate(): Int? = session.value?.audioMaxBitrate()

    /** The audio bitrate the SFU negotiated at join, or null when nothing publishes audio. */
    internal fun negotiatedAudioBitrate(): Int? = session.value?.negotiatedAudioBitrate()

    /** The bitrate the SFU offers for [profile], or null when it named none. */
    internal fun audioBitrateFor(profile: stream.video.sfu.models.AudioBitrateProfile): Int? =
        session.value?.audioBitrateFor(profile)

    /** Whether a noise-cancellation processor is wired in and can be turned on or off. */
    internal fun isAudioProcessingReachable(): Boolean = media.isAudioProcessingReachable()

    // Absent hardware is not the same as hardware that refused, so these are asked separately.

    internal fun isHardwareNoiseSuppressorSupported(): Boolean =
        media.isHardwareNoiseSuppressorSupported()

    internal fun isHardwareAcousticEchoCancelerSupported(): Boolean =
        media.isHardwareAcousticEchoCancelerSupported()

    fun toggleAudioProcessing(): Boolean {
        // Reads without building a factory: the gate runs before join, and a factory created
        // there would capture the pre-join audio bitrate profile.
        if (!media.isAudioProcessingEnabled() && !isNoiseCancellationAllowed()) {
            logger.w {
                "[toggleAudioProcessing] #sfu; rejected, noise cancellation is not " +
                    "available for this call"
            }
            return false
        }
        return media.toggleAudioProcessing().also {
            publishAudioProcessingState()
            // Signals what is running, not what the toggle now reports: before a factory exists
            // the toggle reflects the wanted state, and the SFU must only hear real processing.
            notifyNoiseCancellationState(media.isAudioProcessingEnabledIfCreated())
        }
    }

    /**
     * Whether the server permits noise cancellation for this call, per the capability granted to
     * the user and the call type's noise-cancellation mode.
     */
    private fun isNoiseCancellationAllowed(): Boolean {
        val (settings, capabilities) = state.settingsAndCapabilities()
        return noiseCancellationPolicy.isAllowed(capabilities = capabilities, settings = settings)
    }

    /**
     * Publishes the state observers should see: what the call asked for while no factory exists,
     * and what is actually processing once one does. Never builds a factory.
     */
    private fun publishAudioProcessingState() {
        state.setAudioProcessingEnabled(media.isAudioProcessingEnabled())
    }

    /**
     * Keeps noise cancellation inside what the server allows.
     *
     * Deliberately waits for settings to resolve before deciding anything: treating "not told
     * yet" as "not allowed" would switch noise cancellation off and back on during join. Once
     * resolved this applies the call type's auto-on default, and withdraws noise cancellation if
     * the capability or the mode is taken away mid-call.
     */
    private fun observeNoiseCancellationPolicy() {
        scope.launch {
            state.serverSnapshot.collect { snapshot ->
                // Wait until a response has published settings. Deciding on the live fields here
                // would run inside one of their writes whenever this collector and the writer
                // share a thread.
                val settings = snapshot.settings ?: return@collect
                val capabilities = snapshot.capabilities
                if (!noiseCancellationPolicy.isAllowed(capabilities, settings)) {
                    // Withdraws unconditionally rather than only when something is already
                    // processing: a state wanted before the factory existed is remembered and
                    // would otherwise be applied the moment one is built, after the server
                    // had withheld it.
                    val wasProcessing = media.isAudioProcessingEnabledIfCreated()
                    if (wasProcessing || media.isAudioProcessingWanted()) {
                        logger.i {
                            "[noiseCancellation] withdrawing, no longer allowed for this call"
                        }
                        media.setAudioProcessingEnabled(false)
                        publishAudioProcessingState()
                        notifyNoiseCancellationState(false)
                    }
                    return@collect
                }
                if (!autoOnApplied) {
                    autoOnApplied = true
                    if (noiseCancellationPolicy.isAutoOn(capabilities, settings)) {
                        setAudioProcessingEnabled(true)
                    }
                }
            }
        }
    }

    /**
     * Tells the SFU whether local noise cancellation is running.
     *
     * Fire-and-forget: the local audio-processing module is already updated by the time this runs,
     * so a failed signal is logged rather than surfaced to the caller.
     *
     * Signals run one at a time and each sends the latest requested state, so rapid toggles
     * converge on the right value instead of racing. The session is resolved as the signal runs,
     * not when it was requested — a rejoin in between must not send the request at a session that
     * has already been replaced.
     */
    private fun notifyNoiseCancellationState(enabled: Boolean) {
        desiredNoiseCancellationEnabled = enabled
        scope.launch {
            noiseCancellationSignals.submit("noiseCancellation") {
                val session = session.value
                val target = desiredNoiseCancellationEnabled
                // RtcSession is installed before the SFU has accepted the join. Signalling in
                // that window returns PARTICIPANT_NOT_FOUND and used to trigger a full rejoin.
                if (session == null || !session.isSfuJoinComplete()) {
                    // Nothing to signal at yet. Sent by observeNoiseCancellationSignalTarget as
                    // soon as the SFU delivers JoinCallResponseEvent.
                    noiseCancellationSignalPending = true
                    return@submit
                }
                noiseCancellationSignalPending = false
                val result = if (target) {
                    session.startNoiseCancellation()
                } else {
                    session.stopNoiseCancellation()
                }
                if (result is Result.Failure) {
                    logger.w {
                        "[notifyNoiseCancellationState] #sfu; enabled: $target, " +
                            "failed: ${result.value.message}"
                    }
                }
            }
        }
    }

    /**
     * Sends the noise-cancellation state once the SFU has accepted each session.
     *
     * Noise cancellation can be switched on before there is a participant on the SFU — the call
     * type's auto-on default and any pre-join change both land while joining is still in progress
     * — and a rejoin or migration replaces the session with one that was never told. Either way
     * the SFU would be left out of step with what is running locally.
     *
     * Only signals when there is something to say: a signal that found no joined session, or
     * noise cancellation actually being on. A call that never touches it costs no extra request.
     */
    private fun observeNoiseCancellationSignalTarget() {
        scope.launch {
            session.flatMapLatest { session ->
                if (session == null) {
                    flowOf(null)
                } else {
                    session.sfuSocketState.map { state ->
                        session.takeIf { state is SfuSocketState.Connected }
                    }
                }
            }.collect { joinedSession ->
                if (joinedSession == null) return@collect
                // Reads the applied state rather than replaying the last signal: a state wanted
                // before the factory existed is applied as the factory is built, which happens
                // while joining and after the signal that found no joined session.
                val applied = media.isAudioProcessingEnabledIfCreated()
                if (noiseCancellationSignalPending || desiredNoiseCancellationEnabled || applied) {
                    publishAudioProcessingState()
                    notifyNoiseCancellationState(applied)
                }
            }
        }
    }

    private fun RtcSession.isSfuJoinComplete(): Boolean =
        sfuSocketState.value is SfuSocketState.Connected

    suspend fun startTranscription(): Result<StartTranscriptionResponse> =
        apiClient.startTranscription()

    suspend fun stopTranscription(): Result<StopTranscriptionResponse> =
        apiClient.stopTranscription()

    suspend fun listTranscription(): Result<ListTranscriptionsResponse> =
        apiClient.listTranscription()

    suspend fun startClosedCaptions(): Result<io.getstream.android.video.generated.models.StartClosedCaptionsResponse> =
        apiClient.startClosedCaptions()

    suspend fun stopClosedCaptions(): Result<io.getstream.android.video.generated.models.StopClosedCaptionsResponse> =
        apiClient.stopClosedCaptions()

    fun updateClosedCaptionsSettings(closedCaptionsSettings: ClosedCaptionsSettings) {
        state.closedCaptionManager.updateClosedCaptionsSettings(closedCaptionsSettings)
    }

    /**
     * Sets the preferred incoming video resolution.
     *
     * @param resolution The preferred resolution. Set to `null` to switch back to auto.
     * @param sessionIds The participant session IDs to apply the resolution to. If `null`, the resolution will be applied to all participants.
     */
    fun setPreferredIncomingVideoResolution(
        resolution: PreferredVideoResolution?,
        sessionIds: List<String>? = null,
    ) = callRenderer.setPreferredIncomingVideoResolution(resolution, sessionIds)

    /**
     * Enables/disables incoming video feed.
     *
     * @param enabled Whether the video feed should be enabled or disabled. Set to `null` to switch back to auto.
     * @param sessionIds The participant session IDs to enable/disable the video feed for. If `null`, the setting will be applied to all participants.
     */
    fun setIncomingVideoEnabled(enabled: Boolean?, sessionIds: List<String>? = null) =
        callRenderer.setIncomingVideoEnabled(enabled, sessionIds)

    /**
     * Enables or disables the playback of incoming remote audio tracks (both microphone and
     * screen-share audio) for all or specified participants.
     *
     * The setting is persisted for the call: newly attached remote audio tracks (from new
     * participants, track replacements, or after a rejoin or SFU migration) receive the stored
     * state automatically. Passing `sessionIds = null` updates the call-wide default and clears
     * any prior per-session overrides.
     *
     * When the call plays HLS (see [CallState.playbackType]), a call-wide change also mutes or
     * unmutes the broadcast, including a broadcast that starts later in the call. The broadcast
     * has no per-participant audio, so a change for specific [sessionIds] does not reach it.
     *
     * @param enabled `true` to enable incoming audio, `false` to mute it.
     * @param sessionIds Optional list of participant session IDs for which to toggle incoming audio.
     * If `null`, the audio setting is applied call-wide to all current and future participants.
     */
    fun setIncomingAudioEnabled(enabled: Boolean, sessionIds: List<String>? = null) =
        callRenderer.setIncomingAudioEnabled(enabled, sessionIds)

    /**
     * Pauses or resumes the call's HLS broadcast while [CallState.playbackType] is
     * [io.getstream.video.android.core.model.PlaybackType.Hls]. Resuming restarts at the live
     * edge, which moved on while the broadcast was paused.
     *
     * The setting can be made before HLS playback starts, and it also applies to the player that
     * replaces the current one when the host restarts the broadcast. Leaving the call clears it,
     * and a pause requested after the call has been left is ignored. Read it back from
     * [hlsPlaybackPaused].
     * [CallState.hlsPlaybackState] reports [io.getstream.video.android.core.call.hls.HlsPlaybackState.Paused]
     * while the broadcast is paused. The flag is still stored when the call plays over WebRTC,
     * where there is no HLS player to pause.
     *
     * `LivestreamPlayer` calls this when the viewer taps the broadcast.
     *
     * @param paused `true` to pause the broadcast, `false` to resume it.
     * @return `false` when the call has been left and the pause was ignored. Listeners should
     * treat that as "nothing changed".
     */
    public fun setHlsPlaybackPaused(paused: Boolean): Boolean =
        callRenderer.setHlsPlaybackPaused(paused)

    @InternalStreamVideoApi
    public val debug = Debug(this)

    @InternalStreamVideoApi
    public class Debug(val call: Call) {

        public fun pause() {
            call.session.value?.subscriber?.value?.disable()
        }

        public fun resume() {
            call.session.value?.subscriber?.value?.enable()
        }

        public fun rejoin(reason: String = "Debug") {
            call.scope.launch {
                call.rejoin(reason)
            }
        }

        public fun restartSubscriberIce() {
            call.session.value?.subscriber?.value?.connection?.restartIce()
        }

        public fun restartPublisherIce() {
            call.session.value?.publisher?.value?.connection?.restartIce()
        }

        fun migrate() {
            call.scope.launch {
                call.migrate()
            }
        }

        fun simulateSfuFull() = debugOnly {
            call.session.value?.simulateSfuFull()
        }

        fun fastReconnect(reason: String = "Debug") {
            call.scope.launch {
                call.fastReconnect(reason)
            }
        }
    }

    companion object {
        internal var testInstanceProvider = TestInstanceProvider()

        internal class TestInstanceProvider {
            var mediaManagerCreator: (() -> MediaManagerImpl)? = null
        }
    }
}

public data class CreateCallOptions(
    val memberIds: List<String>? = null,
    val members: List<MemberRequest>? = null,
    val custom: Map<String, Any>? = null,
    val settings: CallSettingsRequest? = null,
    val startsAt: OffsetDateTime? = null,
    val team: String? = null,
) {
    fun memberRequestsFromIds(): List<MemberRequest> {
        val memberRequestList: MutableList<MemberRequest> = mutableListOf<MemberRequest>()
        if (memberIds != null) {
            memberRequestList.addAll(memberIds.map { MemberRequest(userId = it) })
        }
        if (members != null) {
            memberRequestList.addAll(members)
        }
        return memberRequestList
    }
}
