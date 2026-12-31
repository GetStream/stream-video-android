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

package io.getstream.video.android.core.call

import android.os.Build
import android.os.PowerManager
import android.os.PowerManager.THERMAL_STATUS_CRITICAL
import android.os.PowerManager.THERMAL_STATUS_EMERGENCY
import android.os.PowerManager.THERMAL_STATUS_LIGHT
import android.os.PowerManager.THERMAL_STATUS_MODERATE
import android.os.PowerManager.THERMAL_STATUS_NONE
import android.os.PowerManager.THERMAL_STATUS_SEVERE
import android.os.PowerManager.THERMAL_STATUS_SHUTDOWN
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleObserver
import androidx.lifecycle.LifecycleOwner
import io.getstream.android.video.generated.models.OwnCapability
import io.getstream.android.video.generated.models.VideoEvent
import io.getstream.log.StreamLog
import io.getstream.log.taggedLogger
import io.getstream.result.Error
import io.getstream.result.Result
import io.getstream.result.Result.Failure
import io.getstream.result.Result.Success
import io.getstream.video.android.core.BackendCause
import io.getstream.video.android.core.BuildConfig
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.CallLeaveReason
import io.getstream.video.android.core.DeviceStatus
import io.getstream.video.android.core.MediaManagerImpl
import io.getstream.video.android.core.RealtimeConnection
import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.analytics.call.observer.SfuAnalytics
import io.getstream.video.android.core.analytics.reporting.model.AnalyticsCallAbortReason
import io.getstream.video.android.core.call.components.CallSessionManager
import io.getstream.video.android.core.call.connection.Publisher
import io.getstream.video.android.core.call.connection.StreamPeerConnection
import io.getstream.video.android.core.call.connection.Subscriber
import io.getstream.video.android.core.call.connection.utils.safeApiCall
import io.getstream.video.android.core.call.scope.ScopeProvider
import io.getstream.video.android.core.call.stats.model.RtcStatsReport
import io.getstream.video.android.core.call.utils.SessionFatalException
import io.getstream.video.android.core.call.utils.TrackOverridesHandler
import io.getstream.video.android.core.call.utils.stringify
import io.getstream.video.android.core.dispatchers.DispatcherProvider
import io.getstream.video.android.core.e2ee.StreamEncryptionManager
import io.getstream.video.android.core.errors.VideoErrorCode
import io.getstream.video.android.core.events.CallEndedSfuEvent
import io.getstream.video.android.core.events.ChangePublishOptionsEvent
import io.getstream.video.android.core.events.ChangePublishQualityEvent
import io.getstream.video.android.core.events.ErrorEvent
import io.getstream.video.android.core.events.GoAwayEvent
import io.getstream.video.android.core.events.ICERestartEvent
import io.getstream.video.android.core.events.ICETrickleEvent
import io.getstream.video.android.core.events.InboundStateNotificationEvent
import io.getstream.video.android.core.events.JoinCallResponseEvent
import io.getstream.video.android.core.events.ParticipantJoinedEvent
import io.getstream.video.android.core.events.ParticipantLeftEvent
import io.getstream.video.android.core.events.SfuDataEvent
import io.getstream.video.android.core.events.SfuDataRequest
import io.getstream.video.android.core.events.SubscriberOfferEvent
import io.getstream.video.android.core.events.TrackPublishedEvent
import io.getstream.video.android.core.events.TrackUnpublishedEvent
import io.getstream.video.android.core.internal.module.SfuConnectionModule
import io.getstream.video.android.core.model.AudioTrack
import io.getstream.video.android.core.model.IceCandidate
import io.getstream.video.android.core.model.IceServer
import io.getstream.video.android.core.model.MediaTrack
import io.getstream.video.android.core.model.StreamPeerType
import io.getstream.video.android.core.model.VideoTrack
import io.getstream.video.android.core.model.toPeerType
import io.getstream.video.android.core.socket.common.token.TokenRepository
import io.getstream.video.android.core.socket.sfu.state.SfuSocketState
import io.getstream.video.android.core.toJson
import io.getstream.video.android.core.trace.PeerConnectionTraceKey
import io.getstream.video.android.core.trace.TraceSlice
import io.getstream.video.android.core.trace.Tracer
import io.getstream.video.android.core.trace.TracerManager
import io.getstream.video.android.core.trace.serialize
import io.getstream.video.android.core.utils.AtomicUnitCall
import io.getstream.video.android.core.utils.SerialProcessor
import io.getstream.video.android.core.utils.buildConnectionConfiguration
import io.getstream.video.android.core.utils.buildRemoteIceServers
import io.getstream.video.android.core.utils.debugOnly
import io.getstream.video.android.core.utils.defaultConstraints
import io.getstream.video.android.core.utils.safeCall
import io.getstream.video.android.core.utils.safeCallWithDefault
import io.getstream.video.android.core.utils.stringify
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RTCStatsReport
import org.webrtc.RtpTransceiver.RtpTransceiverDirection
import org.webrtc.SessionDescription
import stream.video.sfu.event.JoinRequest
import stream.video.sfu.event.LeaveCallRequest
import stream.video.sfu.event.ReconnectDetails
import stream.video.sfu.event.SfuRequest
import stream.video.sfu.models.AndroidState
import stream.video.sfu.models.AndroidThermalState
import stream.video.sfu.models.ClientDetails
import stream.video.sfu.models.Device
import stream.video.sfu.models.ICETrickle
import stream.video.sfu.models.OS
import stream.video.sfu.models.ParticipantSource
import stream.video.sfu.models.PeerType
import stream.video.sfu.models.PublishOption
import stream.video.sfu.models.Sdk
import stream.video.sfu.models.SdkType
import stream.video.sfu.models.TrackInfo
import stream.video.sfu.models.TrackType
import stream.video.sfu.models.VideoDimension
import stream.video.sfu.models.WebsocketReconnectStrategy
import stream.video.sfu.signal.ICERestartRequest
import stream.video.sfu.signal.ICERestartResponse
import stream.video.sfu.signal.ICETrickleResponse
import stream.video.sfu.signal.Reconnection
import stream.video.sfu.signal.SendStatsRequest
import stream.video.sfu.signal.StartNoiseCancellationRequest
import stream.video.sfu.signal.StartNoiseCancellationResponse
import stream.video.sfu.signal.StopNoiseCancellationRequest
import stream.video.sfu.signal.StopNoiseCancellationResponse
import stream.video.sfu.signal.Telemetry
import stream.video.sfu.signal.TrackMuteState
import stream.video.sfu.signal.TrackSubscriptionDetails
import stream.video.sfu.signal.UpdateMuteStatesRequest
import stream.video.sfu.signal.UpdateMuteStatesResponse
import stream.video.sfu.signal.UpdateSubscriptionsRequest
import stream.video.sfu.signal.UpdateSubscriptionsResponse
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Keeps track of which track is being rendered at what resolution.
 * Also stores if the track is visible or not
 */
data class TrackDimensions(
    var dimensions: VideoDimension,
    var visible: Boolean = false,
)

/**
 * The RtcSession sets up 2 peer connection
 * - The publisher peer connection
 * - The subscriber peer connection
 *
 * It handles everything webrtc related.
 * State is handled by the call state class
 *
 * @see io.getstream.video.android.core.CallState
 *
 * Audio/video management is done by the MediaManager
 *
 * @see MediaManagerImpl
 *
 * This is how the offer/answer cycle works
 *
 * * sessionId is created locally as a random UUID
 * * create the peer connections
 * * capture audio and video (if we're not doing so already, in many apps it should already be on for the preview screen)
 * * execute the join request
 * * add the audio/video tracks which triggers onNegotiationNeeded
 * * onNegotiationNeeded(which calls SetPublisherRequest)
 * * JoinCallResponseEvent returns info on the call's state
 *
 * Dynascale automatically negotiates resolutions across clients
 *
 * * We send what resolutions we want using UpdateSubscriptionsRequest.
 * * It should be triggered as we paginate through participants
 * * Or when the UI layout changes
 * * The SFU tells us what resolution to publish using the ChangePublishQualityEvent event
 *
 * For developers: RtcSession throws [IllegalStateException] because its [coroutineScope] & [rtcSessionScope] throws it
 */
internal class PeerConnectionNotUsableException :
    Exception("Peer connections are not usable after fast reconnect")

/**
 * Outcome of [RtcSession.connectInternal] — either the SFU socket
 * connected successfully or the attempt failed.
 */
internal sealed class SfuConnectionResult {
    object Success : SfuConnectionResult()

    /**
     * The connection attempt failed.
     *
     * @param cause the classified failure cause. Callers can use it to decide
     * whether to start recovery, await recovery already started by `stateJob`,
     * or fail immediately.
     * @param cause See [SfuConnectFailureCause]
     * @param abortReason the analytics abort reason derived from the disconnect
     * state's error code, or `null` when the terminal state carried no error.
     * The caller (the join flow) decides whether/when to report it, so that
     * analytics are not emitted for reconnect-driven `connectInternal` calls.
     * @param reconnectStrategy the strategy the SFU asked for, taken from the socket's
     * [SfuSocketState.Disconnected.DisconnectedTemporarily] state, or `null` when the socket
     * ended in any other state. A REJOIN here means a FAST retry cannot succeed (the SFU no
     * longer knows this participant), so the reconnect loop escalates immediately.
     */
    data class Failure(
        val error: Exception,
        val cause: SfuConnectFailureCause,
        val abortReason: AnalyticsCallAbortReason? = null,
        val reconnectStrategy: WebsocketReconnectStrategy? = null,
    ) : SfuConnectionResult()
}

/**
 * Outcome of [RtcSession.fastReconnect] — extends [SfuConnectionResult]
 * semantics with a [PeerConnectionStale] case for when the socket
 * connected but peer connections are no longer usable.
 */
internal sealed class FastReconnectResult {
    object Connected : FastReconnectResult()
    object PeerConnectionStale : FastReconnectResult()

    /**
     * The fast reconnect failed. [reconnectStrategy] is the strategy the SFU asked for, if any
     * (see [SfuConnectionResult.Failure.reconnectStrategy]).
     */
    data class Failed(
        val error: Exception,
        val reconnectStrategy: WebsocketReconnectStrategy? = null,
    ) : FastReconnectResult()
}

public open class RtcSession internal constructor(
    client: StreamVideo,
    private val sessionCounter: Int = 0,
    private val powerManager: PowerManager?,
    private val call: Call,
    private val sessionManager: CallSessionManager,
    private val sessionId: String,
    private val apiKey: String,
    private val lifecycle: Lifecycle,
    internal var sfuUrl: String,
    internal var sfuWsUrl: String,
    internal var sfuToken: String,
    internal var sfuName: String,
    internal var remoteIceServers: List<IceServer>,
    internal val clientImpl: StreamVideoClient = client as StreamVideoClient,
    private val supervisorJob: CompletableJob = SupervisorJob(),
    private val scopeProvider: ScopeProvider = call.scopeProvider,
    private val coroutineScope: CoroutineScope = scopeProvider.getCoroutineScope(supervisorJob),
    private val rtcSessionScope: CoroutineScope = scopeProvider.getRtcSessionScope(
        supervisorJob,
        call.id,
    ),
    private val serialProcessor: SerialProcessor = SerialProcessor(rtcSessionScope),
    private val tracerManager: TracerManager = TracerManager(clientImpl.enableStatsCollection),
    internal val sfuTracer: Tracer = tracerManager.tracer(
        "${sessionCounter + 1}-${
            sfuUrl.replace(
                "https://",
                "",
            ).replace("/twirp", "")
        }",
    ),
    private val sfuAnalytics: SfuAnalytics,
    private val sfuConnectionModuleProvider: () -> SfuConnectionModule = {
        SfuConnectionModule(
            context = clientImpl.context,
            apiKey = apiKey,
            apiUrl = sfuUrl,
            wssUrl = sfuWsUrl,
            connectionTimeoutInMs = clientImpl.connectionTimeoutInMs,
            lifecycle = lifecycle,
            onSfuApiError = { error ->
                if (call.state.connection.value is RealtimeConnection.Disconnected) return@SfuConnectionModule
                val strategy = when (error.code) {
                    // WebSocket signaling channel is broken — try to re-establish it.
                    stream.video.sfu.models.ErrorCode.ERROR_CODE_PARTICIPANT_SIGNAL_LOST ->
                        WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST
                    // The SFU no longer knows this participant — need a full rejoin.
                    stream.video.sfu.models.ErrorCode.ERROR_CODE_PARTICIPANT_NOT_FOUND,
                    stream.video.sfu.models.ErrorCode.ERROR_CODE_PARTICIPANT_MEDIA_TRANSPORT_FAILURE,
                    stream.video.sfu.models.ErrorCode.ERROR_CODE_PARTICIPANT_RECONNECT_FAILED,
                    stream.video.sfu.models.ErrorCode.ERROR_CODE_CALL_NOT_FOUND,
                    ->
                        WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN
                    else -> {
                        StreamLog.w("Video:RtcSession") {
                            "[onSfuApiError] Unhandled session-fatal error ${error.code}: ${error.message}"
                        }
                        WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_REJOIN
                    }
                }
                call.scope.launch {
                    call.reconnect(strategy, "SfuApiError:${error.message}:${error.code}")
                }
            },
            tracer = sfuTracer,
            tokenRepository = TokenRepository(sfuToken),
            sfuAnalytics = sfuAnalytics,
        )
    },
    /**
     * When false, the session never creates the SFU connection or any peer connection, and
     * leaves the shared peer connection factory untouched. Only [EmptyRtcSession] passes false.
     */
    initializeRtc: Boolean = true,
) {
    private val muteStateSyncJobs = TrackKeyedJobs()

    /**
     * When false, [setMuteState] still records the latest desired mute bits locally but does
     * not POST [UpdateMuteStatesRequest] — starts false until [connectRtc] runs after the
     * SFU accepts the join, and is cleared again while this session's SFU is being torn down
     * for reconnect/migration so a media collector cannot target an unjoined or stale
     * connection.
     */
    private val muteSyncEnabled = AtomicBoolean(false)

    /**
     * Becomes true once the SFU has accepted this session's join ([SfuSocketState.Connected] /
     * [JoinCallResponseEvent]). Outbound SFU Twirp requests that require an active participant
     * on the SFU (such as `UpdateSubscriptions` and `SendStats`) are skipped while false so a
     * pre-join call cannot trigger `ERROR_CODE_PARTICIPANT_NOT_FOUND` and a rejoin loop.
     *
     * Cleared on [cleanup]. Intentionally kept true across temporary disconnects after a
     * successful join so disconnect/fast-reconnect telemetry can still be reported.
     */
    private val hasJoinedSfu = AtomicBoolean(false)

    /**
     * True while the SFU has not yet accepted this session's join. There is no SFU session to
     * resume yet, so the reconnect loop uses REJOIN instead of FAST.
     */
    internal val isAwaitingSfuJoin: Boolean
        get() = !hasJoinedSfu.get()

    private val oneBasedSessionCounter = sessionCounter + 1

    /**
     * Number of SFU WebSocket *retries* for this session. Starts at 0 and stays there
     * for the initial connect; incremented only on reconnection attempts (any
     * [connectInternal] call carrying [ReconnectDetails]). Reset to 0 once the socket
     * reaches [SfuSocketState.Connected].
     */
    internal val sfuWsRetryCount = AtomicInteger(0)

    private var stateJob: Job? = null
    private var eventJob: Job? = null
    internal val socket
        get() = sfuConnectionModule.socketConnection

    private val publisherTracer = tracerManager.tracer("$oneBasedSessionCounter-pub")
    private val subscriberTracer = tracerManager.tracer("$oneBasedSessionCounter-sub")

    private val logger by taggedLogger("Video:RtcSession")
    private val networkStateProvider by lazy {
        clientImpl.coordinatorConnectionModule.networkStateProvider
    }

    /**
     * Data class representing a track that arrived before its participant existed.
     *
     * These tracks are stored temporarily until the participant information arrives,
     * at which point they can be reconciled and attached to the participant.
     */
    private data class OrphanedTrack(
        val sessionId: String,
        val trackType: TrackType,
        val track: MediaTrack,
    )

    /**
     * Storage for tracks that arrived before their participants.
     * ConcurrentHashMap for thread-safe put/remove operations.
     * Compound operations (takeOrphanedTracks) require additional synchronization.
     * Key format: "$sessionId:${trackType.value}"
     */
    private val orphanedTracks = java.util.concurrent.ConcurrentHashMap<String, OrphanedTrack>()

    /**
     * Generates a unique key for the orphaned tracks map.
     */
    private fun orphanedTrackKey(sessionId: String, trackType: TrackType): String =
        "$sessionId:${trackType.value}"

    internal val trackOverridesHandler = TrackOverridesHandler(
        onOverridesUpdate = {
            setVideoSubscriptions()
            call.state._participantVideoEnabledOverrides.value = it.mapValues { it.value.visible }
        },
        logger = logger,
    )

    private fun getTrack(sessionId: String, type: TrackType): MediaTrack? {
        val track = subscriber.value?.getTrack(
            sessionId,
            type,
        )
        if (track == null) {
            logger.w { "[getTrack] #sfu; #track; track is null for sessionId: $sessionId, type: $type" }
        }
        return track
    }

    private fun setTrack(sessionId: String, type: TrackType, track: MediaTrack) {
        val participant = call.state.getParticipantBySessionId(sessionId)

        if (participant == null) {
            logger.w {
                "[setTrack] #orphaned-track; Participant not found for sessionId=$sessionId, " +
                    "registering orphaned track (type=$type)"
            }
            registerOrphanedTrack(sessionId, type, track)
            return
        }

        when (type) {
            TrackType.TRACK_TYPE_VIDEO -> {
                participant.setVideoTrack(track.asVideoTrack())
            }

            TrackType.TRACK_TYPE_AUDIO -> {
                participant._audioTrack.value = track.asAudioTrack()
            }

            TrackType.TRACK_TYPE_SCREEN_SHARE, TrackType.TRACK_TYPE_SCREEN_SHARE_AUDIO -> {
                participant._screenSharingTrack.value = track.asVideoTrack()
            }

            TrackType.TRACK_TYPE_UNSPECIFIED -> {
                logger.w { "Unspecified track type" }
            }
        }
    }

    /**
     * Registers a track that arrived before its participant existed.
     * The track will be stored until the participant is created, at which point
     * it can be reconciled and attached via [takeOrphanedTracks].
     * Thread-safe: ConcurrentHashMap.put() is atomic.
     */
    private fun registerOrphanedTrack(sessionId: String, trackType: TrackType, track: MediaTrack) {
        val key = orphanedTrackKey(sessionId, trackType)
        orphanedTracks[key] = OrphanedTrack(sessionId, trackType, track)
        subscriberTracer.trace("orphaned-track", "$sessionId:$trackType")
        logger.i {
            "[registerOrphanedTrack] #orphaned-track; Registered track for sessionId=$sessionId, " +
                "type=$trackType, total orphaned=${orphanedTracks.size}"
        }
    }

    /**
     * Retrieves and removes all orphaned tracks for a specific sessionId.
     * Returns a list of track type to track pairs that can be attached to the participant.
     * Synchronized to prevent concurrent reconciliation of the same tracks.
     */
    private fun takeOrphanedTracks(
        sessionId: String,
    ): List<Pair<TrackType, MediaTrack>> = synchronized(orphanedTracks) {
        val tracks = mutableListOf<Pair<TrackType, MediaTrack>>()

        // Remove all tracks for this sessionId
        val iterator = orphanedTracks.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.sessionId == sessionId) {
                tracks.add(entry.value.trackType to entry.value.track)
                iterator.remove()
            }
        }

        if (tracks.isNotEmpty()) {
            logger.i {
                "[takeOrphanedTracks] #orphaned-track; Retrieved ${tracks.size} orphaned tracks " +
                    "for sessionId=$sessionId, remaining orphaned=${orphanedTracks.size}"
            }
        }

        tracks
    }

    /**
     * Reconciles orphaned tracks for a participant by attaching any tracks
     * that arrived before the participant was created.
     */
    private fun reconcileOrphanedTracks(sessionId: String) {
        val tracks = takeOrphanedTracks(sessionId)

        if (tracks.isEmpty()) return

        logger.i {
            "[reconcileOrphanedTracks] #orphaned-track; Reconciling ${tracks.size} orphaned tracks " +
                "for sessionId=$sessionId"
        }

        subscriberTracer.trace("reconcile-tracks", tracks.toString())
        tracks.forEach { (trackType, track) ->
            setTrack(sessionId, trackType, track)
        }
    }

    /**
     * Cleans up a specific orphaned track when the underlying WebRTC track is removed.
     * This handles the case where a WebRTC stream is removed while the track is still orphaned
     * (before participant info arrived). Matches JS SDK's track.addEventListener('ended') cleanup.
     * Thread-safe: ConcurrentHashMap.remove() is atomic.
     *
     * @param sessionId The session ID of the participant.
     * @param trackType The specific track type to cleanup.
     */
    private fun cleanupOrphanedTracksForSessionAndType(sessionId: String, trackType: TrackType) {
        val key = orphanedTrackKey(sessionId, trackType)
        val removed = orphanedTracks.remove(key)
        if (removed != null) {
            logger.i {
                "[cleanupOrphanedTracksForSessionAndType] #orphaned-track; Removed orphaned track " +
                    "for sessionId=$sessionId, trackType=$trackType due to stream removal, " +
                    "remaining orphaned=${orphanedTracks.size}"
            }
        }
    }

    private fun getLocalTrack(type: TrackType): MediaTrack? {
        return getTrack(sessionId, type)
    }

    private fun setLocalTrack(type: TrackType, track: MediaTrack) {
        subscriber.value?.setTrack(sessionId, type, track)
        return setTrack(sessionId, type, track)
    }

    /**
     * Creates and publishes an audio track for transmitting audio.
     * This is used both when microphone is enabled and when screen sharing starts with muted microphone.
     */
    @VisibleForTesting
    internal suspend fun createAndPublishAudioTrack() {
        val canUserSendAudio = call.state.ownCapabilities.value.contains(
            OwnCapability.SendAudio,
        )
        if (!canUserSendAudio) {
            return
        }

        val streamId = buildTrackId(TrackType.TRACK_TYPE_AUDIO)
        val audio = publisher.value?.publishStream(
            streamId,
            TrackType.TRACK_TYPE_AUDIO,
        ).asPublishedOrNull<org.webrtc.AudioTrack>(TrackType.TRACK_TYPE_AUDIO) ?: return

        setMuteState(isEnabled = true, TrackType.TRACK_TYPE_AUDIO)
        setLocalTrack(
            TrackType.TRACK_TYPE_AUDIO,
            AudioTrack(
                streamId = streamId,
                audio = audio,
            ),
        )
    }

    private inline fun <reified T : MediaStreamTrack> MediaStreamTrack?.asPublishedOrNull(
        trackType: TrackType,
    ): T? {
        val typed = this as? T
        if (typed == null) {
            logger.w {
                "[trackPublishing] Skipping $trackType: no track from publisher " +
                    "(publisher missing, no publish options, or publish failed)"
            }
        }
        return typed
    }

    /**
     * Moves publishing onto a freshly built audio track, so audio-source constraints that are
     * fixed at source creation can be changed without rejoining.
     *
     * No renegotiation: replacing a sender's track does not change the SDP. When nothing is
     * published yet the new pair simply becomes current.
     *
     * @return true when the pipeline was rebuilt.
     */
    internal fun rebuildAudioCapturePipeline(): Boolean =
        call.mediaManager.replaceAudioSourceAndTrack { newTrack ->
            val publisher = publisher.value
            // Nothing published yet — no publisher, or a publisher with no audio sender
            // (joined muted) — so there is no sender to move and the new pair stands. The
            // next publishStream reads mediaManager.audioSource, which is now this pair.
            if (publisher == null || !publisher.hasLiveAudioSender()) {
                return@replaceAudioSourceAndTrack true
            }

            publisher.replaceAudioTrack(newTrack).also { replaced ->
                if (replaced) {
                    // The local participant's track has to point at what is actually being sent.
                    setLocalTrack(
                        TrackType.TRACK_TYPE_AUDIO,
                        AudioTrack(
                            streamId = buildTrackId(TrackType.TRACK_TYPE_AUDIO),
                            audio = newTrack,
                        ),
                    )
                }
            }
        }

    /**
     * Applies a maximum audio bitrate to the live publisher, with no renegotiation.
     *
     * @return true when a live audio sender accepted it.
     */
    internal fun setAudioMaxBitrate(maxBitrateBps: Int): Boolean =
        publisher.value?.setAudioMaxBitrate(maxBitrateBps) ?: false

    /**
     * Whether an audio sender exists to take a bitrate ceiling. No publisher is the same as
     * no sender: the next transceiver is built from the published profile.
     */
    internal fun hasLiveAudioSender(): Boolean =
        publisher.value?.hasLiveAudioSender() ?: false

    /** The maximum bitrate on the live audio sender, or null when nothing is publishing audio. */
    internal fun audioMaxBitrate(): Int? = publisher.value?.audioMaxBitrate()

    /** The audio bitrate the SFU negotiated at join, or null when nothing publishes audio. */
    internal fun negotiatedAudioBitrate(): Int? = publisher.value?.negotiatedAudioBitrate()

    /** The bitrate the SFU offers for [profile], or null when it named none. */
    internal fun audioBitrateFor(profile: stream.video.sfu.models.AudioBitrateProfile): Int? =
        publisher.value?.audioBitrateFor(profile)

    /**
     * Connection and WebRTC.
     */

    private var iceServers = buildRemoteIceServers(remoteIceServers)

    private val connectionConfiguration: PeerConnection.RTCConfiguration
        get() = buildConnectionConfiguration(iceServers)

    internal val subscriber: MutableStateFlow<Subscriber?> = MutableStateFlow(null)
    internal val publisher: MutableStateFlow<Publisher?> = MutableStateFlow(null)

    internal lateinit var sfuConnectionModule: SfuConnectionModule

    private val clientDetails = ClientDetails(
        os = OS(
            name = "Android",
            version = Build.VERSION.SDK_INT.toString(),
        ),
        device = Device(
            name = "${Build.MANUFACTURER} : ${Build.MODEL}",
        ),
        sdk = Sdk(
            type = SdkType.SDK_TYPE_ANDROID,
            major = BuildConfig.STREAM_VIDEO_VERSION_MAJOR.toString(),
            minor = BuildConfig.STREAM_VIDEO_VERSION_MINOR.toString(),
            patch = BuildConfig.STREAM_VIDEO_VERSION_PATCH.toString(),
        ),
    )

    /**
     * Used during a SFU migration as a temporary new SFU connection. Is null before and after
     * the migration is finished.
     */
    private var sfuConnectionMigrationModule: SfuConnectionModule? = null

    private val _sfuSfuSocketState =
        MutableStateFlow<SfuSocketState>(SfuSocketState.Disconnected.Stopped)
    val sfuSocketState = _sfuSfuSocketState.asStateFlow()

    private var lifecycleObserver: LifecycleObserver? = null

    /**
     * Check if the SDK is initialized.
     */
    internal fun isSDKInitialized() = StreamVideo.isInstalled

    /**
     * Records whether the app attached an encryption manager to this call.
     *
     * [Call.setE2EEManager] has to run before [join], so no session and therefore no tracer exists
     * at the moment the app calls it. Session creation is the first point where that choice can
     * reach the stats pipeline, and it is also the point that acts on it: the publisher and the
     * subscriber capture the manager as they are built, just below.
     *
     * Only the setup is traced, not the encryption events native reports afterwards: those arrive
     * per frame on every client, which is far more volume than call stats should carry. Apps observe
     * them through [StreamEncryptionManager.setEventListener] instead.
     */
    private fun traceE2EEConfiguration() {
        val manager = call.e2eeManager
        if (manager == null) {
            sfuTracer.trace(PeerConnectionTraceKey.E2EE_SET_MANAGER.value, "none")
            return
        }

        val algorithm = (manager as? StreamEncryptionManager)?.let {
            // Reads native state, which an app-owned manager may already have disposed.
            safeCallWithDefault(null) { it.algorithm.name }
        }
        sfuTracer.trace(
            PeerConnectionTraceKey.E2EE_SET_MANAGER.value,
            buildString {
                append("manager=${manager.javaClass.simpleName}")
                algorithm?.let { append(" algorithm=$it") }
            },
        )
    }

    init {
        if (!isSDKInitialized()) {
            throw IllegalArgumentException(
                "SDK hasn't been initialised yet - can't start a RtcSession",
            )
        }
        if (initializeRtc) {
            setUpRtc()
        }
    }

    private fun setUpRtc() {
        logger.i { "<init> #sfu; #track; no args" }

        traceE2EEConfiguration()

        // step 1 setup the peer connections
        // publisher = createPublisher()

        val sfuConnectionModule: SfuConnectionModule = sfuConnectionModuleProvider.invoke()
        setSfuConnectionModule(sfuConnectionModule)

        subscriber.value = createSubscriber()

        coroutineScope.launch {
            subscriber.value?.streams()?.collect {
                val (sessionId, trackType, track) = it
                logger.d {
                    "[streams] #sfu; #track; sessionId: $sessionId, trackType: $trackType, mediaStream: $track"
                }
                setTrack(sessionId, trackType, track)
            }
        }

        coroutineScope.launch {
            withContext(Dispatchers.Main) {
                if (lifecycleObserver == null) {
                    lifecycleObserver = object : DefaultLifecycleObserver {

                        override fun onPause(owner: LifecycleOwner) {
                            super.onPause(owner)
                            sfuTracer.trace("onBackground", null)
                        }

                        override fun onResume(owner: LifecycleOwner) {
                            super.onResume(owner)
                            sfuTracer.trace("onForeground", null)
                        }
                    }
                }
                safeCall {
                    lifecycle.addObserver(lifecycleObserver!!)
                }
            }
        }

        // Listen for removed streams to cleanup orphaned tracks
        coroutineScope.launch {
            subscriber.value?.removedStreams()?.collect { removed ->
                val (sessionId, trackType) = removed
                logger.i {
                    "[removedStreams] #sfu; #track; #orphaned-track; Cleaning up orphaned tracks for " +
                        "sessionId=$sessionId, trackType=$trackType"
                }
                cleanupOrphanedTracksForSessionAndType(sessionId, trackType)
            }
        }

        listenToSfuSocket()

        call.peerConnectionFactory.setAudioSampleCallback { it ->
            call.processAudioSample(it)
        }

        call.peerConnectionFactory.setAudioRecordDataCallback { audioFormat, channelCount, sampleRate, sampleData ->
            call.audioFilter?.applyFilter(
                audioFormat = audioFormat,
                channelCount = channelCount,
                sampleRate = sampleRate,
                sampleData = sampleData,
            )
        }

        // Set up screen audio bytes provider for mixing with microphone audio during screen sharing
        call.peerConnectionFactory.setScreenAudioBytesProvider { bytesRequested ->
            call.mediaManager.screenShare.getScreenAudioBytes(bytesRequested)
        }

        // Set up microphone enabled provider to check if microphone should be included in mixing
        call.peerConnectionFactory.setMicrophoneEnabledProvider {
            call.mediaManager.microphone.isEnabled.value
        }
    }

    private var participantsMonitoringJob: Job? = null
    private var iceMonitoringJob: Job? = null

    private fun listenToSfuSocket() {
        // cancel any old socket monitoring if needed
        eventJob?.cancel()
        stateJob?.cancel()
        participantsMonitoringJob?.cancel()

        participantsMonitoringJob = coroutineScope.launch {
            call.state.participants.collect {
                subscriber.value?.setTrackLookupPrefixes(it.associate { it.trackLookupPrefix to it.sessionId })
            }
        }

        /**
         * Monitors [SfuSocketState] transitions and delegates reconnection to
         * [Call.reconnect] — the unified retry loop that handles escalation
         * (FAST → REJOIN, MIGRATE → REJOIN).
         *
         * **Connected** — promotes the call to [RealtimeConnection.Connected]
         * and flushes any pending ICE trickle candidates.
         *
         * **DisconnectedTemporarily** — forwards the SFU-provided strategy
         * straight to [Call.reconnect]. The retry loop inside `reconnect` owns
         * all escalation logic; this layer is intentionally thin.
         *
         * **WebSocketEventLost** — HealthMonitor detected event loss; triggers
         * a FAST reconnect.
         *
         * **DisconnectedPermanently** — if the call was already [RealtimeConnection.Connected],
         * leaves the call so it does not stay stuck in `Connected` with a dead SFU socket.
         * Initial-join and reconnect-loop failures are left to `CallJoinCoordinator` /
         * `CallReconnector` via `connectInternal()`.
         */
        stateJob = coroutineScope.launch {
            sfuConnectionModule.socketConnection.state().collect { sfuSocketState ->
                logger.d {
                    "[stateJob] SFU socket: $sfuSocketState | " +
                        "connection: ${call.state.connection.value} ($sfuName)"
                }
                _sfuSfuSocketState.value = sfuSocketState
                when (sfuSocketState) {
                    is SfuSocketState.Connected -> {
                        hasJoinedSfu.set(true)
                        // Capture how many retries it took, then reset for the next cycle.
                        val retryCount = sfuWsRetryCount.getAndSet(0)
                        call.state._connection.value =
                            RealtimeConnection.Connected
                        call.onSfuConnectionEstablished()
                        startIceMonitoring()

                        val pendingTrickleEvents = iceTricklePendingEvents.toList()
                        iceTricklePendingEvents.clear()
                        pendingTrickleEvents.forEach {
                            sendIceCandidate(it.first, it.second)
                        }
                        // Success scenario analytics
                        call.callAnalytics.sfuAnalytics.onSfuWsCompleted(
                            success = true,
                            retryCount = retryCount,
                        )
                    }

                    is SfuSocketState.Connecting -> {
                        val current = call.state.connection.value
                        if (current !is RealtimeConnection.Reconnecting &&
                            current !is RealtimeConnection.Migrating
                        ) {
                            call.state._connection.value = RealtimeConnection.InProgress
                        }
                    }

                    is SfuSocketState.Disconnected.DisconnectedTemporarily -> {
                        // Covers generic socket drops and connection timeouts alike — the
                        // carried error holds the exact code/reason, so no per-type branching.
                        val strategy = sfuSocketState.reconnectStrategy
                        val reason = "SFU:${sfuSocketState.error.message}:$strategy"
                        logger.w { "[stateJob] SFU sent $strategy for $sfuName" }
                        call.scope.launch { call.reconnect(strategy, reason) }
                    }

                    is SfuSocketState.Disconnected.WebSocketEventLost -> {
                        logger.w { "[stateJob] HealthMonitor detected event loss for $sfuName — triggering reconnect" }
                        call.scope.launch {
                            call.reconnect(
                                WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_FAST,
                                "SFU:healthcheck-timeout",
                            )
                        }
                    }

                    is SfuSocketState.Disconnected.DisconnectedPermanently -> {
                        if (call.state.connection.value is RealtimeConnection.Connected) {
                            logger.e {
                                "[stateJob] Permanent SFU socket disconnect while connected for $sfuName: " +
                                    "${sfuSocketState.error} — leaving call"
                            }
                            call.leave(
                                CallLeaveReason.Backend(
                                    cause = BackendCause.SFU_DISCONNECT,
                                    message = "SFU:permanent-disconnect:${sfuSocketState.error.message}",
                                ),
                            )
                        }
                    }

                    else -> { }
                }
            }
        }

        // listen to socket events and errors
        eventJob = coroutineScope.launch {
            sfuConnectionModule.socketConnection.events().collect {
                traceEvent(it)
                clientImpl.fireEvent(it, call.cid)
            }
        }
    }

    /** Applies [iceHealthTransition] to the current state. Internal for direct testing. */
    internal fun evaluateIceHealth() {
        val pubIce = publisher.value?.iceState?.value
        val subIce = subscriber.value?.iceState?.value
        val next = iceHealthTransition(
            connection = call.state.connection.value,
            sfuSocketConnected = _sfuSfuSocketState.value is SfuSocketState.Connected,
            publisherIce = pubIce,
            subscriberIce = subIce,
        )
        if (next != null) {
            logger.i { "[iceMonitor] pub=$pubIce, sub=$subIce — marking $next" }
            call.state._connection.value = next
        }
    }

    private fun startIceMonitoring() {
        if (iceMonitoringJob?.isActive == true) return
        iceMonitoringJob = coroutineScope.launch {
            launch {
                publisher.collect { pub ->
                    pub?.iceState?.collect { evaluateIceHealth() }
                }
            }
            launch {
                subscriber.collect { sub ->
                    sub?.iceState?.collect { evaluateIceHealth() }
                }
            }
            // The evaluation is edge-triggered by ICE changes, but after a reconnect the ICE
            // states can settle before the SFU socket reports Connected. Re-evaluate on socket
            // state changes too, so recovery does not depend on a later ICE transition.
            launch {
                _sfuSfuSocketState.collect { evaluateIceHealth() }
            }
        }
    }

    /** Records an SFU event on [sfuTracer]. Internal so tests can cover each branch. */
    internal fun traceEvent(it: SfuDataEvent) = safeCall {
        // Wire and data-class toString() read fields directly. Moshi reflection here
        // required keeping every stream.video.sfu class, and minification dropped the trace.
        when (it) {
            is ChangePublishQualityEvent -> {
                sfuTracer.trace(
                    PeerConnectionTraceKey.CHANGE_PUBLISH_QUALITY.value,
                    it.changePublishQuality.toString(),
                )
            }

            is ChangePublishOptionsEvent -> {
                sfuTracer.trace(
                    PeerConnectionTraceKey.CHANGE_PUBLISH_OPTIONS.value,
                    it.change.publish_options.toString(),
                )
            }

            is GoAwayEvent -> {
                sfuTracer.trace(PeerConnectionTraceKey.GO_AWAY.value, it.toString())
            }

            is CallEndedSfuEvent -> {
                sfuTracer.trace(PeerConnectionTraceKey.CALL_ENDED.value, it.toString())
            }

            is ErrorEvent -> {
                sfuTracer.trace(PeerConnectionTraceKey.SFU_ERROR.value, it.toString())
            }

            else -> {
                // Don't trace this event.
            }
        }
    }

    /**
     * @param forceRestart - set to true if you want to force restart both ICE connections
     * regardless of their current connection status (even if they are CONNECTED)
     */
    public open suspend fun reconnect(forceRestart: Boolean) {
        // ice restart
        val subscriberAsync = rtcSessionScope.async {
            subscriber.value?.let {
                if (!it.isHealthy()) {
                    logger.i { "ice restarting subscriber peer connection" }
                    requestSubscriberIceRestart()
                }
            }
        }

        val publisherAsync = rtcSessionScope.async {
            publisher.value?.let {
                if (!it.isHealthy() || forceRestart) {
                    logger.i { "ice restarting publisher peer connection (force restart = $forceRestart)" }
                    it.restartIce("it.isHealthy() = ${it.isHealthy()}, forceRestart=$forceRestart")
                }
            }
        }

        awaitAll(subscriberAsync, publisherAsync)
    }

    /**
     * Public entry point kept for backward compatibility.
     * Delegates to [connectInternal] and throws on failure.
     *
     * Prefer [connectInternal] which returns a typed [SfuConnectionResult]
     * instead of throwing, enabling exhaustive `when` handling.
     */
    @Deprecated(
        message = "Use connectInternal() which returns SfuConnectionResult instead of throwing.",
        replaceWith = ReplaceWith("connectInternal(reconnectDetails, options)"),
    )
    public open suspend fun connect(
        reconnectDetails: ReconnectDetails? = null,
        options: List<PublishOption>? = null,
    ) {
        when (val result = connectInternal(reconnectDetails, options)) {
            is SfuConnectionResult.Success -> Unit
            is SfuConnectionResult.Failure -> throw result.error
        }
    }

    /**
     * Connects to the SFU and suspends until the connection is established or
     * fails. Returns a typed [SfuConnectionResult] so callers can react to the
     * outcome without catching exceptions.
     */
    internal suspend fun connectInternal(
        reconnectDetails: ReconnectDetails? = null,
        options: List<PublishOption>? = null,
    ): SfuConnectionResult {
        logger.i { "[connectInternal] #sfu; #track; reconnect=${reconnectDetails?.strategy}" }
        val request = buildJoinRequest(reconnectDetails, options)
        sfuTracer.trace(
            PeerConnectionTraceKey.JOIN_REQUEST.value,
            safeCallWithDefault(null) {
                request.adapter.toString(request)
            },
        )
        listenToSfuSocket()
        // Only reconnection attempts count as retries; the initial connect leaves the count at 0.
        val retryCount = if (reconnectDetails != null) {
            sfuWsRetryCount.incrementAndGet()
        } else {
            sfuWsRetryCount.get()
        }
        logger.d {
            "[connectInternal] SFU WS connect (retryCount=$retryCount, reconnect=${reconnectDetails?.strategy})"
        }
        sfuConnectionModule.socketConnection.connect(request)
        val connectTimeoutMs = connectInternalSafetyTimeoutMs()
        val sfuSocketState = withTimeoutOrNull(connectTimeoutMs) {
            sfuConnectionModule.socketConnection.state().first {
                it is SfuSocketState.Connected || it is SfuSocketState.Disconnected
            }
        }
        if (sfuSocketState == null) {
            // Safety net: the socket never reached a terminal state (Connected or
            // Disconnected) within the timeout. This happens when the socket layer's own
            // timers fail to fire and it gets stuck in a non-terminal state — e.g. the
            // HTTP→WS upgrade stalls (proxy/captive portal drops packets silently, half-open
            // TCP after a network handoff) so OkHttp never opens or errors the socket, or the
            // WS opens but the SFU never sends the JoinResponse and the join-response wait
            // never completes. Without this branch, `.first { }` would suspend forever.
            val msg =
                "SFU connection timed out waiting for socket state (${connectTimeoutMs}ms)"
            logger.w { "[connectInternal] $msg" }
            sfuTracer.trace("connect-failed", msg)
            // The socket never reached a terminal state, so the connect attempt is still
            // in flight. Tear it down before returning so a late Connected/JoinResponse
            // can't resurface through stateJob and resurrect this abandoned session.
            sfuConnectionModule.socketConnection.disconnect()
            sendCallStats()
            return SfuConnectionResult.Failure(
                error = Exception(msg),
                cause = SfuConnectFailureCause.SocketStateObservationTimeout,
                abortReason = AnalyticsCallAbortReason.REQUEST_TIMEOUT,
            )
        }
        return if (sfuSocketState is SfuSocketState.Connected) {
            hasJoinedSfu.set(true)
            sendConnectionTimeStats(reconnectDetails?.strategy)
            sfuTracer.trace("sfu-connected", sfuName)
            SfuConnectionResult.Success
        } else {
            // Single source of truth: the disconnect state's NetworkError carries the exact
            // code + reason. We surface the derived message + analytics abort reason on the
            // result but do NOT report analytics here — connectInternal also runs during
            // reconnect, and join-error analytics must only be emitted from the join flow.
            val networkError = (sfuSocketState as? SfuSocketState.Disconnected)?.networkErrorOrNull()
            val msg = networkError?.message ?: "SFU socket disconnected"
            logger.w { "[connectInternal] $msg" }
            sfuTracer.trace("connect-failed", msg)
            sendCallStats()
            val cause = if ((sfuSocketState as? SfuSocketState.Disconnected)?.isRecoverable() == true) {
                SfuConnectFailureCause.RecoverableSocketFailure
            } else {
                SfuConnectFailureCause.TerminalSocketFailure
            }
            SfuConnectionResult.Failure(
                error = Exception(msg),
                cause = cause,
                abortReason = networkError?.toAbortReason(),
                reconnectStrategy =
                (sfuSocketState as? SfuSocketState.Disconnected.DisconnectedTemporarily)
                    ?.reconnectStrategy,
            )
        }
    }

    /**
     * Whether [stateJob] reacts to this disconnect by launching a [Call.reconnect].
     * Used by the initial-join flow to decide whether to await the recovery loop
     * instead of failing permanently.
     *
     * MUST mirror the reconnect-triggering branches in [stateJob]; the exhaustive
     * `when` (no `else`) makes a new [SfuSocketState.Disconnected] subtype a compile
     * error here, forcing both sites to stay in sync.
     */
    private fun SfuSocketState.Disconnected.isRecoverable(): Boolean = when (this) {
        is SfuSocketState.Disconnected.DisconnectedTemporarily,
        is SfuSocketState.Disconnected.WebSocketEventLost,
        -> true

        is SfuSocketState.Disconnected.DisconnectedByRequest,
        is SfuSocketState.Disconnected.DisconnectedPermanently,
        is SfuSocketState.Disconnected.NetworkDisconnected,
        is SfuSocketState.Disconnected.Rejoin,
        is SfuSocketState.Disconnected.Stopped,
        -> false
    }

    /**
     * Extracts the [Error.NetworkError] carried by a disconnect state, if any.
     * Only [SfuSocketState.Disconnected.DisconnectedTemporarily] and
     * [SfuSocketState.Disconnected.DisconnectedPermanently] carry one.
     */
    private fun SfuSocketState.Disconnected.networkErrorOrNull(): Error.NetworkError? = when (this) {
        is SfuSocketState.Disconnected.DisconnectedTemporarily -> error
        is SfuSocketState.Disconnected.DisconnectedPermanently -> error
        else -> null
    }

    /**
     * Maps a disconnect [Error.NetworkError] to the analytics abort reason. Both flavours of
     * timeout report [AnalyticsCallAbortReason.REQUEST_TIMEOUT]:
     *  - a missing JoinResponse after the socket opened (tagged [VideoErrorCode.SFU_JOIN_RESPONSE_TIMEOUT]), and
     *  - a transport connect/read timeout: [java.net.SocketTimeoutException], or a bare
     *    [java.io.InterruptedIOException] with message "timeout" (OkHttp connect/call timeout).
     * Everything else is attributed to [AnalyticsCallAbortReason.SFU_ERROR].
     */
    private fun Error.NetworkError.toAbortReason(): AnalyticsCallAbortReason = when {
        serverErrorCode == VideoErrorCode.SFU_JOIN_RESPONSE_TIMEOUT.code ->
            AnalyticsCallAbortReason.REQUEST_TIMEOUT
        cause.isTransportTimeout() -> AnalyticsCallAbortReason.REQUEST_TIMEOUT
        else -> AnalyticsCallAbortReason.SFU_ERROR
    }

    private fun Throwable?.isTransportTimeout(): Boolean = when (this) {
        is SocketTimeoutException -> true
        is InterruptedIOException -> message?.contains("timeout", ignoreCase = true) == true
        else -> false
    }

    private suspend fun buildJoinRequest(
        reconnectDetails: ReconnectDetails?,
        options: List<PublishOption>?,
    ): JoinRequest = JoinRequest(
        subscriber_sdp = throwawaySubscriberSdpAndOptions(),
        publisher_sdp = throwawayPublisherSdpAndOptions(),
        unified_session_id = sessionManager.unifiedSessionId,
        session_id = sessionId,
        token = sfuToken,
        fast_reconnect = false,
        client_details = clientDetails,
        preferred_publish_options = options ?: emptyList(),
        reconnect_details = reconnectDetails,
        capabilities = call.clientCapabilities.values.toList(),
        source = ParticipantSource.PARTICIPANT_SOURCE_WEBRTC_UNSPECIFIED,
    )

    private suspend fun sendConnectionTimeStats(reconnectStrategy: WebsocketReconnectStrategy? = null) {
        if (reconnectStrategy == null) {
            sendCallStats(
                connectionTimeSeconds = sessionManager.connectionTimeSeconds(),
            )
        } else {
            sendCallStats(
                reconnectionTimeSeconds = Pair(
                    sessionManager.reconnectionTimeSeconds(),
                    reconnectStrategy,
                ),
            )
        }
    }

    private fun setSfuConnectionModule(sfuConnectionModule: SfuConnectionModule) {
        // This is used to switch from a current SFU connection to a new migrated SFU connection
        this@RtcSession.sfuConnectionModule = sfuConnectionModule
        listenToSfuSocket()
    }

    internal val mediaScope = CoroutineScope(DispatcherProvider.Default)
    private var cameraStatusJob: Job? = null
    private var microphoneStatusJob: Job? = null
    private var screenShareStatusJob: Job? = null

    private fun listenToMediaChanges() {
        logger.d { "[trackPublishing] listenToMediaChanges" }

        cameraStatusJob?.cancel()
        cameraStatusJob = mediaScope.launch {
            // update the tracks when the camera or microphone status changes
            call.mediaManager.camera.status.collectLatest {
                val canUserSendVideo = call.state.ownCapabilities.value.contains(
                    OwnCapability.SendVideo,
                )

                if (it == DeviceStatus.Enabled) {
                    val resolution = call.mediaManager.camera.resolution.value
                    if (resolution == null) {
                        logger.d { "Camera resolution is null. This will result in an empty video track." }
                    } else {
                        logger.d { "Camera resolution: $resolution" }
                    }
                    if (canUserSendVideo) {
                        val streamId = buildTrackId(TrackType.TRACK_TYPE_VIDEO)

                        val video = publisher.value?.publishStream(
                            streamId,
                            TrackType.TRACK_TYPE_VIDEO,
                            call.mediaManager.camera.resolution.value,
                        ).asPublishedOrNull<org.webrtc.VideoTrack>(TrackType.TRACK_TYPE_VIDEO)
                            ?: return@collectLatest

                        setMuteState(isEnabled = true, TrackType.TRACK_TYPE_VIDEO)
                        setLocalTrack(
                            TrackType.TRACK_TYPE_VIDEO,
                            VideoTrack(
                                streamId = streamId,
                                video = video,
                            ),
                        )
                    } else {
                        logger.d { "[listenToMediaChanges#enableCamera] No capability to send video." }
                    }
                } else {
                    setMuteState(isEnabled = false, TrackType.TRACK_TYPE_VIDEO)
                    publisher.value?.unpublishStream(TrackType.TRACK_TYPE_VIDEO)
                }
            }
        }

        microphoneStatusJob?.cancel()
        microphoneStatusJob = mediaScope.launch {
            call.mediaManager.microphone.status.collectLatest {
                if (it == DeviceStatus.Enabled) {
                    createAndPublishAudioTrack()
                } else {
                    setMuteState(isEnabled = false, TrackType.TRACK_TYPE_AUDIO)
                    publisher.value?.unpublishStream(TrackType.TRACK_TYPE_AUDIO)
                }
            }
        }

        screenShareStatusJob?.cancel()
        screenShareStatusJob = mediaScope.launch {
            call.mediaManager.screenShare.status.collectLatest {
                val canUserShareScreen = call.state.ownCapabilities.value.contains(
                    OwnCapability.Screenshare,
                )

                if (it == DeviceStatus.Enabled) {
                    if (canUserShareScreen) {
                        val streamId = buildTrackId(TrackType.TRACK_TYPE_SCREEN_SHARE)
                        val video = publisher.value?.publishStream(
                            streamId,
                            TrackType.TRACK_TYPE_SCREEN_SHARE,
                        ).asPublishedOrNull<org.webrtc.VideoTrack>(
                            TrackType.TRACK_TYPE_SCREEN_SHARE,
                        ) ?: return@collectLatest

                        setMuteState(true, TrackType.TRACK_TYPE_SCREEN_SHARE)
                        setLocalTrack(
                            TrackType.TRACK_TYPE_SCREEN_SHARE,
                            VideoTrack(
                                streamId = streamId,
                                video = video,
                            ),
                        )
                    }
                } else {
                    setMuteState(false, TrackType.TRACK_TYPE_SCREEN_SHARE)
                    publisher.value?.unpublishStream(TrackType.TRACK_TYPE_SCREEN_SHARE)
                }
            }
        }
    }

    private suspend fun connectRtc() {
        logger.d { "[connectRtc] #sfu; #track; no args" }
        hasJoinedSfu.set(true)
        resumeMuteSync()
        // step 6 - onNegotiationNeeded will trigger and complete the setup using SetPublisherRequest
        publisher.value?.let {
            listenToMediaChanges()
        }
        // subscribe to the tracks of other participants
        setVideoSubscriptions(true)
        return
    }

    public open fun setScreenShareTrack() {
        setLocalTrack(
            TrackType.TRACK_TYPE_SCREEN_SHARE,
            VideoTrack(
                streamId = buildTrackId(TrackType.TRACK_TYPE_SCREEN_SHARE),
                video = call.mediaManager.screenShareTrack,
            ),
        )
    }

    /**
     * Responds to TrackPublishedEvent event
     * @see TrackPublishedEvent
     * @see TrackUnpublishedEvent
     *
     * It gets the participant and updates the tracks
     *
     * Track look is done by sessionId & type
     */
    internal fun updatePublishState(
        userId: String,
        sessionId: String,
        trackType: TrackType,
        videoEnabled: Boolean,
        audioEnabled: Boolean,
        paused: Boolean,
    ) {
        logger.d {
            "[updateMuteState] #sfu; userId: $userId, sessionId: $sessionId, videoEnabled: $videoEnabled, audioEnabled: $audioEnabled"
        }
        val track = getTrack(sessionId, trackType)
        val participant = call.state.getParticipantBySessionId(sessionId)
        if (participant != null && participant.videoPaused.value != paused) {
            participant._videoPaused.value = paused
        }
        track?.enableVideo(videoEnabled)
        if (audioEnabled) {
            track?.asAudioTrack()?.let { audioTrack ->
                sessionManager.incomingAudioPreference.applyFor(sessionId) { isEnabled ->
                    audioTrack.enableAudio(isEnabled)
                }
            }
        } else {
            track?.enableAudio(false)
        }
    }

    private val atomicCleanup = AtomicUnitCall()

    fun cleanup() = atomicCleanup {
        logger.i { "[cleanup] #sfu; #track; no args" }

        if (::sfuConnectionModule.isInitialized) {
            coroutineScope.launch {
                serialProcessor.submit("cleanupSfuConnections") {
                    sfuConnectionModule.socketConnection.disconnect()
                    sfuConnectionMigrationModule?.socketConnection?.disconnect()
                    Unit
                }
            }
        }
        sfuConnectionMigrationModule = null

        // The renderer holds these Java wrappers. PeerConnection.dispose frees the native track
        // through a different wrapper, so removeSink then crashes. Dispose the wrappers the UI
        // holds first: removeSink sees a zero pointer and returns.
        disposeRetainedMediaTracks()
        subscriber.value?.clear()

        safeCall {
            subscriber.value?.close()
            publisher.value?.close(true)
        }
        safeCall { subscriber.value?.disposeConnection() }
        safeCall { publisher.value?.disposeConnection() }

        subscriber.value = null
        publisher.value = null

        coroutineScope.launch {
            withContext(Dispatchers.Main) {
                if (lifecycleObserver != null) {
                    safeCall {
                        lifecycle.removeObserver(lifecycleObserver!!)
                    }
                    lifecycleObserver = null
                }
            }
        }

        mediaScope.cancel()
        hasJoinedSfu.set(false)
        muteSyncEnabled.set(false)
        muteStateSyncJobs.cancelAll()

        // cleanup all non-local tracks
        supervisorJob.cancel()

        // Note: Executor cleanup is handled by Call cleanup
    }

    private fun hasPublishCapability(): Boolean {
        val capabilities = call.state.ownCapabilities.value
        return capabilities.any {
            it == OwnCapability.SendAudio ||
                it == OwnCapability.SendVideo ||
                it == OwnCapability.Screenshare
        }
    }

    internal val muteState = MutableStateFlow(
        mapOf(
            TrackType.TRACK_TYPE_AUDIO to false,
            TrackType.TRACK_TYPE_VIDEO to false,
            TrackType.TRACK_TYPE_SCREEN_SHARE to false,
        ),
    )

    /**
     * Informs the SFU that you're publishing a given track (publishing vs muted)
     * - when switching SFU we should repeat this info
     * - http calls failing here breaks the call. it should retry as long as the
     * -- error isn't permanent, SFU didn't change, the mute/publish state didn't change
     * -- we cap at 30 retries to prevent endless loops
     *
     * Only the mute state of [trackType] is sent. We must NOT send the mute states of the
     * other tracks here: re-asserting an unchanged track (e.g. video muted=false while only the
     * mic is being muted) makes the SFU re-emit a redundant TrackPublishedEvent for that track,
     * which carries a potentially stale published_tracks snapshot and desyncs the renderer. This
     * matches the web SDK, which only signals the track(s) that actually changed. On SFU
     * (re)connect/migration each enabled track is re-signalled individually via
     * [listenToMediaChanges], so the full state is still restored.
     *
     * Sync jobs are keyed by [trackType]. Cancelling a shared job used to drop an in-flight
     * audio unmute when video (or screen-share) published a moment later — reconnect restarts
     * [listenToMediaChanges] and fires those collectors together.
     *
     * The local mute map is updated with [MutableStateFlow.update] so concurrent collectors
     * cannot lose another track's bit via a stale read–copy–write.
     *
     * During reconnect/migration, [cancelActiveWork] pauses SFU sync so collectors can keep
     * recording the latest desired bits without posting to a stale connection. [resumeMuteSync]
     * re-opens the gate from [connectRtc] once the active SFU is ready; it does not replay the
     * skipped tracks itself, because [listenToMediaChanges] restarts in the same call and its
     * collectLatest replay re-signals every track anyway.
     */
    private fun setMuteState(isEnabled: Boolean, trackType: TrackType) {
        logger.d { "[setPublishState] #sfu; $trackType isEnabled: $isEnabled" }

        muteState.update { it + (trackType to isEnabled) }
        syncMuteStateToSfu(trackType, isEnabled)
    }

    private fun syncMuteStateToSfu(trackType: TrackType, isEnabled: Boolean) {
        if (!muteSyncEnabled.get()) {
            logger.d {
                "[syncMuteStateToSfu] skipped, SFU not ready; $trackType isEnabled: $isEnabled"
            }
            return
        }

        val currentSfu = sfuUrl
        // Coalesce retries for this track only. Other tracks keep their in-flight RPCs.
        muteStateSyncJobs.launch(coroutineScope, trackType) {
            if (!muteSyncEnabled.get()) return@launch
            flow {
                val request = UpdateMuteStatesRequest(
                    session_id = sessionId,
                    mute_states = listOf(
                        TrackMuteState(track_type = trackType, muted = !isEnabled),
                    ),
                )
                val response = updateMuteState(request).getOrThrow()
                response.error?.let {
                    error("Mute state update failed: ${it.message}")
                }
                emit(response)
            }.flowOn(DispatcherProvider.IO).retryWhen { cause, attempt ->
                if (cause is SessionFatalException) return@retryWhen false
                if (!muteSyncEnabled.get()) return@retryWhen false
                val sameValue = muteState.value[trackType] == isEnabled
                val sameSfu = currentSfu == sfuUrl
                val isPermanent = isPermanentError(cause)
                val willRetry = !isPermanent && sameValue && sameSfu && attempt < 30
                val delayInMs = if (attempt <= 1) 100L else if (attempt <= 3) 300L else 2500L
                logger.w {
                    "updating mute state failed with error $cause, retry attempt: $attempt. will retry $willRetry in $delayInMs ms"
                }
                delay(delayInMs)
                willRetry
            }.collect()
        }
    }

    /**
     * Re-opens the SFU mute sync gate closed by [cancelActiveWork].
     *
     * Deliberately does not replay the tracks that were skipped while paused. [connectRtc]
     * restarts [listenToMediaChanges] immediately after this, and its collectLatest replay
     * re-signals camera, microphone and screen-share from their current state. Flushing here
     * as well produced a second RPC for the same track that the replay then cancelled
     * (`IOException: Canceled`), which is what this gate exists to avoid.
     */
    private fun resumeMuteSync() {
        if (!muteSyncEnabled.compareAndSet(false, true)) return
        logger.d { "[resumeMuteSync] SFU ready, mute sync re-enabled" }
    }

    private fun isPermanentError(cause: Throwable): Boolean {
        return false
    }

    @VisibleForTesting
    internal fun createSubscriber(): Subscriber {
        logger.i { "[createSubscriber] #sfu; no args" }
        val peerConnection = call.peerConnectionFactory.makeSubscriber(
            coroutineScope = rtcSessionScope,
            configuration = connectionConfiguration,
            sfuClient = sfuConnectionModule.api,
            sessionId = sessionId,
            enableStereo = clientImpl.enableStereoForSubscriber,
            tracer = subscriberTracer,
            sfuConnectionModule = sfuConnectionModule,
            rejoin = {
                // Empty, handled differently
            },
            fastReconnect = {
                // Empty, handled differently
            },
            onIceCandidateRequest = ::sendIceCandidate,
            e2eeManager = call.e2eeManager,
            userIdForSession = { call.state.getParticipantBySessionId(it)?.userId?.value },
            incomingAudioPreference = sessionManager.incomingAudioPreference,
        )
        return peerConnection
    }

    private suspend fun getDummySdp(dummyPeerConnection: StreamPeerConnection): String {
        val offerResult = dummyPeerConnection.createOffer()
        return if (offerResult !is Success) {
            ""
        } else {
            offerResult.value.description
        }
    }

    private suspend fun throwawayPublisherSdpAndOptions(): String {
        val sdp =
            createDummyPeerConnection(RtpTransceiverDirection.SEND_ONLY)?.let { dummyPublisher ->
                val sdp = getDummySdp(dummyPublisher)
                cleanDummyPeerConnection(dummyPublisher)
                sdp
            } ?: ""
        logger.d { "[throwawayPublisherSdpAndOptions] #sfu; sdp: \n$sdp" }
        return sdp
    }

    private suspend fun throwawaySubscriberSdpAndOptions(): String {
        return createDummyPeerConnection(RtpTransceiverDirection.RECV_ONLY)?.let { dummySubscriber ->
            val sdp = getDummySdp(dummySubscriber)
            cleanDummyPeerConnection(dummySubscriber)
            sdp
        } ?: ""
    }

    private fun createDummyPeerConnection(direction: RtpTransceiverDirection): StreamPeerConnection? {
        if (direction != RtpTransceiverDirection.SEND_ONLY && direction != RtpTransceiverDirection.RECV_ONLY) {
            return null
        }

        val addTempTransceivers = { spc: StreamPeerConnection ->
            val init = spc.buildVideoTransceiverInit(emptyList(), false)
            spc.connection.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO)
            spc.connection.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
        }

        return call.peerConnectionFactory.makePeerConnection(
            configuration = PeerConnection.RTCConfiguration(emptyList()),
            type = if (direction == RtpTransceiverDirection.SEND_ONLY) {
                StreamPeerType.PUBLISHER
            } else {
                StreamPeerType.SUBSCRIBER
            },
            mediaConstraints = defaultConstraints,
            debugText = "DummyPeerConnection",
        ).apply {
            addTempTransceivers(this)
        }
    }

    private fun cleanDummyPeerConnection(dummyPeerConnection: StreamPeerConnection?) {
        dummyPeerConnection?.connection?.transceivers?.forEach {
            it.stop()
        }
        dummyPeerConnection?.close()
        // close() leaves the native PeerConnection alive. Dispose it while the factory still exists.
        dummyPeerConnection?.disposeConnection()
    }

    /**
     * Disposes the [org.webrtc.MediaStreamTrack] instances stored on participants and the
     * subscriber. Each one is a different Java wrapper from the sender or receiver track, and
     * [org.webrtc.PeerConnection.dispose] does not clear these pointers.
     */
    private fun disposeRetainedMediaTracks() {
        val seen = Collections.newSetFromMap(IdentityHashMap<MediaStreamTrack, Boolean>())
        fun dispose(track: MediaTrack?) {
            val native = when (track) {
                is VideoTrack -> track.video
                is AudioTrack -> track.audio
                else -> return
            }
            if (!seen.add(native)) return
            safeCall { native.dispose() }
        }

        subscriber.value?.tracks?.values?.forEach { byType ->
            byType.values.forEach(::dispose)
        }
        call.state.participants.value.forEach { participant ->
            dispose(participant.videoTrack.value)
            dispose(participant.audioTrack.value)
            dispose(participant.screenSharingTrack.value)
            participant.setVideoTrack(null)
            participant._audioTrack.value = null
            participant._screenSharingTrack.value = null
        }
        if (orphanedTracks.isNotEmpty()) {
            logger.w {
                "[cleanup] #orphaned-track; Disposing ${orphanedTracks.size} orphaned tracks " +
                    "that were never reconciled"
            }
            orphanedTracks.values.forEach { dispose(it.track) }
            orphanedTracks.clear()
        }
    }

    @VisibleForTesting
    internal fun createPublisher(publishOptions: List<PublishOption>): Publisher {
        return call.peerConnectionFactory.makePublisher(
            sessionId = sessionId,
            sfuClient = sfuConnectionModule.api,
            mediaManager = call.mediaManager,
            configuration = connectionConfiguration,
            publishOptions = publishOptions,
            coroutineScope = rtcSessionScope,
            mediaConstraints = defaultConstraints,
            onNegotiationNeeded = { _, _ -> },
            tracer = publisherTracer,
            onIceCandidate = ::sendIceCandidate,
            rejoin = {
                logger.d { "[createPublisher] rejoin attempt, connection state: ${call.state.connection.value}" }
                if (call.state.connection.value !is RealtimeConnection.Reconnecting) {
                    call.scope.launch {
                        serialProcessor.submit("publisherRejoin") {
                            logger.d {
                                "[createPublisher] rejoin attempt EXECUTE, connection state: ${call.state.connection.value} "
                            } // TODO Rahul, sometimes the code will come here right in the first attempt to call
                            call.rejoin("Publisher#ERROR_CODE_REQUEST_VALIDATION_FAILED")
                        }
                    }
                }
            },
            fastReconnect = {
                // Empty on purpose
            },
            isHifiAudioEnabled = call.state.settings.value?.audio?.hifiAudioEnabled ?: false,
            e2eeManager = call.e2eeManager,
        )
    }

    private fun buildTrackId(trackTypeVideo: TrackType): String {
        // track prefix is only available after the join response
        val trackType = trackTypeVideo.value
        val trackPrefix = call.state.me.value?.trackLookupPrefix
        val old = "$trackPrefix:$trackType:${(Math.random() * 100).toInt()}"
        return old // UUID.randomUUID().toString()
    }

    /**
     * Tells the SFU which video tracks we want to subscribe to
     * - it sends the resolutions we're displaying the video at so the SFU can decide which track to send
     * - when switching SFU we should repeat this info
     * - http calls failing here breaks the call. (since you won't receive the video)
     * - we should retry continuously until it works and after it continues to fail, raise an error that shuts down the call
     * - we retry when:
     * -- error isn't permanent, SFU didn't change, the mute/publish state didn't change
     * -- we cap at 30 retries to prevent endless loops
     */
    internal fun setVideoSubscriptions(useDefaults: Boolean = false) {
        if (!hasJoinedSfu.get()) {
            logger.d {
                "[setVideoSubscriptions] skipped, SFU join not yet accepted; useDefaults: $useDefaults"
            }
            return
        }
        val participants = call.state.participants.value
        val remoteParticipants = call.state.remoteParticipants.value
        coroutineScope.launch {
            serialProcessor.submit("setVideoSubscriptions") {
                if (!hasJoinedSfu.get()) return@submit
                subscriber.value?.setVideoSubscriptions(
                    trackOverridesHandler,
                    participants,
                    remoteParticipants,
                    useDefaults,
                )
                Unit
            }
        }
        logger.d { "[setVideoSubscriptions] #sfu; #track; useDefaults: $useDefaults" }
    }

    public open fun handleEvent(event: VideoEvent) {
        logger.i { "[rtc handleEvent] #sfu; event: $event" }
        if (event is SfuDataEvent) {
            coroutineScope.launch {
                serialProcessor.submit("handleSfuDataEvent: ${event.getEventType()}") {
                    if (event is SubscriberOfferEvent) {
                        logger.v { "[onRtcEvent] event: SubscriberOfferEvent" }
                    } else {
                        logger.v { "[onRtcEvent] event: $event" }
                    }

                    when (event) {
                        is JoinCallResponseEvent -> {
                            val participantStates = event.callState.participants.map {
                                call.state.getOrCreateParticipant(it)
                            }
                            call.state.replaceParticipants(participantStates)

                            // Reconcile orphaned tracks for all participants
                            participantStates.forEach { participant ->
                                reconcileOrphanedTracks(participant.sessionId)
                            }

                            sfuConnectionModule.socketConnection.whenConnected {
                                logger.d { "JoinCallResponseEvent sfuConnectionModule.socketConnection.whenConnected" }
                                if (publisher.value == null && hasPublishCapability()) {
                                    publisher.value = createPublisher(event.publishOptions)
                                }
                                connectRtc()
                                processPendingSubscriberEvents()
                                publisher.value?.let {
                                    processPendingPublisherEvents()
                                }
                            }
                        }

                        is ChangePublishOptionsEvent -> {
                            logger.v {
                                "[changePublishOptions] ChangePublishOptionsEvent: $event, publisher: ${publisher.value}"
                            }
                            publisher.value?.syncPublishOptions(
                                call.mediaManager.camera.resolution.value,
                                event.change.publish_options,
                            ) ?: let {
                                publisherPendingEvents.add(event)
                            }
                        }

                        is SubscriberOfferEvent -> handleSubscriberOffer(event)
                        // this dynascale event tells the SDK to change the quality of the video it's uploading
                        is ChangePublishQualityEvent -> {
                            event.changePublishQuality.video_senders.forEach {
                                publisher.value?.changePublishQuality(it)
                            }
                        }

                        is TrackPublishedEvent -> {
                            // In large calls, TrackPublishedEvent may include participant info
                            // instead of sending separate ParticipantJoinedEvent
                            if (event.participant != null) {
                                logger.i {
                                    "[TrackPublishedEvent] #orphaned-track; Participant info included, " +
                                        "creating/updating participant for sessionId=${event.sessionId}"
                                }
                                val participantState = call.state.getOrCreateParticipant(
                                    event.participant,
                                )
                                // Reconcile any orphaned tracks that arrived before this event
                                reconcileOrphanedTracks(event.sessionId)
                            }

                            updatePublishState(
                                userId = event.userId,
                                sessionId = event.sessionId,
                                trackType = event.trackType,
                                videoEnabled = true,
                                audioEnabled = true,
                                paused = false,
                            )

                            if (event.trackType == TrackType.TRACK_TYPE_AUDIO) {
                                if (event.sessionId == sessionId) {
                                    val isMicDisabled = !call.mediaManager.microphone.isEnabled.value
                                    if (isMicDisabled) {
                                        setMuteState(isEnabled = false, event.trackType)
                                        publisher.value?.unpublishStream(event.trackType)
                                    }
                                }
                            }

                            // Reconcile orphaned tracks for this participant
                            // The track might have arrived before the participant was created
                            reconcileOrphanedTracks(event.sessionId)
                        }

                        is InboundStateNotificationEvent -> {
                            event.inboundVideoStates.forEach { publishState ->
                                updatePublishState(
                                    userId = publishState.userId,
                                    sessionId = publishState.sessionId,
                                    trackType = publishState.trackType,
                                    videoEnabled = true,
                                    audioEnabled = true,
                                    paused = publishState.paused,
                                )
                            }
                        }

                        is TrackUnpublishedEvent -> {
                            updatePublishState(
                                userId = event.userId,
                                sessionId = event.sessionId,
                                trackType = event.trackType,
                                videoEnabled = false,
                                audioEnabled = false,
                                paused = false,
                            )
                        }

                        is ParticipantJoinedEvent -> {
                            // Reconcile orphaned tracks for the participant that just joined
                            // CallState will create the participant, then we attach any orphaned tracks
                            reconcileOrphanedTracks(event.participant.session_id)
                            // the UI layer will automatically trigger updateParticipantsSubscriptions
                        }

                        is ParticipantLeftEvent -> {
                            subscriber.value?.participantLeft(event.participant)
                            if (hasJoinedSfu.get()) {
                                subscriber.value?.setVideoSubscriptions(
                                    trackOverridesHandler,
                                    call.state.participants.value,
                                    call.state.remoteParticipants.value,
                                )
                            }
                        }

                        is ICETrickleEvent -> {
                            handleIceTrickle(event)
                        }

                        is ICERestartEvent -> {
                            val peerType = event.peerType
                            when (peerType) {
                                PeerType.PEER_TYPE_PUBLISHER_UNSPECIFIED -> {
                                    publisher.value?.restartIce("ICERestartEvent, peerType: PeerType.PEER_TYPE_PUBLISHER_UNSPECIFIED")
                                        ?: let {
                                            publisherPendingEvents.add(event)
                                        }
                                }

                                PeerType.PEER_TYPE_SUBSCRIBER -> {
                                    requestSubscriberIceRestart()
                                }
                            }
                        }

                        else -> {
                            logger.d { "[onRtcEvent] skipped event: $event" }
                        }
                    }
                    Unit
                }
            }
        }
    }

    private val publisherPendingEventsMutex = Mutex(false)
    private val subscriberPendingEventsMutex = Mutex(false)
    private suspend fun RtcSession.processPendingPublisherEvents() =
        publisherPendingEventsMutex.withLock {
            logger.v {
                "[processPendingPublisherEvents] #sfu; #track; publisherPendingEvents: $publisherPendingEvents"
            }
            for (pendingEvent in publisherPendingEvents) {
                when (pendingEvent) {
                    is ICETrickleEvent -> {
                        handleIceTrickle(pendingEvent)
                    }

                    is ICERestartEvent -> {
                        publisher.value?.restartIce("ICERestartEvent")
                    }

                    is ChangePublishOptionsEvent -> {
                        publisher.value?.syncPublishOptions(
                            call.mediaManager.camera.resolution.value,
                            pendingEvent.change.publish_options,
                        )
                    }

                    else -> {
                        logger.w { "Unknown event type: $pendingEvent" }
                    }
                }
            }
            publisherPendingEvents.clear()
        }

    private suspend fun RtcSession.processPendingSubscriberEvents() =
        subscriberPendingEventsMutex.withLock {
            logger.v {
                "[processPendingSubscriberEvents] #sfu; #track; subscriberPendingEvents: $subscriberPendingEvents"
            }
            for (pendingEvent in subscriberPendingEvents) {
                when (pendingEvent) {
                    is ICETrickleEvent -> {
                        handleIceTrickle(pendingEvent)
                    }

                    is ICERestartEvent -> {
                        requestSubscriberIceRestart()
                    }

                    is SubscriberOfferEvent -> {
                        handleSubscriberOffer(pendingEvent)
                    }

                    else -> {
                        logger.w { "Unknown event type: $pendingEvent" }
                    }
                }
            }
            subscriberPendingEvents.clear()
        }

    internal val publisherPendingEvents = Collections.synchronizedList(mutableListOf<VideoEvent>())
    internal val subscriberPendingEvents = Collections.synchronizedList(mutableListOf<VideoEvent>())
    internal val iceTricklePendingEvents: MutableList<Pair<IceCandidate, StreamPeerType>> =
        Collections.synchronizedList(mutableListOf<Pair<IceCandidate, StreamPeerType>>())

    /**
     Section, basic webrtc calls
     */

    /**
     * Whenever onIceCandidateRequest is called we send the ice candidate
     */
    private fun sendIceCandidate(candidate: IceCandidate, peerType: StreamPeerType) {
        if (_sfuSfuSocketState.value is SfuSocketState.Connected) {
            coroutineScope.launch {
                serialProcessor.submit("sendIceCandidate") {
                    logger.d { "[sendIceCandidate] #sfu; #${peerType.stringify()}; candidate: $candidate" }
                    val iceTrickle = ICETrickle(
                        peer_type = peerType.toPeerType(),
                        ice_candidate = Json.encodeToString(candidate),
                        session_id = sessionId,
                    )
                    logger.v { "[sendIceCandidate] #sfu; #${peerType.stringify()}; iceTrickle: $iceTrickle" }
                    val result = sendIceCandidate(iceTrickle)
                    logger.v { "[sendIceCandidate] #sfu; #${peerType.stringify()}; completed: $result" }
                }
            }
        } else {
            iceTricklePendingEvents.add(candidate to peerType)
        }
    }

    @VisibleForTesting
    /**
     * Triggered whenever we receive new ice candidate from the SFU
     */
    public open suspend fun handleIceTrickle(event: ICETrickleEvent) {
        if (event.peerType == PeerType.PEER_TYPE_PUBLISHER_UNSPECIFIED && publisher.value == null && sfuConnectionModule.socketConnection.state().value is SfuSocketState.Connected) {
            logger.v {
                "[handleIceTrickle] #sfu; #${event.peerType.stringify()}; publisher is null, adding to pending"
            }
            publisherPendingEvents.add(event)
            return
        }

        if (event.peerType == PeerType.PEER_TYPE_SUBSCRIBER && subscriber.value == null && sfuConnectionModule.socketConnection.state().value is SfuSocketState.Connected) {
            logger.v {
                "[handleIceTrickle] #sfu; #${event.peerType.stringify()}; subscriber is null, adding to pending"
            }
            subscriberPendingEvents.add(event)
            return
        }
        logger.d {
            "[handleIceTrickle] #sfu; #${event.peerType.stringify()}; candidate: ${event.candidate}"
        }
        val iceCandidate: IceCandidate = Json.decodeFromString(event.candidate)
        val result = if (event.peerType == PeerType.PEER_TYPE_PUBLISHER_UNSPECIFIED) {
            publisher.value?.handleNewIceCandidate(iceCandidate)
        } else {
            subscriber.value?.handleNewIceCandidate(iceCandidate)
        }
        logger.v { "[handleTrickle] #sfu; #${event.peerType.stringify()}; result: $result" }
    }

    internal val subscriberSdpAnswer = MutableStateFlow<SessionDescription?>(null)

    @VisibleForTesting
    /**
     * This is called when the SFU sends us an offer
     * - Sets the remote description
     * - Creates an answer
     * - Sets the local description
     * - Sends the answer back to the SFU
     */
    public open suspend fun handleSubscriberOffer(offerEvent: SubscriberOfferEvent) {
        logger.d { "[handleSubscriberOffer] #sfu; #subscriber; event: $offerEvent" }
        if (subscriber.value == null) {
            subscriberPendingEvents.add(offerEvent)
            return
        }
        subscriber.value?.negotiate(offerEvent.sdp)
    }

    internal fun getPublisherTracksForReconnect(): List<TrackInfo> {
        return publisher.value?.getAnnouncedTracksForReconnect() ?: emptyList()
    }

    /**
     * @return [StateFlow] that holds [RtcStatsReport] that the publisher exposes.
     */
    public open suspend fun getPublisherStats(): RtcStatsReport? {
        return publisher.value?.getStats()
    }

    /**
     * @return [StateFlow] that holds [RTCStatsReport] that the subscriber exposes.
     */
    public open suspend fun getSubscriberStats(): RtcStatsReport? {
        return subscriber.value?.getStats()
    }

    private fun List<Array<Any?>>.toJson(): String {
        val outer = JSONArray()
        for (inner in this) {
            outer.put(JSONArray(inner)) // wraps each Array into its own JSONArray
        }
        return outer.toString() // compact JSON → use .toString(2) for pretty
    }

    internal suspend fun sendCallStats(
        connectionTimeSeconds: Float? = null,
        reconnectionTimeSeconds: Pair<Float, WebsocketReconnectStrategy>? = null,
    ) {
        if (!hasJoinedSfu.get()) {
            logger.d { "[sendCallStats] skipped, SFU join not yet accepted" }
            return
        }
        val result = safeApiCall {
            val androidThermalState =
                safeCallWithDefault(AndroidThermalState.ANDROID_THERMAL_STATE_UNSPECIFIED) {
                    val thermalState = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        powerManager?.currentThermalStatus
                    } else {
                        AndroidThermalState.ANDROID_THERMAL_STATE_UNSPECIFIED
                    }
                    logger.d { "[sendCallStats] #thermals state: $thermalState" }
                    when (thermalState) {
                        THERMAL_STATUS_NONE -> AndroidThermalState.ANDROID_THERMAL_STATE_NONE
                        THERMAL_STATUS_LIGHT -> AndroidThermalState.ANDROID_THERMAL_STATE_LIGHT
                        THERMAL_STATUS_MODERATE -> AndroidThermalState.ANDROID_THERMAL_STATE_MODERATE
                        THERMAL_STATUS_SEVERE -> AndroidThermalState.ANDROID_THERMAL_STATE_SEVERE
                        THERMAL_STATUS_CRITICAL -> AndroidThermalState.ANDROID_THERMAL_STATE_CRITICAL
                        THERMAL_STATUS_EMERGENCY -> AndroidThermalState.ANDROID_THERMAL_STATE_EMERGENCY
                        THERMAL_STATUS_SHUTDOWN -> AndroidThermalState.ANDROID_THERMAL_STATE_SHUTDOWN
                        else -> AndroidThermalState.ANDROID_THERMAL_STATE_UNSPECIFIED
                    }
                }
            val powerSaving = safeCallWithDefault(false) {
                val powerSaveMode = powerManager?.isPowerSaveMode
                logger.d { "[sendCallStats] #powerSaveMode state: $powerSaveMode" }
                powerSaveMode ?: false
            }

            val publisherRtcStats = publisher.value?.stats()
            val subscriberRtcStats = subscriber.value?.stats()
            publisherTracer.trace("getstats", publisherRtcStats?.delta)
            subscriberTracer.trace("getstats", subscriberRtcStats?.delta)

            val tracerSlices = mutableListOf<TraceSlice>()

            val rtcStats = tracerManager.tracers().flatMap { tracer ->
                val slice = tracer.take()
                tracerSlices.add(slice)
                slice.snapshot.map { it.serialize() }
            }.toMutableList().toJson()

            logger.d { "[sendCallStats] #sfu; #track; rtc_stats: $rtcStats" }

            val sendStatsRequest = SendStatsRequest(
                session_id = sessionId,
                sdk = "stream-android",
                unified_session_id = sessionManager.unifiedSessionId,
                sdk_version = BuildConfig.STREAM_VIDEO_VERSION,
                webrtc_version = BuildConfig.STREAM_WEBRTC_VERSION,
                rtc_stats = rtcStats,

                encode_stats = publisherRtcStats?.performanceStats ?: emptyList(),
                decode_stats = subscriberRtcStats?.performanceStats ?: emptyList(),
                android = AndroidState(
                    thermal_state = androidThermalState,
                    is_power_saver_mode = powerSaving,
                ),
                telemetry = safeCallWithDefault(null) {
                    if (connectionTimeSeconds != null) {
                        Telemetry(
                            connection_time_seconds = connectionTimeSeconds.toFloat(),
                        )
                    } else if (reconnectionTimeSeconds != null) {
                        Telemetry(
                            reconnection = Reconnection(
                                time_seconds = reconnectionTimeSeconds.first.toFloat(),
                                strategy = reconnectionTimeSeconds.second,
                            ),
                        )
                    } else {
                        null
                    }
                },
            )
            logger.d { "[sendCallStats] #sfu; #track; request: $rtcStats" }
            try {
                sfuConnectionModule.api.sendStats(
                    sendStatsRequest = sendStatsRequest,
                )
            } catch (e: Exception) {
                sfuTracer.trace("send-stats-failed", "${e.message}")
                tracerSlices.forEach { slice -> slice.rollback() }
            }
        }

        logger.d {
            "sendStats: " + when (result) {
                is Success -> "Success. Response: ${result.value}. Telemetry: connectionTimeSeconds: $connectionTimeSeconds, reconnectionTimeSeconds: ${reconnectionTimeSeconds?.first}, strategy: ${reconnectionTimeSeconds?.second}"
                is Failure -> "Failure. Reason: ${result.value.message}"
            }
        }
    }

    /***
     * Section, API endpoints
     */

    // send whenever we have a new ice candidate
    private suspend fun sendIceCandidate(request: ICETrickle): Result<ICETrickleResponse> =
        safeApiCall { sfuConnectionModule.api.iceTrickle(request) }

    // share what size and which participants we're looking at
    internal suspend fun updateSubscriptions(
        request: UpdateSubscriptionsRequest,
    ): Result<UpdateSubscriptionsResponse> = safeApiCall {
        logger.v { "[updateSubscriptions] #sfu; #track; request $request" }
        sfuConnectionModule.api.updateSubscriptions(request)
    }

    // share what size and which participants we're looking at
    public open suspend fun requestSubscriberIceRestart(): Result<ICERestartResponse> =
        subscriber.value?.restartIce() ?: Failure(
            Error.ThrowableError(
                "Subscriber is null",
                Exception("Subscriber is null"),
            ),
        )

    public open suspend fun requestPublisherIceRestart(): Result<ICERestartResponse> = safeApiCall {
        val request = ICERestartRequest(
            session_id = sessionId,
            peer_type = PeerType.PEER_TYPE_PUBLISHER_UNSPECIFIED,
        )
        sfuConnectionModule.api.iceRestart(request)
    }

    private suspend fun updateMuteState(request: UpdateMuteStatesRequest): Result<UpdateMuteStatesResponse> =
        safeApiCall { sfuConnectionModule.api.updateMuteStates(request) }

    // tell the SFU that local noise cancellation started
    internal suspend fun startNoiseCancellation(): Result<StartNoiseCancellationResponse> =
        safeApiCall {
            sfuConnectionModule.api.startNoiseCancellation(
                StartNoiseCancellationRequest(session_id = sessionId),
            )
        }

    // tell the SFU that local noise cancellation stopped
    internal suspend fun stopNoiseCancellation(): Result<StopNoiseCancellationResponse> =
        safeApiCall {
            sfuConnectionModule.api.stopNoiseCancellation(
                StopNoiseCancellationRequest(session_id = sessionId),
            )
        }

    // sets display track visibility
    @Synchronized
    public open fun updateTrackDimensions(
        sessionId: String,
        trackType: TrackType,
        visible: Boolean,
        dimensions: VideoDimension = Subscriber.defaultVideoDimension,
        viewportId: String = sessionId,
    ) {
        logger.v {
            "[updateTrackDimensions] #track; #sfu; sessionId: $sessionId, trackType: $trackType, visible: $visible, dimensions: $dimensions"
        }
        subscriber.value?.setTrackDimension(viewportId, sessionId, trackType, visible, dimensions)
        if (!hasJoinedSfu.get()) {
            logger.d {
                "[updateTrackDimensions] recorded locally; skipping SFU subscription update before join acceptance"
            }
            return
        }
        coroutineScope.launch {
            serialProcessor.submit("updateTrackDimensions") {
                if (!hasJoinedSfu.get()) return@submit
                if (sessionId != sessionManager.sessionId) {
                    // dimension updated for another participant
                    subscriber.value?.setVideoSubscriptions(
                        trackOverridesHandler,
                        call.state.participants.value,
                        call.state.remoteParticipants.value,
                    )
                }
                Unit
            }
        }
    }

    internal fun currentSfuInfo(): Triple<String, List<TrackSubscriptionDetails>, List<TrackInfo>> {
        val previousSessionId = sessionId
        val currentSubscriptions = subscriber.value?.subscriptions() ?: emptyList()
        val publisherTracks = getPublisherTracksForReconnect()
        return Triple(previousSessionId, currentSubscriptions, publisherTracks)
    }

    internal suspend fun fastReconnect(reconnectDetails: ReconnectDetails?): FastReconnectResult {
        logger.d { "[fastReconnect] Starting fast reconnect." }
        sfuTracer.trace("fastReconnect", reconnectDetails.toString())
        val (_, _, publisherTracks) = currentSfuInfo()
        logger.d { "[fastReconnect] Published tracks: $publisherTracks" }

        val connectResult = connectInternal(
            reconnectDetails,
            publisher.value?.currentOptions(),
        )
        if (connectResult is SfuConnectionResult.Failure) {
            return FastReconnectResult.Failed(connectResult.error, connectResult.reconnectStrategy)
        }
        hasJoinedSfu.set(true)

        val peerConnectionClosed =
            subscriber.value?.isClosed() == true || publisher.value?.isClosed() == true
        if (peerConnectionClosed) {
            logger.w { "[fastReconnect] Peer connection is closed — cannot recover, escalating to rejoin" }
            return FastReconnectResult.PeerConnectionStale
        }

        restartIceAfterFastReconnect()
        setVideoSubscriptions(true)
        return FastReconnectResult.Connected
    }

    /**
     * After a successful fast reconnect the underlying network path may have
     * changed (e.g. WiFi ↔ cellular). Proactively restart ICE on both the
     * publisher and subscriber so fresh candidates are gathered and media
     * can flow over the new path.
     *
     * Subscriber restarts are also issued for completeness — the SFU will
     * typically send a new offer, but an explicit restart guarantees recovery
     * even if that offer is delayed or lost.
     */
    private suspend fun restartIceAfterFastReconnect() {
        publisher.value?.let {
            logger.i { "[fastReconnect] Restarting publisher ICE after fast reconnect" }
            it.restartIce("fastReconnect - network change recovery")
        }
        subscriber.value?.let {
            logger.i { "[fastReconnect] Restarting subscriber ICE after fast reconnect" }
            requestSubscriberIceRestart()
        }
    }

    // Prepares this session for migration to a new SFU without destroying it.
    // Old peer connections stay alive so media keeps flowing during the transition.
    /**
     * Cancels all active background jobs and stops the serial processor so that
     * no stale SFU API calls can trigger unwanted reconnects. Every teardown
     * path (migration, reconnect, rejoin, leave) goes through this first.
     *
     * @param cancelEventJob whether to also cancel [eventJob]. Migration defers
     *   this to [finalizeMigration] because the event loop is still needed while
     *   the new session is being established.
     */
    private fun cancelActiveWork(cancelEventJob: Boolean = true) {
        stateJob?.cancel()
        if (cancelEventJob) eventJob?.cancel()
        iceMonitoringJob?.cancel()
        iceMonitoringJob = null
        muteSyncEnabled.set(false)
        muteStateSyncJobs.cancelAll()
        participantsMonitoringJob?.cancel()
        participantsMonitoringJob = null
        serialProcessor.stop()
    }

    internal fun enterMigration() {
        cancelActiveWork(cancelEventJob = false)
    }

    // Tears down the old session after migration is confirmed (or timed out).
    // No sendLeaveEvent — matches JS SDK behavior (just close WS, no explicit leave for migration).
    internal fun finalizeMigration() {
        eventJob?.cancel()
        cleanup()
    }

    internal suspend fun prepareRejoin(reason: String) {
        sendCallStats()

        // Mark disconnected immediately — late ICE candidates will be routed
        // to iceTricklePendingEvents instead of being sent to the now-defunct SFU.
        _sfuSfuSocketState.value = SfuSocketState.Disconnected.Stopped

        // Tell the old SFU we're leaving so it evicts immediately
        // instead of waiting for the reconnect grace period.
        // Must complete before cleanup() cancels the supervisor job.
        sendLeaveEvent(reason)
        cancelActiveWork()
        cleanup()
    }

    /**
     * Simulates an SFU_FULL error for debugging. Injects a network error with code 700
     * and MIGRATE strategy, which triggers immediate migration to a new SFU.
     *
     * Only available in debug builds ([BuildConfig.DEBUG_TOOLS_ENABLED]).
     */
    internal fun simulateSfuFull() = debugOnly {
        logger.w { "[simulateSfuFull] Simulating SFU_FULL for $sfuName" }
        coroutineScope.launch {
            sfuConnectionModule.socketConnection.simulateNetworkError(
                error = io.getstream.result.Error.NetworkError(
                    message = "Simulated SFU_FULL (code 700)",
                    serverErrorCode = 700,
                    statusCode = 700,
                ),
                reconnectStrategy = WebsocketReconnectStrategy.WEBSOCKET_RECONNECT_STRATEGY_MIGRATE,
            )
        }
    }

    internal suspend fun prepareReconnect() {
        cancelActiveWork()
        val currentState = sfuConnectionModule.socketConnection.state().value
        if (currentState is SfuSocketState.Connected || currentState is SfuSocketState.Connecting) {
            sfuConnectionModule.socketConnection.disconnect()
        } else {
            logger.d { "[prepareReconnect] Socket already disconnected ($currentState) — skipping disconnect" }
        }
    }

    /**
     * Sends a leave event to the SFU so it evicts this participant immediately
     * instead of waiting for the reconnect grace period. This must be called
     * **before** [cleanup] to ensure the socket is still open.
     */
    internal suspend fun sendLeaveEvent(reason: String) {
        val leaveCallRequest = LeaveCallRequest(
            session_id = sessionId,
            reason = reason,
        )
        sfuTracer.trace("leave-session", reason)
        val request = SfuRequest(leave_call_request = leaveCallRequest)
        sfuConnectionModule.socketConnection.sendEvent(SfuDataRequest(request))
    }

    /**
     * Upper bound for [connectInternal] waiting on a terminal [SfuSocketState]. The socket
     * layer already bounds the HTTP→WS upgrade (OkHttp) and the post-open join-response
     * wait separately, each by [StreamVideoClient.connectionTimeoutInMs]; this adds
     * headroom so [connectInternal] still returns if those timers never fire.
     */
    private fun connectInternalSafetyTimeoutMs(): Long =
        clientImpl.connectionTimeoutInMs * 2 + CONNECT_INTERNAL_SAFETY_GRACE_MS

    internal companion object {
        private val badIceStates = setOf(
            PeerConnection.IceConnectionState.DISCONNECTED,
            PeerConnection.IceConnectionState.FAILED,
        )

        /**
         * Decides the ICE health transition for the realtime connection, or null for no change.
         *
         * Degrades a Connected call when either peer connection reports a bad ICE state.
         * Recovers a Reconnecting call once the SFU socket is connected and no side is bad.
         * NEW and CHECKING count as healthy for the recovery: a peer connection with nothing
         * to negotiate stays NEW forever (e.g. the subscriber right after a reconnect with no
         * inbound tracks), so requiring an established state on both sides deadlocks the
         * recovery and the UI shows "Reconnecting" indefinitely. If a side later fails, the
         * degraded branch marks Reconnecting again.
         */
        internal fun iceHealthTransition(
            connection: RealtimeConnection,
            sfuSocketConnected: Boolean,
            publisherIce: PeerConnection.IceConnectionState?,
            subscriberIce: PeerConnection.IceConnectionState?,
        ): RealtimeConnection? {
            val pubBad = publisherIce != null && publisherIce in badIceStates
            val subBad = subscriberIce != null && subscriberIce in badIceStates
            // CLOSED must also block a recovery: a closed peer connection never emits another
            // ICE event, so recovering past it would lock in a wrong Connected state. It is
            // deliberately not a degrade trigger, because peer connections close during
            // legitimate teardowns and the closing flow owns the connection state there.
            val pubBlocked = pubBad || publisherIce == PeerConnection.IceConnectionState.CLOSED
            val subBlocked = subBad || subscriberIce == PeerConnection.IceConnectionState.CLOSED
            return when {
                (pubBad || subBad) && connection is RealtimeConnection.Connected ->
                    RealtimeConnection.Reconnecting

                connection is RealtimeConnection.Reconnecting && sfuSocketConnected &&
                    !pubBlocked && !subBlocked ->
                    RealtimeConnection.Connected

                else -> null
            }
        }

        private const val CONNECT_INTERNAL_SAFETY_GRACE_MS = 1_000L
    }
}
