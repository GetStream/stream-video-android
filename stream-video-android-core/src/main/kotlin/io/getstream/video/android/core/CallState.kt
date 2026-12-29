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
import android.os.Bundle
import androidx.compose.runtime.Stable
import androidx.core.app.NotificationManagerCompat
import io.getstream.android.video.generated.models.BlockedUserEvent
import io.getstream.android.video.generated.models.CallAcceptedEvent
import io.getstream.android.video.generated.models.CallClosedCaption
import io.getstream.android.video.generated.models.CallClosedCaptionsStartedEvent
import io.getstream.android.video.generated.models.CallClosedCaptionsStoppedEvent
import io.getstream.android.video.generated.models.CallCreatedEvent
import io.getstream.android.video.generated.models.CallEndedEvent
import io.getstream.android.video.generated.models.CallIngressResponse
import io.getstream.android.video.generated.models.CallLiveStartedEvent
import io.getstream.android.video.generated.models.CallMemberAddedEvent
import io.getstream.android.video.generated.models.CallMemberRemovedEvent
import io.getstream.android.video.generated.models.CallMemberUpdatedEvent
import io.getstream.android.video.generated.models.CallMemberUpdatedPermissionEvent
import io.getstream.android.video.generated.models.CallMissedEvent
import io.getstream.android.video.generated.models.CallModerationBlurEvent
import io.getstream.android.video.generated.models.CallParticipantResponse
import io.getstream.android.video.generated.models.CallReactionEvent
import io.getstream.android.video.generated.models.CallRecordingStartedEvent
import io.getstream.android.video.generated.models.CallRecordingStoppedEvent
import io.getstream.android.video.generated.models.CallRejectedEvent
import io.getstream.android.video.generated.models.CallResponse
import io.getstream.android.video.generated.models.CallRingEvent
import io.getstream.android.video.generated.models.CallSessionEndedEvent
import io.getstream.android.video.generated.models.CallSessionParticipantCountsUpdatedEvent
import io.getstream.android.video.generated.models.CallSessionParticipantJoinedEvent
import io.getstream.android.video.generated.models.CallSessionParticipantLeftEvent
import io.getstream.android.video.generated.models.CallSessionResponse
import io.getstream.android.video.generated.models.CallSessionStartedEvent
import io.getstream.android.video.generated.models.CallSettingsResponse
import io.getstream.android.video.generated.models.CallStateResponseFields
import io.getstream.android.video.generated.models.CallTranscriptionFailedEvent
import io.getstream.android.video.generated.models.CallTranscriptionStartedEvent
import io.getstream.android.video.generated.models.CallTranscriptionStoppedEvent
import io.getstream.android.video.generated.models.CallUpdatedEvent
import io.getstream.android.video.generated.models.ClosedCaptionEvent
import io.getstream.android.video.generated.models.ConnectedEvent
import io.getstream.android.video.generated.models.CustomVideoEvent
import io.getstream.android.video.generated.models.EgressHLSResponse
import io.getstream.android.video.generated.models.EgressResponse
import io.getstream.android.video.generated.models.GetCallResponse
import io.getstream.android.video.generated.models.GetCallRingStateResponse
import io.getstream.android.video.generated.models.GetOrCreateCallResponse
import io.getstream.android.video.generated.models.GoLiveResponse
import io.getstream.android.video.generated.models.HealthCheckEvent
import io.getstream.android.video.generated.models.JoinCallResponse
import io.getstream.android.video.generated.models.LocalCallAcceptedPostEvent
import io.getstream.android.video.generated.models.LocalCallMissedEvent
import io.getstream.android.video.generated.models.LocalCallRejectedPostEvent
import io.getstream.android.video.generated.models.MemberResponse
import io.getstream.android.video.generated.models.MuteUsersResponse
import io.getstream.android.video.generated.models.OwnCapability
import io.getstream.android.video.generated.models.PermissionRequestEvent
import io.getstream.android.video.generated.models.QueryCallMembersResponse
import io.getstream.android.video.generated.models.ReactionResponse
import io.getstream.android.video.generated.models.RingCallResponse
import io.getstream.android.video.generated.models.StartHLSBroadcastingResponse
import io.getstream.android.video.generated.models.StopLiveResponse
import io.getstream.android.video.generated.models.TranscriptionSettingsResponse.ClosedCaptionMode
import io.getstream.android.video.generated.models.UnblockedUserEvent
import io.getstream.android.video.generated.models.UpdateCallResponse
import io.getstream.android.video.generated.models.UpdatedCallPermissionsEvent
import io.getstream.android.video.generated.models.VideoEvent
import io.getstream.log.taggedLogger
import io.getstream.result.Result
import io.getstream.video.android.core.call.CallType
import io.getstream.video.android.core.call.RtcSession
import io.getstream.video.android.core.call.hls.HlsPlaybackError
import io.getstream.video.android.core.call.hls.HlsPlaybackState
import io.getstream.video.android.core.closedcaptions.ClosedCaptionManager
import io.getstream.video.android.core.closedcaptions.ClosedCaptionsSettings
import io.getstream.video.android.core.dispatchers.DispatcherProvider
import io.getstream.video.android.core.events.AudioLevelChangedEvent
import io.getstream.video.android.core.events.CallEndedSfuEvent
import io.getstream.video.android.core.events.ConnectionQualityChangeEvent
import io.getstream.video.android.core.events.DominantSpeakerChangedEvent
import io.getstream.video.android.core.events.ErrorEvent
import io.getstream.video.android.core.events.ICETrickleEvent
import io.getstream.video.android.core.events.JoinCallResponseEvent
import io.getstream.video.android.core.events.ParticipantCount
import io.getstream.video.android.core.events.ParticipantJoinedEvent
import io.getstream.video.android.core.events.ParticipantLeftEvent
import io.getstream.video.android.core.events.PinUpdate
import io.getstream.video.android.core.events.PinsUpdatedEvent
import io.getstream.video.android.core.events.SFUHealthCheckEvent
import io.getstream.video.android.core.events.SubscriberOfferEvent
import io.getstream.video.android.core.events.TrackPublishedEvent
import io.getstream.video.android.core.events.TrackUnpublishedEvent
import io.getstream.video.android.core.internal.InternalStreamVideoApi
import io.getstream.video.android.core.model.Ingress
import io.getstream.video.android.core.model.NetworkQuality
import io.getstream.video.android.core.model.PlaybackType
import io.getstream.video.android.core.model.RTMP
import io.getstream.video.android.core.model.Reaction
import io.getstream.video.android.core.model.RejectReason
import io.getstream.video.android.core.model.ScreenSharingSession
import io.getstream.video.android.core.model.VisibilityOnScreenState
import io.getstream.video.android.core.moderations.ModerationManager
import io.getstream.video.android.core.notifications.IncomingNotificationData
import io.getstream.video.android.core.notifications.NotificationType
import io.getstream.video.android.core.notifications.internal.service.CallServiceConfig
import io.getstream.video.android.core.notifications.internal.service.models.ServiceRoute
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.JetpackTelecomRepository
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCall
import io.getstream.video.android.core.permission.PermissionRequest
import io.getstream.video.android.core.pinning.PinEntry
import io.getstream.video.android.core.pinning.PinManager
import io.getstream.video.android.core.ringing.RingJoinSource
import io.getstream.video.android.core.socket.common.scope.ClientScope
import io.getstream.video.android.core.socket.common.scope.UserScope
import io.getstream.video.android.core.sorting.SortPreset
import io.getstream.video.android.core.sorting.SortedParticipantsState
import io.getstream.video.android.core.utils.ScheduleConfig
import io.getstream.video.android.core.utils.TaskSchedulerWithDebounce
import io.getstream.video.android.core.utils.mapState
import io.getstream.video.android.core.utils.safeCall
import io.getstream.video.android.core.utils.toUser
import io.getstream.video.android.model.StreamCallId
import io.getstream.video.android.model.User
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.threeten.bp.Clock
import org.threeten.bp.OffsetDateTime
import stream.video.sfu.models.Participant
import stream.video.sfu.models.ParticipantSource
import stream.video.sfu.models.TrackType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.SortedMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.collections.map
import kotlin.collections.toMutableList
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlin.time.toDuration

@Stable
public sealed interface RealtimeConnection {
    /**
     * We start out in the PreJoin state. This is before call.join is called
     */
    public data object PreJoin : RealtimeConnection

    /**
     * Join is in progress
     */
    public data object InProgress : RealtimeConnection

    /**
     * We set the state to Joined as soon as the call state is available
     */
    public data class Joined(val session: RtcSession) :
        RealtimeConnection // joined, participant state is available, you can render the call. Video isn't ready yet

    /**
     * True when the peer connections are ready
     */
    public data object Connected :
        RealtimeConnection // connected to RTC, able to receive and send video

    /**
     * Reconnecting is true whenever Rtc isn't available and trying to recover
     * If the subscriber peer connection breaks we'll reconnect
     * If the publisher peer connection breaks we'll reconnect
     * Also if the network provider from the OS says that internet is down we'll set it to reconnecting
     */
    public data object Reconnecting :
        RealtimeConnection // reconnecting to recover from temporary issues

    public data object Migrating : RealtimeConnection
    public data class Failed(val error: Any) : RealtimeConnection // permanent failure
    public data object ReconnectingFailed : RealtimeConnection // all retry attempts exhausted
    public data object Disconnected : RealtimeConnection // normal disconnect by the app
}

internal typealias SessionId = String
internal typealias IsPinned = Boolean

/** Settings and capabilities published together for the noise-cancellation policy. */
internal data class ServerStateSnapshot(
    val settings: CallSettingsResponse?,
    val capabilities: List<OwnCapability>,
)

/**
 * The CallState class keeps all state for a call
 * It's available on every call object
 *
 * @sample
 *
 * val call = client.call("default", "123")
 * call.get() // or create or join
 * call.state.participants // list of participants
 *
 *
 */
@Stable
public class CallState(
    private val client: StreamVideo,
    private val call: Call,
    private val user: User,
    @InternalStreamVideoApi
    val scope: CoroutineScope,
) {

    private val logger by taggedLogger("CallState")
    private var participantsVisibilityMonitor: Job? = null

    // Create a CallActions implementation that delegates to the Call object
    @InternalStreamVideoApi
    val callActions = object : CallActions {
        override suspend fun muteUserAudio(userId: String): Result<MuteUsersResponse> {
            return call.muteUser(userId, audio = true, video = false, screenShare = false)
        }

        override suspend fun muteUserVideo(userId: String): Result<MuteUsersResponse> {
            return call.muteUser(userId, audio = false, video = true, screenShare = false)
        }

        override suspend fun muteUserScreenShare(userId: String): Result<MuteUsersResponse> {
            return call.muteUser(userId, audio = false, video = false, screenShare = true)
        }

        override suspend fun pinParticipant(userId: String, sessionId: String) {
            call.state.pin(userId, sessionId)
        }

        override suspend fun unpinParticipant(sessionId: String) {
            call.state.unpin(sessionId)
        }

        override fun isLocalParticipant(sessionId: String): Boolean {
            return sessionId == call.sessionId
        }
    }

    internal val _connection = MutableStateFlow<RealtimeConnection>(RealtimeConnection.PreJoin)
    public val connection: StateFlow<RealtimeConnection> = _connection

    public val isReconnecting: StateFlow<Boolean> = _connection.mapState {
        it is RealtimeConnection.Reconnecting
    }

    internal val _playbackType = MutableStateFlow<PlaybackType>(PlaybackType.WebRtc)

    /**
     * How this client receives the call's media. The backend decides on join: a viewer can be
     * served the call's HLS broadcast instead of joining the SFU, in which case this is
     * [PlaybackType.Hls] and participants carry no video or audio tracks. Back to
     * [PlaybackType.WebRtc] after leaving.
     */
    public val playbackType: StateFlow<PlaybackType> = _playbackType

    internal val _hlsPlaybackState = MutableStateFlow<HlsPlaybackState?>(null)

    /**
     * State of the HLS player while [playbackType] is [PlaybackType.Hls], or null otherwise and
     * until the player reports its first state, which happens once a renderer is shown.
     *
     * The SDK does not rejoin by itself. When this is [HlsPlaybackState.Ended], or
     * [hlsPlaybackError] is set, while the call has not ended, show your own UI or call
     * [Call.leave] and join a new [Call] from [StreamVideo.call] with the same type and id: the
     * new join returns the current playlist, or joins over WebRTC. A [Call] that was left cannot
     * be joined again.
     */
    public val hlsPlaybackState: StateFlow<HlsPlaybackState?> = _hlsPlaybackState

    internal val _hlsPlaybackError = MutableStateFlow<HlsPlaybackError?>(null)

    /**
     * The last error that stopped HLS playback, or null. Playback that did not start within a
     * minute stops with [HlsPlaybackError.Reason.Network]. Cleared when playback reaches
     * [HlsPlaybackState.Playing] again, and null while [playbackType] is not [PlaybackType.Hls].
     * See [hlsPlaybackState] for how to recover.
     */
    public val hlsPlaybackError: StateFlow<HlsPlaybackError?> = _hlsPlaybackError

    private val internalParticipants = ConcurrentHashMap<SessionId, ParticipantState>()
    private val _participants = MutableStateFlow<Map<String, ParticipantState>>(emptyMap())

    /**
     * Participants in this call, ordered by the active [SortPreset]. The list emits whenever
     * the order changes — identity-equal emissions are suppressed by the sorter's internal
     * coalescing so consumers don't recompose for non-changes.
     *
     * Implemented as a property getter to defer resolution of [_sortedParticipantsState],
     * which is initialized later in this class.
     */
    public val participants: StateFlow<List<ParticipantState>>
        get() = _sortedParticipantsState.sortedParticipants

    private val _startedAt: MutableStateFlow<OffsetDateTime?> = MutableStateFlow(null)

    /**
     * Will return always null with current SFU implementation - it may be fixed later. For now
     * do not use it.
     */
    public val startedAt: StateFlow<OffsetDateTime?> = _startedAt

    private val _participantCounts: MutableStateFlow<ParticipantCount?> = MutableStateFlow(null)
    val participantCounts: StateFlow<ParticipantCount?> = _participantCounts

    private val _e2eeEnabled = MutableStateFlow(false)

    /**
     * Whether media on this call is end-to-end encrypted, which is true once an
     * [io.getstream.video.android.core.e2ee.E2EEManager] is attached via
     * [Call.setE2EEManager] or implicitly by setting a key. Use it to show a lock indicator.
     *
     * Whether the call *type* permits encryption at all is a separate thing, readable from
     * `settings.value?.encryption?.mode`.
     */
    public val e2eeEnabled: StateFlow<Boolean> = _e2eeEnabled

    internal fun setE2eeEnabled(enabled: Boolean) {
        _e2eeEnabled.value = enabled
    }

    /** a count of the total number of participants. */
    val totalParticipants = _participantCounts.mapState { it?.total ?: 0 }

    /** Your own participant state */
    public val me: StateFlow<ParticipantState?> = _participants.mapState { map ->
        map[call.sessionId] ?: participants.value.find { it.isLocal }
    }

    /** Your own participant state */
    public val localParticipant = me

    /** participants who are currently speaking */
    private val _activeSpeakers: MutableStateFlow<List<ParticipantState>> =
        MutableStateFlow(emptyList())
    public val activeSpeakers: StateFlow<List<ParticipantState>> = _activeSpeakers

    /**
     * Participants other than yourself, in the same sort order as [participants].
     * Lazy-initialized to defer resolving [_sortedParticipantsState] (defined later in
     * this class).
     */
    public val remoteParticipants: StateFlow<List<ParticipantState>> by lazy {
        participants.mapState { list -> list.filter { it.sessionId != call.sessionId } }
    }

    /** the dominant speaker */
    private val _dominantSpeaker: MutableStateFlow<ParticipantState?> = MutableStateFlow(null)
    public val dominantSpeaker: StateFlow<ParticipantState?> = _dominantSpeaker

    internal val pinManager = PinManager() { internalParticipants }

    /**
     * Combined pin state preserving the underlying [PinEntry] (which carries
     * [io.getstream.video.android.core.pinning.PinType] and the original timestamp).
     * Internal; the sorter consumes this to apply local-pin > server-pin > recency.
     * Local pins win on key collision.
     */
    internal val _pinnedParticipantsDetailed: StateFlow<Map<SessionId, PinEntry>> =
        combine(pinManager.localPins, pinManager.serverPins) { local, server ->
            val combined = mutableMapOf<String, PinEntry>()
            combined.putAll(server)
            combined.putAll(local) // local overrides server on key collision
            combined.toMap()
        }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    internal val _pinnedParticipants: StateFlow<Map<SessionId, OffsetDateTime>> =
        _pinnedParticipantsDetailed.mapState { detailed ->
            detailed.mapValues { it.value.at }
        }

    /**
     * Pinned participants, combined value both from server and local pins.
     */
    val pinnedParticipants: StateFlow<Map<SessionId, OffsetDateTime>> = _pinnedParticipants

    val stats = CallStats(call, scope)

    private val participantsUpdate = TaskSchedulerWithDebounce()
    private val participantsUpdateConfig = ScheduleConfig(
        debounce = {
            val participantCount = participants.value.size
            if (participantCount < 8) {
                0
            } else if (participantCount < 25) {
                250
            } else if (participantCount < 50) {
                500
            } else {
                1000
            }
        },
    )

    private val livestreamFlow: Flow<ParticipantState.Video?> = channelFlow {
        fun emitLivestreamVideo() {
            val participants = participants.value
            val filteredVideo = participants.firstOrNull {
                it.video.value?.enabled == true
            }?.video?.value
            scope.launch {
                if (_backstage.value) {
                    send(null)
                } else {
                    send(filteredVideo)
                }
            }
        }

        scope.launch {
            _participants.collect {
                logger.v {
                    "[livestreamFlow] #track; participants: ${it.size} =>" + "${it.map { "${it.value.userId.value} - ${it.value.video.value?.enabled}" }}"
                }
                emitLivestreamVideo()
            }
        }

        // The caller i.e. `livestream` is deprecated as well
        call.subscribe {
            logger.v { "[livestreamFlow] #track; event.type: ${it.getEventType()}" }
            if (it is TrackPublishedEvent) {
                val participant = getOrCreateParticipant(
                    it.sessionId,
                    it.userId,
                    source = it.participant?.source
                        ?: ParticipantSource.PARTICIPANT_SOURCE_WEBRTC_UNSPECIFIED,
                )

                if (it.trackType == TrackType.TRACK_TYPE_VIDEO) {
                    participant._videoEnabled.value = true
                } else if (it.trackType == TrackType.TRACK_TYPE_AUDIO) {
                    participant._audioEnabled.value = true
                }
            }

            if (it is TrackUnpublishedEvent) {
                val participant = getOrCreateParticipant(
                    it.sessionId,
                    it.userId,
                    source = it.participant?.source
                        ?: ParticipantSource.PARTICIPANT_SOURCE_WEBRTC_UNSPECIFIED,
                )

                if (it.trackType == TrackType.TRACK_TYPE_VIDEO) {
                    participant._videoEnabled.value = false
                } else if (it.trackType == TrackType.TRACK_TYPE_AUDIO) {
                    participant._audioEnabled.value = false
                }
            }

            emitLivestreamVideo()
        }

        // emit livestream Video
        logger.d { "[livestreamFlow] #track; no args" }
        emitLivestreamVideo()

        awaitClose { }
    }

    @Deprecated(
        message = "The correct approach is to find the participant with video from the participants list or if the id of the user who is host is known query that one directly.",
        level = DeprecationLevel.WARNING,
        replaceWith = ReplaceWith(
            """
                            call.state.participants.flatMapLatest { participants ->
                                combine(participants.map { p -> p.videoEnabled.map { enabled -> p to enabled } }) { pairs ->
                                    pairs.filter { (_, e) -> e }.map { (p, _) -> p }
                                }
                            }
                         """,
        ),
    )
    val livestream: StateFlow<ParticipantState.Video?> =
        livestreamFlow.debounce(1000).stateIn(scope, SharingStarted.WhileSubscribed(10_000L), null)

    private val _sortedParticipantsState = SortedParticipantsState(
        scope = scope,
        call = call,
        participants = _participants,
        pinnedParticipantsDetailed = _pinnedParticipantsDetailed,
        // Pick up the call type's default sort preset (e.g. CallType.Livestream →
        // LivestreamOrAudioRoom). Unknown call types fall back to SortPreset.Default.
        // Callers can override at any time via setSortPreset(...).
        initialPreset = CallType.fromName(call.type)?.sortPreset ?: SortPreset.Default,
    )

    /**
     * Alias for [participants], which is already sorted by the active [SortPreset].
     *
     * Kept for source compatibility while callers migrate. The previous dual-flow design
     * (raw `participants` map ordering vs. sorted list) created subtle staleness bugs in
     * the renderer; collapsing into a single sorted flow eliminates that class of issue.
     */
    /**
     * Deprecated alias for [participants]. Return type is intentionally declared as
     * [Flow] (not [StateFlow]) to preserve binary compatibility with the pre-existing
     * public API — [StateFlow] is a [Flow], so consumers see the same underlying value.
     */
    @Deprecated(
        message = "participants is already sorted. Use participants directly.",
        replaceWith = ReplaceWith("participants"),
        level = DeprecationLevel.WARNING,
    )
    val sortedParticipants: Flow<List<ParticipantState>>
        get() = participants

    /**
     * Switch the active sort preset.
     */
    fun setSortPreset(preset: SortPreset) = _sortedParticipantsState.setPreset(preset)

    /**
     * Plug in an ad-hoc [Comparator] for participant sorting. Overrides the active preset
     * until called again with a different comparator or [setSortPreset] is invoked.
     *
     * @param comparator a new comparator to be used in [sortedParticipants] flow.
     */
    fun updateParticipantSortingOrder(
        comparator: Comparator<ParticipantState>,
    ) = _sortedParticipantsState.updateComparator(comparator)

    /** Members contains the list of users who are permanently associated with this call. This includes users who are currently not active in the call
     * As an example if you invite "john", "bob" and "jane" to a call and only Jane joins.
     * All 3 of them will be members, but only Jane will be a participant
     */
    private val _members: MutableStateFlow<SortedMap<String, MemberState>> =
        MutableStateFlow(emptyMap<String, MemberState>().toSortedMap())
    public val members: StateFlow<List<MemberState>> = _members.mapState { it.values.toList() }

    /** if someone is sharing their screen */
    private val _screenSharingSession: MutableStateFlow<ScreenSharingSession?> =
        MutableStateFlow(null)
    public val screenSharingSession: StateFlow<ScreenSharingSession?> = _screenSharingSession

    /** if the call is being recorded */
    private val _speakingWhileMuted: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val speakingWhileMuted: StateFlow<Boolean> = _speakingWhileMuted

    /** if the call is being recorded */
    private val _recording: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording

    private val _individualRecording: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val individualRecording: StateFlow<Boolean> = _individualRecording

    private val _rawRecording: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val rawRecording: StateFlow<Boolean> = _rawRecording

    private val _compositeRecording: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val compositeRecording: StateFlow<Boolean> = _compositeRecording

    /** The list of users that are blocked from joining this call */
    private val _blockedUsers: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())
    val blockedUsers: StateFlow<Set<String>> = _blockedUsers

    /** Specific to ringing calls, additional state about incoming, outgoing calls */
    private val _ringingState: MutableStateFlow<RingingState> = MutableStateFlow(RingingState.Idle)
    public val ringingState: StateFlow<RingingState> = _ringingState

    private val previousRingingStates = ConcurrentHashMap.newKeySet<RingingState>()

    /** The settings for the call */
    private val _settings: MutableStateFlow<CallSettingsResponse?> = MutableStateFlow(null)
    public val settings: StateFlow<CallSettingsResponse?> = _settings

    private val _audioProcessingEnabled: MutableStateFlow<Boolean> = MutableStateFlow(false)

    /**
     * Whether local audio processing (noise cancellation) is currently running for this call.
     *
     * The SDK changes this on its own, not only in response to the app: the call type's
     * noise-cancellation mode and the user's `enable-noise-cancellation` capability can both
     * withdraw it mid-call. Observe this instead of snapshotting
     * [Call.isAudioProcessingEnabled], or UI bound to it will go stale.
     */
    public val audioProcessingEnabled: StateFlow<Boolean> = _audioProcessingEnabled

    internal fun setAudioProcessingEnabled(enabled: Boolean) {
        _audioProcessingEnabled.value = enabled
    }

    private val _durationInMs = flow {
        while (currentCoroutineContext().isActive) {
            delay(1000)
            val started = _session.value?.startedAt
            val ended = _session.value?.endedAt ?: OffsetDateTime.now()
            val difference = if (started == null) {
                null
            } else {
                ended.toInstant().toEpochMilli() - started.toInstant().toEpochMilli()
            }
            emit(difference)
        }
    }

    /** how long the call has been running, rounded to seconds, null if the call didn't start yet */
    public val duration: StateFlow<Duration?> =
        _durationInMs.transform { emit(((it ?: 0L) / 1000L).toDuration(DurationUnit.SECONDS)) }
            .stateIn(scope, SharingStarted.WhileSubscribed(10000L), null)

    /** how many milliseconds the call has been running, null if the call didn't start yet */
    public val durationInMs: StateFlow<Long?> =
        _durationInMs.stateIn(scope, SharingStarted.WhileSubscribed(10000L), null)

    /** how many milliseconds the call has been running in the simple date format. */
    public val durationInDateFormat: StateFlow<String?> = durationInMs.mapState { durationInMs ->
        if (durationInMs == null) {
            null
        } else {
            val date = Date(durationInMs)
            val dateFormat = SimpleDateFormat("HH:MM:SS", Locale.US)
            dateFormat.format(date)
        }
    }

    /** Check if you have permissions to do things like share your audio, video, screen etc */
    public fun hasPermission(permission: String): StateFlow<Boolean> {
        // store this in a map so we don't have to create a new flow every time
        return if (_hasPermissionMap.containsKey(permission)) {
            _hasPermissionMap[permission]!!
        } else {
            val flow = _ownCapabilities.mapState { it.map { it.toString() }.contains(permission) }
            _hasPermissionMap[permission] = flow
            flow
        }
    }

    private val _ownCapabilities: MutableStateFlow<List<OwnCapability>> =
        MutableStateFlow(emptyList())
    public val ownCapabilities: StateFlow<List<OwnCapability>> = _ownCapabilities

    /**
     * Last settings and capabilities published together. A response writes the two fields one
     * after the other, and the noise-cancellation policy runs on the same dispatcher as rejoin,
     * so it can resume inside one of those writes. It collects this snapshot instead, which is
     * assigned once after both fields are current.
     */
    private val _serverSnapshot = MutableStateFlow(ServerStateSnapshot(null, emptyList()))
    internal val serverSnapshot: StateFlow<ServerStateSnapshot> = _serverSnapshot

    /** [settings] and [ownCapabilities] as last published together. */
    internal fun settingsAndCapabilities(): Pair<CallSettingsResponse?, List<OwnCapability>> {
        val snapshot = _serverSnapshot.value
        return snapshot.settings to snapshot.capabilities
    }

    internal fun publishServerSnapshot() {
        val next = ServerStateSnapshot(_settings.value, _ownCapabilities.value)
        if (_serverSnapshot.value != next) {
            _serverSnapshot.value = next
        }
    }

    internal val _permissionRequests = MutableStateFlow<List<PermissionRequest>>(emptyList())
    val permissionRequests: StateFlow<List<PermissionRequest>> = _permissionRequests

    private val _capabilitiesByRole: MutableStateFlow<Map<String, List<String>>> =
        MutableStateFlow(emptyMap())
    val capabilitiesByRole: StateFlow<Map<String, List<String>>> = _capabilitiesByRole

    private val _backstage: MutableStateFlow<Boolean> = MutableStateFlow(false)

    /** if we are in backstage mode or not */
    val backstage: StateFlow<Boolean> = _backstage

    /** the opposite of backstage, if we are live or not */
    val live: StateFlow<Boolean> = _backstage.mapState { !it }

    /**
     * How long the call has been live for, in milliseconds, or null if the call hasn't been live yet.
     * Keeps its value when live ends and resets when live starts again.
     *
     * @see [liveDuration]
     */
    public val liveDurationInMs = flow {
        while (currentCoroutineContext().isActive) {
            delay(1000)

            val liveStartedAt = _session.value?.liveStartedAt
            val liveEndedAt = _session.value?.liveEndedAt ?: OffsetDateTime.now()

            liveStartedAt?.let {
                val duration = liveEndedAt.toInstant().toEpochMilli() - liveStartedAt.toInstant()
                    .toEpochMilli()
                emit(duration)
            }
        }
    }.distinctUntilChanged().stateIn(scope, SharingStarted.WhileSubscribed(10000L), null)

    /**
     * How long the call has been live for, represented as [Duration], or null if the call hasn't been live yet.
     * Keeps its value when live ends and resets when live starts again.
     *
     * @see [liveDurationInMs]
     */
    public val liveDuration = liveDurationInMs.mapState { durationInMs ->
        durationInMs?.takeIf { it >= 1000 }?.let { (it / 1000).toDuration(DurationUnit.SECONDS) }
    }

    private val _egress: MutableStateFlow<EgressResponse?> = MutableStateFlow(null)
    val egress: StateFlow<EgressResponse?> = _egress

    public val egressPlayListUrl: StateFlow<String?> = egress.mapState {
        it?.hls?.playlistUrl
    }

    private val _broadcasting: MutableStateFlow<Boolean> = MutableStateFlow(false)

    /** if the call is being broadcasted to HLS */
    val broadcasting: StateFlow<Boolean> = _broadcasting

    /** if transcribing is on or not */
    private val _transcribing: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val transcribing: StateFlow<Boolean> = _transcribing

    private val _acceptedBy: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())
    val acceptedBy: StateFlow<Set<String>> = _acceptedBy

    private val _rejectedBy: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())
    val rejectedBy: StateFlow<Set<String>> = _rejectedBy

    private val _rejectActionBundle: MutableStateFlow<Bundle?> = MutableStateFlow(null)
    val rejectActionBundle: StateFlow<Bundle?> = _rejectActionBundle

    internal val _session = MutableStateFlow<CallSessionResponse?>(null)
    val session: StateFlow<CallSessionResponse?> = _session

    /** startsAt */
    private val _startsAt: MutableStateFlow<OffsetDateTime?> = MutableStateFlow(null)
    val startsAt: StateFlow<OffsetDateTime?> = _startsAt

    private val _updatedAt: MutableStateFlow<OffsetDateTime?> = MutableStateFlow(null)

    /** updatedAt */
    val updatedAt: StateFlow<OffsetDateTime?> = _updatedAt

    private val _createdAt: MutableStateFlow<OffsetDateTime?> = MutableStateFlow(null)
    val createdAt: StateFlow<OffsetDateTime?> = _createdAt

    private val _blockedUserIds: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
    val blockedUserIds: StateFlow<List<String>> = _blockedUserIds

    private val _custom: MutableStateFlow<Map<String, Any?>> = MutableStateFlow(emptyMap())
    val custom: StateFlow<Map<String, Any?>> = _custom

    private val _team: MutableStateFlow<String?> = MutableStateFlow(null)
    val team: StateFlow<String?> = _team

    private val _createdBy: MutableStateFlow<User?> = MutableStateFlow(null)
    val createdBy: StateFlow<User?> = _createdBy

    private val _ingress: MutableStateFlow<CallIngressResponse?> = MutableStateFlow(null)
    val ingress: StateFlow<Ingress?> = _ingress.mapState {
        if (it != null) {
            val token = call.clientImpl.token
            val apiKey = call.clientImpl.apiKey
            Ingress(rtmp = RTMP(address = it.rtmp.address, streamKey = token))
        } else {
            null
        }
    }

    private val userToSessionIdMap = participants.mapState { participants ->
        participants.associate { it.userId.value to it.sessionId }
    }

    internal val _hasPermissionMap = mutableMapOf<String, StateFlow<Boolean>>()

    private val _endedAt: MutableStateFlow<OffsetDateTime?> = MutableStateFlow(null)
    val endedAt: StateFlow<OffsetDateTime?> = _endedAt
    private val _endedByUser: MutableStateFlow<User?> = MutableStateFlow(null)
    val endedByUser: StateFlow<User?> = _endedByUser

    internal val _reactions = MutableStateFlow<List<ReactionResponse>>(emptyList())
    val reactions: StateFlow<List<ReactionResponse>> = _reactions

    private val _errors: MutableStateFlow<List<ErrorEvent>> = MutableStateFlow(emptyList())
    public val errors: StateFlow<List<ErrorEvent>> = _errors

    internal val _participantVideoEnabledOverrides =
        MutableStateFlow<Map<String, Boolean?>>(emptyMap())
    val participantVideoEnabledOverrides = _participantVideoEnabledOverrides.asStateFlow()

    private val _thumbnail = MutableStateFlow<String?>(null)
    public val thumbnail: StateFlow<String?> = _thumbnail

    private var speakingWhileMutedResetJob: Job? = null
    private var autoJoiningCall: Job? = null
    private var ringingTimerJob: Job? = null

    /**
     * Alias of a reject this user already applied. [RingingState.RejectedByAll] from
     * [CallEndedEvent] leaves this null, so a later timeout reject can still replace it.
     * A decline records its alias and stays [RingingState.RejectedByAll].
     */
    private var selfRejectAlias: String? = null
    internal var acceptedOnThisDevice: Boolean = false

    /**
     * Id of the latest ring of this call seen on this device: from a `call.ring` event, a ring
     * push, or the response to [Call.ring], [Call.create] or [Call.join] with `ring = true`.
     * Sent back on accept, reject and join so the backend can tell which ring they answer.
     * A newer ring replaces it, a newer `call.ring` event without an id clears it, and leaving
     * the call clears it. A ring push without an id leaves it alone. The id is best-effort:
     * without one the backend answers the newest pending ring.
     */
    @Volatile
    private var currentRingId: String? = null

    /** The ring id to send with accept, reject and join, or null when no ring is known. */
    internal fun ringId(): String? = currentRingId

    /**
     * Records the id from a response to a ringing request. A null or blank id means no ring was
     * sent, so the known id stays.
     */
    internal fun updateRingId(ringId: String?) {
        if (ringId.isNullOrBlank()) return
        if (currentRingId != ringId) {
            logger.d { "[updateRingId] #ringing; ringId: $ringId" }
        }
        currentRingId = ringId
    }

    /**
     * Records a newer ring of this call (a `call.ring` event or ring push). A ring without an id
     * clears the known one: sending no id is safe, sending an older ring's id is not.
     */
    internal fun onRingReceived(ringId: String?) {
        if (ringId.isNullOrBlank()) clearRingId() else updateRingId(ringId)
    }

    internal fun clearRingId() {
        currentRingId = null
    }

    /**
     * This [ClosedCaptionManager] is responsible for handling closed captions during the call.
     * This includes processing events related to closed captions and maintaining their state.
     */
    internal val closedCaptionManager = ClosedCaptionManager()

    public val moderationManager = ModerationManager(call)

    /**
     * Tracks whether closed captioning is currently active for the call.
     * True if captioning is ongoing, false otherwise.
     */
    public val isCaptioning: StateFlow<Boolean> = closedCaptionManager.closedCaptioning

    /**
     * Holds the current list of closed captions. This list is updated dynamically
     * and contains at most [ClosedCaptionsSettings.maxVisibleCaptions] captions.
     */
    public val closedCaptions: StateFlow<List<CallClosedCaption>> =
        closedCaptionManager.closedCaptions

    /**
     *  Holds the current closed caption mode for the video call. This object contains information about closed
     *  captioning feature availability. This state is updated dynamically based on the server's transcription
     *  setting which is [io.getstream.android.video.generated.models.TranscriptionSettingsResponse.closedCaptionMode]
     *
     *  Possible values:
     *  - [ClosedCaptionMode.Available]: Closed captions are available and can be enabled.
     *  - [ClosedCaptionMode.Disabled]: Closed captions are explicitly disabled.
     *  - [ClosedCaptionMode.AutoOn]: Closed captions are automatically enabled as soon as user joins the call
     *  - [ClosedCaptionMode.Unknown]: Represents an unrecognized or unsupported mode.
     */
    val ccMode: StateFlow<ClosedCaptionMode> = closedCaptionManager.ccMode

    private val pendingParticipantsJoined =
        ConcurrentHashMap<SessionId, Pair<Participant, IsPinned>>()

    /**
     * We re-create notification more than 1 times, so we don't want to
     * overwrite to the notifications builder properties once it is already set
     */
    internal val atomicNotification: AtomicReference<Notification?> =
        AtomicReference<Notification?>(null)

    private var _notificationIdFlow = MutableStateFlow<Int?>(null)

    @InternalStreamVideoApi
    public val notificationIdFlow: StateFlow<Int?> = _notificationIdFlow

    private var telecomHoldObserverJob: Job? = null
    private val activeStateGate = ActiveStateGate(
        scope,
        previousRingingStates,
        TransitionToRingingStateStrategy.PUBLISHER_CONNECTED,
    )

    private val telecomRepositoryListeners =
        CopyOnWriteArrayList<(JetpackTelecomRepository?) -> Unit>()

    internal fun addTelecomRepositoryListener(listener: (JetpackTelecomRepository?) -> Unit) {
        telecomRepositoryListeners.addIfAbsent(listener)
    }

    internal fun removeTelecomRepositoryListener(listener: (JetpackTelecomRepository?) -> Unit) {
        telecomRepositoryListeners.remove(listener)
    }

    @InternalStreamVideoApi
    internal var jetpackTelecomRepository: JetpackTelecomRepository? = null
        set(value) {
            field = value
            if (value != null) {
                observeTelecomHold(value)
            } else {
                telecomHoldObserverJob?.cancel()
                telecomHoldObserverJob = null
            }
            telecomRepositoryListeners.forEach { listener ->
                try {
                    listener(value)
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    logger.e(t) { "[jetpackTelecomRepository] Telecom repository listener failed" }
                }
            }
        }

    /**
     * Tracks an outgoing Telecom registration initiated by [ServiceLauncher.showOutgoingCall].
     * Completes with `true` once [TelecomCall.Registered] is published, or `false` if
     * registration fails or is cancelled. `null` when Telecom is not used for this call.
     */
    @Volatile
    internal var outgoingTelecomRegistration: CompletableDeferred<Boolean>? = null

    /**
     * Waits up to [timeoutMs] for an in-flight outgoing Telecom registration to settle so audio
     * setup can observe [TelecomCall.Registered] and let Telecom own communication audio mode
     * before AudioSwitch starts.
     *
     * Returns `false` immediately without suspending when no outgoing Telecom registration was
     * started.
     */
    internal suspend fun awaitOutgoingTelecomRegistration(
        timeoutMs: Long = OUTGOING_TELECOM_REGISTRATION_TIMEOUT_MS,
    ): Boolean {
        val registration = outgoingTelecomRegistration ?: return false
        val registered = withTimeoutOrNull(timeoutMs) {
            registration.await()
        }
        if (registered == null) {
            logger.w {
                "[awaitOutgoingTelecomRegistration] Timed out after ${timeoutMs}ms waiting for " +
                    "outgoing Telecom registration; falling back to default audio setup"
            }
            registration.complete(false)
            return false
        }
        return registered
    }

    internal var incomingNotificationData = IncomingNotificationData(emptyMap())
    private val ringingLogger by taggedLogger("RingingState")

    @Volatile
    internal var callJoinInterceptor: CallJoinInterceptor? = null

    /**
     * Live interceptor selection while a join flight is in progress. Falls back to
     * [callJoinInterceptor] after the flight is removed. Resolved at interceptor
     * invocation, not at ringing-Active entry.
     */
    @Volatile
    internal var callJoinInterceptorProvider: (() -> CallJoinInterceptor?)? = null

    internal val incomingRingtoneOwner = MutableStateFlow<IncomingRingtoneOwner>(
        IncomingRingtoneOwner.Legacy,
    )

    private val _serviceRoute = MutableStateFlow(ServiceRoute.UNDECIDED)
    internal val serviceRoute: StateFlow<ServiceRoute> = _serviceRoute.asStateFlow()

    fun handleEvent(event: VideoEvent) {
        logger.d { "[handleEvent] ${event::class.java.name.split(".").last()}" }

        when (event) {
            is BlockedUserEvent -> {
                val newBlockedUsers = _blockedUsers.value.toMutableSet()
                newBlockedUsers.add(event.user.id)
                _blockedUsers.value = newBlockedUsers
            }

            is PinsUpdatedEvent -> {
                pinManager.setServerPins(event.pins)
            }

            is UnblockedUserEvent -> {
                val newBlockedUsers = _blockedUsers.value.toMutableSet()
                newBlockedUsers.remove(event.user.id)
                _blockedUsers.value = newBlockedUsers
            }

            is CallAcceptedEvent -> {
                call.recordRingParticipantStatusUpdate()
                val previousSession = _session.value
                event.call.session?.let { session ->
                    // A delayed event for a session we have already left must not replace the
                    // current session. A new session arrives through the call snapshot.
                    if (previousSession != null && session.id != previousSession.id) {
                        logger.d {
                            "[handleEvent] Ignoring accept for session ${session.id}; " +
                                "current is ${previousSession.id}"
                        }
                    } else {
                        val mergedSession = mergeSessionSnapshot(
                            previous = previousSession,
                            incoming = session,
                            clearRejectedUserId = event.user.id,
                        )
                        didUpdateSession(mergedSession)
                        if (session.id == previousSession?.id) {
                            _rejectedBy.value = (_rejectedBy.value + session.rejectedBy.keys) - event.user.id
                            _acceptedBy.value = _acceptedBy.value + session.acceptedBy.keys + event.user.id
                        } else {
                            _rejectedBy.value = session.rejectedBy.keys - event.user.id
                            _acceptedBy.value = session.acceptedBy.keys + event.user.id
                        }
                    }
                } ?: run {
                    _rejectedBy.value = _rejectedBy.value - event.user.id
                    _acceptedBy.value = _acceptedBy.value + event.user.id
                }
                updateRingingState()

                val callRingState = _ringingState.value
                if (!joinAcceptedOutgoingCall(RingJoinSource.WebSocket) &&
                    callRingState is RingingState.Incoming && event.user.id == client.userId
                ) {
                    // Call accepted by me + this device is Incoming => I accepted on another device
                    // Then leave the call on this device
                    if (!acceptedOnThisDevice) {
                        call.leave(
                            CallLeaveReason.SdkDriven(
                                SdkCause.ACCEPTED_ON_OTHER_DEVICE,
                            ),
                        )
                    }
                }
                call.fireEvent(
                    LocalCallAcceptedPostEvent(
                        event.callCid,
                        event.createdAt,
                        event.call,
                        event.user,
                        event.type,
                    ),
                )
            }

            is CallMissedEvent -> {
                call.recordRingParticipantStatusUpdate()
                _createdBy.value = event.call.createdBy.toUser()
            }

            is CallRejectedEvent -> {
                call.recordRingParticipantStatusUpdate()
                _createdBy.value = event.call.createdBy.toUser()
                val previousSession = _session.value
                event.call.session?.let { session ->
                    if (previousSession != null && session.id != previousSession.id) {
                        logger.d {
                            "[handleEvent] Ignoring reject for session ${session.id}; " +
                                "current is ${previousSession.id}"
                        }
                    } else {
                        val mergedSession = mergeSessionSnapshot(
                            previous = previousSession,
                            incoming = session,
                            clearAcceptedUserId = event.user.id,
                        )
                        didUpdateSession(mergedSession)
                        if (session.id == previousSession?.id) {
                            _acceptedBy.value = (_acceptedBy.value + session.acceptedBy.keys) - event.user.id
                            _rejectedBy.value = _rejectedBy.value + session.rejectedBy.keys + event.user.id
                        } else {
                            _acceptedBy.value = session.acceptedBy.keys - event.user.id
                            _rejectedBy.value = session.rejectedBy.keys + event.user.id
                        }
                    }
                } ?: run {
                    _acceptedBy.value = _acceptedBy.value - event.user.id
                    _rejectedBy.value = _rejectedBy.value + event.user.id
                }
                updateRingingState(
                    rejectReason = event.reason?.let {
                        when (it) {
                            RejectReason.Busy.alias -> RejectReason.Busy
                            RejectReason.Cancel.alias -> RejectReason.Cancel
                            RejectReason.Decline.alias -> RejectReason.Decline
                            else -> RejectReason.Custom(alias = it)
                        }
                    },
                )
                call.fireEvent(
                    LocalCallRejectedPostEvent(
                        event.callCid,
                        event.createdAt,
                        event.call,
                        event.user,
                        event.type,
                        event.reason,
                    ),
                )
            }

            is LocalCallMissedEvent -> {
                scope.launch {
                    val newRejectedBySet = _rejectedBy.value.toMutableSet()
                    StreamVideo.instanceOrNull()?.let {
                        newRejectedBySet.add(it.user.id)
                    }
                    _rejectedBy.value = newRejectedBySet.toSet()
                    _ringingState.value = RingingState.RejectedByAll
                    call.leave(
                        CallLeaveReason.SdkDriven(
                            SdkCause.LOCAL_CALL_MISSED_EVENT,
                        ),
                    )

                    val activeCallExists = client.state.activeCall.value != null
                    if (activeCallExists) {
                        // Another call is active - just remove incoming notification
                        val streamCallId = StreamCallId(call.type, call.id)
                        NotificationManagerCompat.from(client.context)
                            .cancel(streamCallId.getNotificationId(NotificationType.Incoming))
                    } else {
                        // No other call - stop service
                        client.state.maybeStopForegroundService(call)
                    }
                }
            }

            is CallEndedEvent -> {
                cancelTimeout()
                updateFromResponse(event.call)
                _endedAt.value = OffsetDateTime.now(Clock.systemUTC())
                _endedByUser.value = event.user?.toUser()
                updateRingingState()
                call.leave(
                    CallLeaveReason.Backend(
                        cause = BackendCause.CALL_ENDED_EVENT,
                    ),
                ) // Call ended by backend
            }

            is CallEndedSfuEvent -> {
                _endedAt.value = OffsetDateTime.now(Clock.systemUTC())
                call.leave(
                    CallLeaveReason.Backend(
                        cause = BackendCause.CALL_ENDED_SFU_EVENT,
                    ),
                ) // Call ended by SFU
            }

            is CallMemberUpdatedEvent -> {
                getOrCreateMembers(event.members)
            }

            is CallMemberRemovedEvent -> {
                val newMembersMap = _members.value.toSortedMap()
                event.members.forEach {
                    newMembersMap.remove(it)
                }
                _members.value = newMembersMap
            }

            is CallCreatedEvent -> {
                // A delayed creation snapshot must not clear an already-hydrated session.
                val shouldApplyCall = _session.value == null ||
                    event.call.session != null ||
                    event.call.createdAt != _createdAt.value
                getOrCreateMembers(event.members, updateRingingState = !shouldApplyCall)
                if (shouldApplyCall) {
                    updateFromResponse(event.call)
                }
            }

            is CallRingEvent -> {
                // Populate members (including caller) before updateFromResponse so
                // updateRingingState runs once with both fresh members and the fresh
                // call/session/settings snapshot (never reading stale endedAt/acceptedBy).
                getOrCreateMembers(event.members, updateRingingState = false)

                val memberMap = _members.value.toSortedMap()
                if (!memberMap.contains(event.call.createdBy.id)) {
                    memberMap[event.call.createdBy.id] = MemberState(
                        user = event.call.createdBy.toUser(),
                        role = event.call.createdBy.role,
                        custom = emptyMap(),
                        createdAt = event.call.createdAt,
                        updatedAt = event.call.updatedAt,
                    )
                    _members.value = memberMap
                }

                updateFromResponse(event.call)
            }

            is CallUpdatedEvent -> {
                updateFromResponse(event.call)
                _capabilitiesByRole.value = event.capabilitiesByRole
            }

            is UpdatedCallPermissionsEvent -> {
                if (event.user.id == client.userId) {
                    _ownCapabilities.value = event.ownCapabilities
                    publishServerSnapshot()
                }
            }

            is ConnectedEvent -> {
                // this is handled by the client
            }

            is CustomVideoEvent -> {
                // safe to ignore, app level custom event
            }

            is HealthCheckEvent -> {
                // we don't do anything with this, handled by the socket
            }

            is PermissionRequestEvent -> {
                val newRequests = _permissionRequests.value.toMutableList()
                newRequests.add(PermissionRequest(call, event))
                _permissionRequests.value = newRequests
            }

            is CallMemberUpdatedPermissionEvent -> {
                _capabilitiesByRole.value = event.capabilitiesByRole
            }

            is CallMemberAddedEvent -> {
                getOrCreateMembers(event.members)
            }

            is CallReactionEvent -> {
                val reactions = _reactions.value.toMutableList()
                reactions.add(event.reaction)
                _reactions.value = reactions
                val user = event.reaction.user
                // get the participants for this user
                val userToSessionIdMap = userToSessionIdMap.value
                val sessionId = userToSessionIdMap[user.id]
                sessionId?.let {
                    val participant = getParticipantBySessionId(sessionId)
                    participant?.let {
                        val newReactions = participant._reactions.value.toMutableList()
                        val reaction = Reaction(
                            id = UUID.randomUUID().toString(),
                            response = event.reaction,
                            createdAt = System.currentTimeMillis(),
                        )
                        newReactions.add(reaction)
                        participant._reactions.value = newReactions
                    }
                }
            }

            is CallRecordingStartedEvent -> {
                _recording.value = true
                when (event.recordingType) {
                    CallRecordingStartedEvent.RecordingType.Individual ->
                        _individualRecording.value =
                            true

                    CallRecordingStartedEvent.RecordingType.Raw -> _rawRecording.value = true
                    CallRecordingStartedEvent.RecordingType.Composite -> _compositeRecording.value = true
                    else -> {}
                }
            }

            is CallRecordingStoppedEvent -> {
                when (event.recordingType) {
                    CallRecordingStoppedEvent.RecordingType.Individual ->
                        _individualRecording.value = false
                    CallRecordingStoppedEvent.RecordingType.Raw ->
                        _rawRecording.value = false
                    CallRecordingStoppedEvent.RecordingType.Composite ->
                        _compositeRecording.value = false
                    else -> {}
                }
                // Only set recording=false when ALL recording types are inactive
                _recording.value = _compositeRecording.value ||
                    _individualRecording.value ||
                    _rawRecording.value
            }

            is CallLiveStartedEvent -> {
                updateFromResponse(event.call)
            }

            is AudioLevelChangedEvent -> {
                event.levels.forEach { entry ->
                    val participant = getOrCreateParticipant(entry.key, entry.value.userId)
                    participant._speaking.value = entry.value.isSpeaking
                    participant.updateAudioLevel(entry.value.audioLevel)
                }

                _activeSpeakers.value = participants.value.filter { it.speaking.value }
                    .sortedByDescending { it.audioLevel.value }
            }

            is DominantSpeakerChangedEvent -> {
                val lastDominantSpeaker = dominantSpeaker.value
                val lastDominantSpeakerId = lastDominantSpeaker?.sessionId
                if (lastDominantSpeakerId != event.sessionId) {
                    val newSpeaker = getOrCreateParticipant(event.sessionId, event.userId)
                    newSpeaker._dominantSpeaker.value = true
                    _dominantSpeaker.value = newSpeaker
                    lastDominantSpeaker?._dominantSpeaker?.value = false
                }
            }

            is ConnectionQualityChangeEvent -> {
                event.updates.forEach { entry ->
                    val participant = getOrCreateParticipant(entry.session_id, entry.user_id)
                    participant._networkQuality.value =
                        NetworkQuality.fromConnectionQuality(entry.connection_quality)
                }
            }

            is ErrorEvent -> {
                _errors.value = errors.value + event
            }

            is SFUHealthCheckEvent -> {
                updateParticipantCounts(sfuHealthCheckEvent = event)
            }

            is ICETrickleEvent -> {
                // handled by ActiveSFUSession
            }

            is JoinCallResponseEvent -> {
                // time to update call state based on the join response
                updateFromJoinResponse(event)
                if (!isJoinAndRingInProgress.get()) {
                    updateRingingState()
                } else {
                    // The auto-drop timer may have committed TimeoutNoAnswer while this join
                    // response was in flight. That state is terminal. update retries, so a
                    // concurrent writer between the read and the write cannot drop the accept.
                    _ringingState.update { current ->
                        if (current == RingingState.TimeoutNoAnswer) {
                            current
                        } else {
                            RingingState.Outgoing(acceptedByCallee = true)
                        }
                    }
                }
                pinManager.setServerPins(
                    event.callState.pins.map {
                        PinUpdate(it.user_id, it.session_id)
                    },
                )
            }

            is ParticipantJoinedEvent -> {
                try {
                    if (participants.value.size < 8) {
                        getOrCreateParticipant(event.participant)
                        pinManager.onParticipantJoined(event)
                    } else {
                        pendingParticipantsJoined[event.participant.session_id] = Pair(event.participant, event.isPinned)
                        participantsUpdate.schedule(scope, participantsUpdateConfig) {
                            logger.d {
                                "[ParticipantJoinedEvent] #participants; #debounce; participants: ${participants.value.size}"
                            }
                            val pendingParticipants = pendingParticipantsJoined.values.map { it.first }.toList()
                            getOrCreateParticipants(pendingParticipants)
                            val pendingParticipantsWithPin = pendingParticipantsJoined.values.toList()
                            pinManager.onParticipantsJoined(pendingParticipantsWithPin)
                        }
                    }
                } catch (e: Exception) {
                    logger.e(e) {
                        "[ParticipantJoinedEvent] #participants; #debounce; Failed to debounce, processing as usual."
                    }
                    getOrCreateParticipant(event.participant)
                }
            }

            is ParticipantLeftEvent -> {
                safeCall { pendingParticipantsJoined.remove(event.participant.session_id) }
                val sessionId = event.participant.session_id
                removeParticipant(sessionId)

                // clean up - stop screen-sharing session if it was still running
                val current = _screenSharingSession.value
                if (current?.participant?.sessionId == sessionId) {
                    _screenSharingSession.value = null
                }

                pinManager.onParticipantLeft(sessionId)
            }

            is SubscriberOfferEvent -> {
                // handled by ActiveSFUSession
            }

            is TrackPublishedEvent -> {
                // handled by ActiveSFUSession
                val participant = getOrCreateParticipant(
                    event.sessionId,
                    event.userId,
                    source = event.participant?.source
                        ?: ParticipantSource.PARTICIPANT_SOURCE_WEBRTC_UNSPECIFIED,
                )
                if (event.trackType == TrackType.TRACK_TYPE_AUDIO) {
                    participant._audioEnabled.value = true
                } else if (event.trackType == TrackType.TRACK_TYPE_VIDEO) {
                    participant._videoEnabled.value = true
                } else if (event.trackType == TrackType.TRACK_TYPE_SCREEN_SHARE) {
                    // mark the screen share enabled
                    // create the _screenSharingSession
                    participant._screenSharingEnabled.value = true
                    _screenSharingSession.value = ScreenSharingSession(
                        participant,
                    )
                }
            }

            is TrackUnpublishedEvent -> {
                // handled by ActiveSFUSession
                val participant = getOrCreateParticipant(
                    event.sessionId,
                    event.userId,
                    source = event.participant?.source
                        ?: ParticipantSource.PARTICIPANT_SOURCE_WEBRTC_UNSPECIFIED,
                )
                if (event.trackType == TrackType.TRACK_TYPE_AUDIO) {
                    participant._audioEnabled.value = false
                } else if (event.trackType == TrackType.TRACK_TYPE_VIDEO) {
                    participant._videoEnabled.value = false
                } else if (event.trackType == TrackType.TRACK_TYPE_SCREEN_SHARE) {
                    // mark the screen share enabled
                    // create the _screenSharingSession
                    participant._screenSharingEnabled.value = false
                    val current = _screenSharingSession.value
                    if (current?.participant?.sessionId == participant.sessionId) {
                        _screenSharingSession.value = null
                    }
                }
            }

            is ConnectedEvent -> {
                // handled by socket
            }

            is CallSessionStartedEvent -> {
                event.call.session?.let { session ->
                    _session.value = session
                }
                updateFromResponse(event.call)
            }

            is CallSessionEndedEvent -> {
                _session.value = event.call.session
                updateFromResponse(event.call)
            }

            is CallSessionParticipantCountsUpdatedEvent -> {
                _session.value?.let {
                    _session.value = it.copy(
                        participantsCountByRole = event.participantsCountByRole,
                        anonymousParticipantCount = event.anonymousParticipantCount,
                    )
                }

                updateParticipantCounts(session = session.value)
            }

            is CallSessionParticipantLeftEvent -> {
                _session.value?.let { callSessionResponse ->
                    val newList = callSessionResponse.participants.toMutableList()
                    newList.removeIf { it.userSessionId == event.participant.userSessionId }

                    val newMap = callSessionResponse.participantsCountByRole.toMutableMap()
                    newMap.computeIfPresent(event.participant.role) { _, v -> maxOf(v - 1, 0) }
                        .also { if (it == 0) newMap.remove(event.participant.role) }

                    _session.value = callSessionResponse.copy(
                        participants = newList,
                        participantsCountByRole = newMap,
                    )
                }

                updateParticipantCounts(session = session.value)
            }

            is CallSessionParticipantJoinedEvent -> {
                _session.value?.let { callSessionResponse ->
                    val newList = callSessionResponse.participants.toMutableList()
                    val participant = CallParticipantResponse(
                        user = event.participant.user,
                        joinedAt = event.createdAt,
                        role = event.participant.user.role,
                        userSessionId = event.participant.userSessionId,
                    )
                    val newMap = callSessionResponse.participantsCountByRole.toMutableMap()
                    newMap.merge(event.participant.role, 1, Int::plus)

                    // It could happen that the backend delivers the same participant more than once.
                    // Once with the call.session_started event and once again with the
                    // call.session_participant_joined event. In this case,
                    // we should update the existing participant and prevent duplicating it.
                    val index = newList.indexOfFirst { user.id == event.participant.user.id }
                    if (index == -1) {
                        newList.add(participant)
                    } else {
                        newList[index] = participant
                    }

                    _session.value = callSessionResponse.copy(
                        participants = newList,
                        participantsCountByRole = newMap,
                    )
                }

                updateParticipantCounts(session = session.value)
                updateRingingState()
            }

            is CallTranscriptionStartedEvent -> {
                _transcribing.value = true
            }

            is CallTranscriptionStoppedEvent -> {
                _transcribing.value = false
            }

            is CallTranscriptionFailedEvent -> {
                _transcribing.value = false
            }

            is CallClosedCaptionsStartedEvent,
            is ClosedCaptionEvent,
            is CallClosedCaptionsStoppedEvent,
            -> closedCaptionManager.handleEvent(event)

            is CallModerationBlurEvent -> {
                scope.launch {
                    val callServiceConfig = StreamVideo.instanceOrNull()?.state?.callConfigRegistry?.get(call.type) ?: CallServiceConfig()
                    if (callServiceConfig.moderationConfig.videoModerationConfig.enable) {
                        call.state.moderationManager.applyVideoModeration()
                        delay(callServiceConfig.moderationConfig.videoModerationConfig.blurDuration)
                        call.state.moderationManager.clearVideoModeration()
                    }
                }
            }
        }
    }

    /**
     * A reject whose reason is [REJECT_REASON_TIMEOUT] is [RingingState.TimeoutNoAnswer].
     * Any other reason, including none, is [RingingState.RejectedByAll].
     *
     * This does not consult the current ringing state. [updateRingingState] returns before
     * it gets here once the state is already [RingingState.TimeoutNoAnswer], and a
     * [RingingState.RejectedByAll] stays put. The one exception is a timeout reject that
     * arrives after [CallEndedEvent]: that event has no reason, so it publishes
     * [RingingState.RejectedByAll], and the timeout reject is then allowed back in.
     * A reject-by-all while the call is still up is not that exception.
     */
    private fun timeoutOrRejected(rejectReason: RejectReason?): RingingState {
        return if (rejectReason?.alias == REJECT_REASON_TIMEOUT) {
            RingingState.TimeoutNoAnswer
        } else {
            RingingState.RejectedByAll
        }
    }

    /**
     * Ringing state this recompute is allowed to act on.
     *
     * The auto-drop timer publishes [RingingState.TimeoutNoAnswer] on another thread. Read this
     * once and keep the value for both the terminal-state return and the decision to arm another
     * timer. A second read can observe that timeout after the first missed it, treat the ring as
     * a new outgoing or incoming call, and start another timer until leave() runs after the
     * reject round trip.
     */
    private fun currentRingingState(): RingingState = _ringingState.value

    internal fun updateRingingState(rejectReason: RejectReason? = null) {
        when (ringingState.value) {
            RingingState.TimeoutNoAnswer -> return
            RingingState.RejectedByAll -> {
                // Only a timeout reject after CallEndedEvent may replace RejectedByAll.
                // A decline records selfRejectAlias. Reject-by-all and creator cancel do not,
                // and they have not ended the call, so they must stay RejectedByAll.
                val timeoutAfterEnded =
                    rejectReason?.alias == REJECT_REASON_TIMEOUT &&
                        selfRejectAlias == null &&
                        _endedAt.value != null
                if (!timeoutAfterEnded) {
                    return
                }
            }

            else -> {}
        }

        // this is only true when we are in the session (we have accepted/joined the call)
        val rejectedBy = _rejectedBy.value
        val isRejectedByMe = _rejectedBy.value.contains(client.userId)
        val acceptedBy = _acceptedBy.value
        val isAcceptedByMe = _acceptedBy.value.contains(client.userId)
        val createdBy = _createdBy.value
        val hasActiveCall =
            client.state.activeCall.value != null && client.state.activeCall.value?.id == call.id
        val hasRingingCall =
            client.state.ringingCall.value != null && client.state.ringingCall.value?.id == call.id
        val userIsParticipant =
            _session.value?.participants?.find { it.user.id == client.userId } != null
        val outgoingMemberIds = _members.value.keys.filter { it != client.userId }
        val isCreator = createdBy?.id == client.userId
        val allOutgoingMembersRejected =
            isCreator &&
                outgoingMemberIds.isNotEmpty() &&
                outgoingMemberIds.all { it in rejectedBy } &&
                acceptedBy.isEmpty()
        val isCallEnded: Boolean = _endedAt.value != null

        ringingLogger.d { "Current: ${_ringingState.value}, call_id: ${call.cid}" }

        val ringingStateLogs = arrayListOf(
            ("acceptedByMe: $isAcceptedByMe"),
            ("isRejectedByMe: $isRejectedByMe"),
            ("rejectReason: $rejectReason"),
            ("hasActiveCall: $hasActiveCall"),
            ("hasRingingCall: $hasRingingCall"),
            ("userIsParticipant: $userIsParticipant"),
            ("isCallEnded: $isCallEnded"),
        ).joinToString("") { it + "\n" }

        ringingLogger.d { "call_id: ${call.cid}, Flags: $ringingStateLogs" }

        // no members - call is empty, we can join
        val state: RingingState = if (hasActiveCall && !isJoinAndRingInProgress.get()) {
            /**
             * Normal join, not joinAndRing
             */
            cancelTimeout()
            RingingState.Active
        } else if (hasRingingCall && isCallEnded) {
            cancelTimeout()
            // call.ended has no reject reason. A timeout is TimeoutNoAnswer only when this
            // call was given that reason; otherwise the ring ended as RejectedByAll.
            timeoutOrRejected(rejectReason)
        } else if (isRejectedByMe) {
            call.leave(
                CallLeaveReason.UserAction(
                    UserActionCause.REJECTED_BY_SELF,
                    message = "updateRingingState-rejected-self",
                ),
            ) // User rejected the call
            cancelTimeout()
            // The local auto-drop rejects as this user with reason "timeout". That used to
            // take this branch and report RejectedByAll before the timeout reason was read.
            selfRejectAlias = rejectReason?.alias
            timeoutOrRejected(rejectReason)
        } else if (allOutgoingMembersRejected ||
            (rejectedBy.contains(createdBy?.id) && hasRingingCall)
        ) {
            call.leave(CallLeaveReason.SdkDriven(cause = SdkCause.REJECTED_BY_ALL))
            cancelTimeout()
            timeoutOrRejected(rejectReason)
        } else if (hasRingingCall && createdBy?.id != client.userId) {
            // Member list is not empty, it's not rejected - it's an incoming call
            // If it's already accepted by me then we are in an Active call
            if (userIsParticipant) {
                cancelTimeout()
                RingingState.Active
            } else {
                RingingState.Incoming(acceptedByMe = isAcceptedByMe)
            }
        } else if (hasRingingCall && createdBy?.id == client.userId) {
            // The call is created by us
            ringingLogger.d { "acceptedBy: $acceptedBy, userIsParticipant: $userIsParticipant" }
            if (acceptedBy.isEmpty()) {
                // no one accepted the call
                RingingState.Outgoing(acceptedByCallee = false)
            } else if (!userIsParticipant) {
                // someone already accepted the call, but it's not us (client needs to do call.join)
                RingingState.Outgoing(acceptedByCallee = true)
            } else {
                /**
                 * Executed when the callee accepts a join-and-ring call.
                 * Call is accepted and we are already in the call
                 */
                isJoinAndRingInProgress.set(false)
                cancelTimeout()
                RingingState.Active
            }
        } else {
            if (_ringingState.value is RingingState.Incoming && !acceptedOnThisDevice) {
                RingingState.TimeoutNoAnswer
            } else if (isJoinAndRingInProgress.get() && _ringingState.value is RingingState.Outgoing) {
                // During join-and-ring the SFU join sets Outgoing before the ring request has
                // registered this call in client.state.ringingCall, so hasRingingCall is still
                // false here. Falling back to Idle would hide the outgoing ringing UI.
                _ringingState.value
            } else {
                RingingState.Idle
            }
        }

        // One read for the terminal check and the arming decision. See currentRingingState.
        val ringingNow = currentRingingState()
        if (ringingNow == RingingState.TimeoutNoAnswer &&
            state != RingingState.TimeoutNoAnswer
        ) {
            activeStateGate.cleanup()
            return
        }

        if (ringingNow != state) {
            ringingLogger.d { "Updating ringing state $ringingNow -> $state" }

            // handle the auto-cancel for outgoing ringing calls
            if (state is RingingState.Outgoing && !state.acceptedByCallee) {
                startRingingTimer()
                startRingStatePolling()
            } else if (state is RingingState.Outgoing) {
                // Accepted, join in flight. The ring is not settled until we are in the call:
                // a join can fail, and disarming here would leave an accepted ring with no
                // watchdog and no reader, so nothing would ever resolve it. Both keep running
                // on their original deadlines - re-arming them would hand the ring a second
                // full window - and the next poll retries the join.
            } else if (state is RingingState.Incoming && !state.acceptedByMe) {
                startRingingTimer()
            } else {
                cancelTimeout()
                call.stopRingStatePolling()
            }

            // stop the call ringing timer if it's running
        }
        ringingLogger.d { "Update: $state" }

        if (state is RingingState.Active) {
            activeStateGate.awaitAndTransition(
                ringingState.value,
                call,
                interceptorProvider = {
                    callJoinInterceptorProvider?.invoke() ?: callJoinInterceptor
                },
            ) {
                // Same race as the synchronous publish above: the timer can commit during
                // the wait for the publisher connection. Any other lost race still becomes Active.
                val current = _ringingState.value
                val timedOut = current == RingingState.TimeoutNoAnswer ||
                    (
                        !_ringingState.compareAndSet(current, state) &&
                            _ringingState.value == RingingState.TimeoutNoAnswer
                        )
                if (timedOut) {
                    activeStateGate.cleanup()
                    return@awaitAndTransition
                }
                if (_ringingState.value != state) {
                    _ringingState.value = state
                }
                activeStateGate.cleanup()
                callJoinInterceptor = null
                callJoinInterceptorProvider = null
            }
        } else {
            val current = _ringingState.value
            val timedOut =
                current == RingingState.TimeoutNoAnswer && state != RingingState.TimeoutNoAnswer
            if (!timedOut) {
                if (state is RingingState.Outgoing || state is RingingState.Incoming) {
                    selfRejectAlias = null
                }
                val published = _ringingState.compareAndSet(current, state)
                // A timeout that won the race stays. Anything else is still published, which
                // is what this recompute decided before the timer existed as a writer.
                if (!published && _ringingState.value != RingingState.TimeoutNoAnswer) {
                    _ringingState.value = state
                }
            }
            activeStateGate.cleanup()
        }
        previousRingingStates.add(state)
    }

    /**
     * Applies a polled ring state, reaching the same outcome a dropped ring event would have:
     * - Ignores responses whose [GetCallRingStateResponse.sessionId] does not match the current
     *   active session.
     * - When the call no longer has a current session (e.g. a server snapshot cleared it after
     *   the ring ended while [io.getstream.video.android.core.ringing.RingStatePoller] was still
     *   polling its latched session id), still records `endedAt` so the ring resolves, without
     *   resurrecting stale `acceptedBy`/`rejectedBy` sets.
     * - When the session matches, symmetrically merges `acceptedBy`, `rejectedBy`, and `missedBy`
     *   into the current session (keeping existing WebSocket timestamps when both sides know a
     *   user) so an in-flight poll never narrows what was already learned over WebSocket.
     */
    internal fun updateFromRingState(ringState: GetCallRingStateResponse) {
        val currentSession = _session.value
        if (currentSession != null && currentSession.id != ringState.sessionId) {
            return
        }

        // Checked before the accept maps: a ring that was accepted and then ended must not be
        // joined, and updateRingingState reads _endedAt to reach that conclusion.
        val endedAt = ringState.callEndedAt ?: ringState.sessionEndedAt
        if (endedAt != null && _endedAt.value == null) {
            _endedAt.value = endedAt
        }

        if (currentSession != null) {
            // Keeps the existing timestamp when both sides know the user (Kotlin's `+` prefers RHS).
            val updatedSession = currentSession.copy(
                acceptedBy = ringState.acceptedBy + currentSession.acceptedBy,
                rejectedBy = ringState.rejectedBy + currentSession.rejectedBy,
                missedBy = ringState.missedBy + currentSession.missedBy,
                endedAt = currentSession.endedAt ?: ringState.sessionEndedAt ?: ringState.callEndedAt,
            )
            _session.value = updatedSession
            _acceptedBy.value = _acceptedBy.value + updatedSession.acceptedBy.keys
            _rejectedBy.value = _rejectedBy.value + updatedSession.rejectedBy.keys
        } else if (endedAt == null) {
            return
        }

        updateRingingState()
        joinAcceptedOutgoingCall(RingJoinSource.PollApi)
    }

    /**
     * Joins an outgoing call that a callee has accepted, if that is what the current state says.
     *
     * Shared by the `call.accepted` handler and the ring-state poller: one arrives at the outcome
     * from a websocket event and the other from a polled read, and both must act on it identically.
     * It reads only state, never an event payload, so the decision cannot drift between them.
     *
     * Acting twice is prevented by [autoJoiningCall] and the active-call check rather than by
     * de-duplicating the trigger, so a polled accept arriving alongside a live one is harmless.
     *
     * @return true when a join was started by this call.
     */
    internal fun joinAcceptedOutgoingCall(source: RingJoinSource): Boolean {
        val ringingState = _ringingState.value
        val shouldJoin = ringingState is RingingState.Outgoing &&
            ringingState.acceptedByCallee &&
            _acceptedBy.value.none { it == client.userId } &&
            client.state.activeCall.value == null &&
            autoJoiningCall == null

        if (!shouldJoin) return false

        call.setJoinSource(source)
        autoJoiningCall = scope.launch {
            // errors are handled inside the join function
            val joinResult = call.join()
            autoJoiningCall = null

            // Being in the call is what ends the outgoing ringing UI, but the state machine only
            // reads that fact when something calls it, and joining does not. With a live socket a
            // coordinator event recomputes it within milliseconds, which is why this has never
            // shown. Polling runs precisely when no such event is coming, so without this the
            // caller keeps the ringing screen up while already publishing, until the socket
            // reconnects. Recomputed after the join rather than when the call is marked active,
            // so the transition follows a call we are actually in.
            if (joinResult is Result.Success) {
                updateRingingState()
            }
        }
        return true
    }

    @InternalStreamVideoApi
    fun cancelTimeout() {
        ringingTimerJob?.cancel()
        ringingTimerJob = null
    }

    private fun updateFromJoinResponse(event: JoinCallResponseEvent) {
        // update the participant count
        _participantCounts.value = event.participantCount
        // creates the participants
        val participantStates = event.callState.participants.map {
            getOrCreateParticipant(it)
        }
        upsertParticipants(participantStates)
    }

    private fun updateParticipantCounts(
        session: CallSessionResponse? = null,
        sfuHealthCheckEvent: SFUHealthCheckEvent? = null,
    ) {
        // Once we're in the call, the SFU health check is the single source of truth for
        // participant counts. Coordinator session snapshots (counts_updated, participant_joined/left,
        // and any event carrying a CallSessionResponse) carry a smaller, stale view at scale and
        // must NOT clobber the SFU value — that produces wild fluctuations in livestreams.
        // An HLS viewer has no SFU, so the coordinator stays its only source.
        if (sfuHealthCheckEvent != null) {
            _participantCounts.value = sfuHealthCheckEvent.participantCount
        } else if (session != null && (!isInCall() || _playbackType.value is PlaybackType.Hls)) {
            val byRoleCount = session.participantsCountByRole.values.sum()
            val nonAnonymous = maxOf(byRoleCount, session.participants.size)
            _participantCounts.value = ParticipantCount(
                total = session.anonymousParticipantCount + nonAnonymous,
                anonymous = session.anonymousParticipantCount,
            )
        }
    }

    private fun isInCall(): Boolean = when (connection.value) {
        is RealtimeConnection.Joined,
        is RealtimeConnection.Connected,
        is RealtimeConnection.Reconnecting,
        is RealtimeConnection.Migrating,
        -> true
        else -> false
    }

    fun markSpeakingAsMuted() {
        _speakingWhileMuted.value = true
        speakingWhileMutedResetJob?.cancel()
        speakingWhileMutedResetJob = scope.launch {
            delay(2000)
            _speakingWhileMuted.value = false
        }
    }

    /**
     * Arms ring-state polling for an outgoing ring, bounded by the same timeout that drives the
     * local auto-drop so a poll can never resolve a ring the timer has already given up on.
     *
     * Both values are passed as reads rather than values: an outgoing ring reaches this point
     * before the ring response has necessarily populated the session, and settings may land just
     * as late. The poller latches the first session id it sees and keeps it, so a call that later
     * ends — clearing its current session — is still readable.
     */
    private fun startRingStatePolling() {
        call.ringStatePoller.start(
            callSessionId = { _session.value?.id },
            // The caller's own auto-drop ends the ring, so polling is bounded by it and always
            // resolves first. An app that leaves it unset still bounds the ring by the missed
            // call timeout, which is then the window to read within.
            ringTimeoutMs = {
                settings.value?.ring?.let { ring ->
                    (
                        ring.autoCancelTimeoutMs.takeIf { it > 0 }
                            ?: ring.missedCallTimeoutMs
                        ).toLong()
                }
            },
        )
    }

    private fun startRingingTimer() {
        ringingTimerJob?.cancel()
        ringingTimerJob = UserScope(ClientScope()).launch {
            val autoCancelTimeout = settings.value?.ring?.autoCancelTimeoutMs

            if (autoCancelTimeout != null && autoCancelTimeout > 0) {
                delay(autoCancelTimeout.toLong())

                // Re-read at the deadline. A recompute may already have moved the ring on.
                val ringingState = _ringingState.value
                val stillRinging = ringingState is RingingState.Outgoing ||
                    (ringingState is RingingState.Incoming && client.state.activeCall.value == null)
                if (stillRinging) {
                    // Reaching the deadline on an accepted ring means our own join never
                    // landed, not that nobody answered. The callee is in the call, and a
                    // timeout reject from the caller cancels the ring for them, so give up
                    // locally rather than ending a call somebody is already in.
                    val acceptedByCallee =
                        ringingState is RingingState.Outgoing && ringingState.acceptedByCallee
                    if (acceptedByCallee) {
                        // State can change on another thread after the read above. Leave only
                        // while this is still that accepted outgoing ring.
                        if (_ringingState.compareAndSet(ringingState, ringingState)) {
                            isJoinAndRingInProgress.set(false)
                            logger.w { "[startRingingTimer] accepted but never joined, leaving without rejecting" }
                            call.leave(
                                CallLeaveReason.SdkDriven(
                                    cause = SdkCause.RING_TIMEOUT,
                                    message = "Outgoing call was accepted but never joined",
                                ),
                            )
                        }
                    } else if (_ringingState.compareAndSet(ringingState, RingingState.TimeoutNoAnswer)) {
                        // reject() returns when the HTTP call finishes. call.rejected is
                        // applied from the socket after that, and call.ended can be handled
                        // first. Publishing TimeoutNoAnswer before the request means that
                        // recompute returns immediately instead of becoming RejectedByAll.
                        // The follow-up is its own job: call.ended cancels this timer, so
                        // this flag is cleared only after the timeout publish wins.
                        isJoinAndRingInProgress.set(false)
                        ringingLogger.d {
                            "Updating ringing state $ringingState -> ${RingingState.TimeoutNoAnswer}"
                        }
                        previousRingingStates.add(RingingState.TimeoutNoAnswer)
                        call.stopRingStatePolling()
                        val leaveMessage = when (ringingState) {
                            is RingingState.Outgoing -> "Outgoing call timed out with no answer"
                            else -> "Incoming call timed out with no answer"
                        }
                        UserScope(ClientScope()).launch {
                            try {
                                call.reject(
                                    reason = RejectReason.Custom(alias = REJECT_REASON_TIMEOUT),
                                )
                            } finally {
                                call.leave(
                                    CallLeaveReason.SdkDriven(
                                        cause = SdkCause.RING_TIMEOUT,
                                        message = leaveMessage,
                                    ),
                                )
                            }
                        }
                    }
                }
            } else {
                logger.w { "[startRingingTimer] No autoCancelTimeoutMs set - call ring with no timeout" }
            }
        }
    }

    internal fun removeParticipant(sessionId: String) {
        internalParticipants.remove(sessionId)
        _participants.value = HashMap(internalParticipants)
    }

    public fun upsertParticipants(participants: List<ParticipantState>) {
        val screensharing = mutableListOf<ParticipantState>()
        participants.forEach {
            internalParticipants[it.sessionId] = it

            if (it.screenSharingEnabled.value) {
                screensharing.add(it)
            }
        }
        _participants.value = HashMap(internalParticipants)

        if (screensharing.isNotEmpty()) {
            _screenSharingSession.value = ScreenSharingSession(
                screensharing[0],
            )
        }
    }

    private fun getOrCreateParticipants(participants: List<Participant>): List<ParticipantState> {
        // get or create the participant and update them
        val participantStates = participants.map {
            val participantState = getOrCreateParticipant(
                it.session_id,
                it.user_id,
                false,
                it.source,
            )
            participantState.updateFromParticipantInfo(it)
            participantState
        }

        upsertParticipants(participantStates)
        return participantStates
    }

    internal fun getOrCreateParticipant(participant: Participant): ParticipantState {
        if (participant.session_id.isEmpty()) {
            // Empty session ID is technically allowed but should not happen.
            logger.w { "A user [id:${participant.user_id}] is in the call with empty session_id" }
        }

        val participantState = getOrCreateParticipant(
            participant.session_id,
            participant.user_id,
            false,
            participant.source,
        )
        participantState.updateFromParticipantInfo(participant)

        upsertParticipants(listOf(participantState))

        return participantState
    }

    fun getOrCreateParticipant(
        sessionId: String,
        userId: String,
        updateFlow: Boolean = false,
        source: ParticipantSource = ParticipantSource.PARTICIPANT_SOURCE_WEBRTC_UNSPECIFIED,
    ): ParticipantState {
        val participantState = if (internalParticipants.containsKey(sessionId)) {
            internalParticipants[sessionId]!!
        } else {
            ParticipantState(
                sessionId = sessionId,
                scope = scope,
                callActions = callActions,
                initialUserId = userId,
                source = source,
            )
        }
        if (updateFlow) {
            upsertParticipants(listOf(participantState))
        }
        return participantState
    }

    internal fun getOrCreateMembers(
        members: List<MemberResponse>,
        updateRingingState: Boolean = true,
    ) {
        val memberMap = _members.value.toSortedMap()

        members.forEach {
            val userId = it.user.id
            if (!memberMap.contains(userId)) {
                memberMap[userId] = it.toMemberState()
            }
        }
        _members.value = memberMap

        if (updateRingingState) {
            updateRingingState()
        }
    }

    fun getParticipantBySessionId(sessionId: String): ParticipantState? {
        return internalParticipants[sessionId]
    }

    fun updateParticipant(participant: ParticipantState) {
        internalParticipants[participant.sessionId] = participant
        _participants.value = HashMap(internalParticipants)
    }

    fun clearParticipants() {
        internalParticipants.clear()
        _participants.value = HashMap(internalParticipants)
    }

    fun updateFromResponse(response: CallResponse) {
        applyCallResponse(response)
        publishServerSnapshot()
    }

    private fun applyCallResponse(response: CallResponse) {
        _backstage.value = response.backstage
        _blockedUserIds.value = response.blockedUserIds
        _egress.value = response.egress
        _broadcasting.value = response.egress.broadcasting
        val previousSession = _session.value
        val newSession = response.session
        val mergedSession = newSession?.let { mergeSessionSnapshot(previousSession, it) }
        val serverRejectedBy = newSession?.rejectedBy?.keys?.toSet() ?: emptySet()
        val serverAcceptedBy = newSession?.acceptedBy?.keys?.toSet() ?: emptySet()
        if (newSession != null && newSession.id == previousSession?.id) {
            // Same session: merge symmetrically so an in-flight call.get()/join() snapshot
            // requested before a WebSocket accept/reject never drops what already arrived.
            // A user the snapshot lists on only one side is removed from the other, so a
            // missed accept-after-reject can still be corrected by the next snapshot.
            val acceptedOnly = serverAcceptedBy - serverRejectedBy
            val rejectedOnly = serverRejectedBy - serverAcceptedBy
            _rejectedBy.value = (_rejectedBy.value + serverRejectedBy) - acceptedOnly
            _acceptedBy.value = (_acceptedBy.value + serverAcceptedBy) - rejectedOnly
        } else {
            // New or cleared session: replace both sets symmetrically so prior-session entries
            // never leak into a fresh ring attempt.
            _rejectedBy.value = serverRejectedBy
            _acceptedBy.value = serverAcceptedBy
        }
        _session.value = mergedSession
        _createdAt.value = response.createdAt
        _updatedAt.value = response.updatedAt
        _endedAt.value = response.endedAt
        _startsAt.value = response.startsAt
        _createdBy.value = response.createdBy.toUser()
        _custom.value = response.custom
        _ingress.value = response.ingress
        _recording.value = response.recording
        _settings.value = response.settings
        _transcribing.value = response.transcribing
        _team.value = response.team
        _thumbnail.value = response.thumbnails?.imageUrl
        didUpdateSession(mergedSession)

        updateRingingState()
        closedCaptionManager.handleCallUpdate(response)
    }

    /**
     * Merges an incoming [CallSessionResponse] into [previous] when both belong to the same
     * session so an out-of-order event or in-flight HTTP response never narrows the `session`
     * snapshot's `acceptedBy`, `rejectedBy`, or `missedBy` maps.
     */
    private fun mergeSessionSnapshot(
        previous: CallSessionResponse?,
        incoming: CallSessionResponse,
        clearAcceptedUserId: String? = null,
        clearRejectedUserId: String? = null,
    ): CallSessionResponse {
        val prior = previous?.takeIf { it.id == incoming.id }
        val baseAccepted = if (prior != null) {
            incoming.acceptedBy + prior.acceptedBy
        } else {
            incoming.acceptedBy
        }
        val baseRejected = if (prior != null) {
            incoming.rejectedBy + prior.rejectedBy
        } else {
            incoming.rejectedBy
        }
        val acceptedOnly = if (prior != null) incoming.acceptedBy.keys - incoming.rejectedBy.keys else emptySet()
        val rejectedOnly = if (prior != null) incoming.rejectedBy.keys - incoming.acceptedBy.keys else emptySet()
        val baseMissed = if (prior != null) {
            incoming.missedBy + prior.missedBy
        } else {
            incoming.missedBy
        }
        val endedAt = if (prior != null) {
            prior.endedAt ?: incoming.endedAt
        } else {
            incoming.endedAt
        }
        return incoming.copy(
            acceptedBy = (if (clearAcceptedUserId != null) baseAccepted - clearAcceptedUserId else baseAccepted) -
                rejectedOnly,
            rejectedBy = (if (clearRejectedUserId != null) baseRejected - clearRejectedUserId else baseRejected) -
                acceptedOnly,
            missedBy = baseMissed,
            endedAt = endedAt,
        )
    }

    /**
     * Called after session changes
     */
    private fun didUpdateSession(newSession: CallSessionResponse?) {
        _session.value = newSession

        if (newSession?.startedAt != null) {
            _startedAt.value = newSession.startedAt
        } else if (newSession?.liveStartedAt != null) {
            _startedAt.value = newSession.liveStartedAt
        }

        if (newSession?.liveEndedAt != null) {
            _endedAt.value = newSession.liveEndedAt
        }
        // Also unify participant counts if needed:
        updateParticipantCounts(session = newSession)
    }

    fun updateFromResponse(response: GetOrCreateCallResponse) {
        // Set only when this request rang the members (`ring = true`).
        updateRingId(response.ringId)
        getOrCreateMembers(response.members, updateRingingState = false)
        _ownCapabilities.value = response.ownCapabilities
        applyCallResponse(response.call)
        publishServerSnapshot()
    }

    private fun updateFromResponse(members: List<MemberResponse>) {
        getOrCreateMembers(members)
    }

    fun updateFromResponse(response: UpdateCallResponse) {
        getOrCreateMembers(response.members, updateRingingState = false)
        _ownCapabilities.value = response.ownCapabilities
        applyCallResponse(response.call)
        publishServerSnapshot()
    }

    fun updateFromResponse(response: GetCallResponse) {
        getOrCreateMembers(response.members, updateRingingState = false)
        _ownCapabilities.value = response.ownCapabilities
        applyCallResponse(response.call)
        publishServerSnapshot()
    }

    fun updateFromResponse(response: JoinCallResponse) {
        // Set only when this join rang the members (`ring = true`).
        updateRingId(response.ringId)
        _ownCapabilities.value = response.ownCapabilities
        getOrCreateMembers(response.members, updateRingingState = false)
        applyCallResponse(response.call)
        publishServerSnapshot()
    }

    /** The response to `ring(RingCallRequest)` carries only the id of the ring it sent. */
    internal fun updateFromResponse(response: RingCallResponse) {
        updateRingId(response.ringId)
    }

    fun getMember(userId: String): MemberState? {
        return _members.value[userId]
    }

    fun updateFromResponse(callData: CallStateResponseFields) {
        getOrCreateMembers(callData.members, updateRingingState = false)
        _ownCapabilities.value = callData.ownCapabilities
        applyCallResponse(callData.call)
        publishServerSnapshot()
    }

    fun updateFromResponse(it: QueryCallMembersResponse) {
        updateFromResponse(it.members)
    }

    fun pin(userId: String, sessionId: String) {
        pinManager.pin(userId, sessionId)
    }

    fun unpin(sessionId: String) {
        pinManager.unpin(sessionId)
    }

    fun updateFromResponse(result: StopLiveResponse) {
        updateFromResponse(result.call)
    }

    fun updateFromResponse(result: GoLiveResponse) {
        updateFromResponse(result.call)
    }

    fun updateFromResponse(response: StartHLSBroadcastingResponse) {
        val curEgress = _egress.value
        logger.d { "[updateFromResponse] response: $response, curEgress: $curEgress" }
        val newEgress = curEgress?.copy(
            broadcasting = true,
            hls = curEgress.hls?.copy(
                playlistUrl = response.playlistUrl,
            ) ?: EgressHLSResponse(playlistUrl = response.playlistUrl, ""),
        ) ?: EgressResponse(
            broadcasting = true,
            rtmps = emptyList(),
            hls = EgressHLSResponse(playlistUrl = response.playlistUrl, ""),
        )
        logger.v { "[updateFromResponse] newEgress: $newEgress" }
        _egress.value = newEgress
        _broadcasting.value = true
    }

    internal var isJoinAndRingInProgress = AtomicBoolean(false)

    internal fun toggleJoinAndRingProgress(stopped: Boolean) {
        isJoinAndRingInProgress.set(stopped)
    }

    /**
     * Update participants visibility on the UI.
     *
     * @param sessionId the session ID of the participant.
     * @param visibilityOnScreenState the visibility state.
     *
     * @see VisibilityOnScreenState
     * @see CallState.updateParticipantVisibilityFlow
     */
    fun updateParticipantVisibility(
        sessionId: String,
        visibilityOnScreenState: VisibilityOnScreenState,
    ) {
        internalParticipants[sessionId]?._visibleOnScreen?.value = visibilityOnScreenState
        _participants.value = HashMap(internalParticipants)
    }

    /**
     * Set a flow to update the participants visibility.
     * The flow should emit lists with currently visible participant session IDs.
     *
     * Note: If you pass null to the parameter it will just cancel the currently observing flow.
     *
     * E.g. Grid visible items info can be used to update the [CallState]
     * ```
     * val gridState = rememberLazyGridState()
     * val updateFlow = snapshotFlow {
     *      gridState.layoutInfo.visibleItemsInfo.map {
     *          it.key // Assuming keys are sessionId
     *      }
     * }
     *
     * call.state.updateParticipantVisibilityFlow(updateFlow)
     * ```
     *
     * @param flow a flow that emits updates with list of visible participants.
     *
     * @see CallState.updateParticipantVisibility
     */
    fun updateParticipantVisibilityFlow(flow: Flow<List<String>>?) {
        // Cancel any previous job.
        participantsVisibilityMonitor?.cancel()

        if (flow != null) {
            participantsVisibilityMonitor = scope.launch {
                flow.collectLatest { visibleParticipantIds ->
                    internalParticipants.forEach {
                        if (visibleParticipantIds.contains(it.key)) {
                            // If participant is in the lists its visible
                            it.value._visibleOnScreen.value = VisibilityOnScreenState.VISIBLE
                        } else {
                            // Participant is not in the list, thus invisible
                            it.value._visibleOnScreen.value = VisibilityOnScreenState.INVISIBLE
                        }
                    }
                    _participants.value = HashMap(internalParticipants)
                }
            }
        }
    }

    fun replaceParticipants(participants: List<ParticipantState>) {
        internalParticipants.clear()
        participants.forEach { participant ->
            internalParticipants[participant.sessionId] = participant
        }
        _participants.value = HashMap(internalParticipants)

        val screensharing = mutableListOf<ParticipantState>()
        participants.forEach {
            if (it.screenSharingEnabled.value) {
                screensharing.add(it)
            }
        }
        _screenSharingSession.value = if (screensharing.isNotEmpty()) {
            ScreenSharingSession(
                screensharing[0],
            )
        } else {
            null
        }
    }

    fun updateRejectedBy(userId: Set<String>) {
        _rejectedBy.value = userId
    }

    fun updateRejectActionBundle(bundle: Bundle) {
        _rejectActionBundle.value = bundle
    }

    @Deprecated("Use updateNotification(Int, Notification) instead")
    fun updateNotification(notification: Notification) {
        atomicNotification.set(notification)
    }

    fun updateNotification(notificationId: Int, notification: Notification) {
        this._notificationIdFlow.value = notificationId
        this.atomicNotification.set(notification)
    }

    internal fun updateIncomingRingtoneOwner(incomingRingtoneOwner: IncomingRingtoneOwner) {
        this.incomingRingtoneOwner.value = incomingRingtoneOwner
    }

    @InternalStreamVideoApi
    fun setOwnCapabilities(ownCapability: List<OwnCapability>) {
        this._ownCapabilities.value = ownCapability
        publishServerSnapshot()
    }

    /**
     * [RingingState.Incoming] and [RingingState.Outgoing] are intentionally not observed.
     * In Android Telecom, hold states are only applicable once a call is active (answered).
     */
    private fun observeTelecomHold(repo: JetpackTelecomRepository) {
        telecomHoldObserverJob?.cancel()

        telecomHoldObserverJob = scope.launch(DispatcherProvider.Default) {
            repo.currentCall
                .map { (it as? TelecomCall.Registered)?.isOnHold == true }
                .distinctUntilChanged()
                .filter { it }
                .collect { _ ->
                    when (ringingState.value) {
                        is RingingState.Active -> {
                            call.leave(CallLeaveReason.SdkDriven(cause = SdkCause.CALL_ON_HOLD))
                        }
                        else -> {}
                    }
                }
        }
    }

    internal fun cleanup() {
        previousRingingStates.clear()
        _hlsPlaybackState.value = null
        _hlsPlaybackError.value = null
        outgoingTelecomRegistration?.complete(false)
        outgoingTelecomRegistration = null
        activeStateGate.cleanup()
        cancelTimeout()
        callJoinInterceptor = null
        callJoinInterceptorProvider = null
    }

    internal fun updateServiceRoute(route: ServiceRoute) {
        _serviceRoute.value = route
    }
}

private fun MemberResponse.toMemberState(): MemberState {
    return MemberState(
        user = user.toUser(),
        custom = custom,
        role = role,
        createdAt = createdAt,
        updatedAt = updatedAt,
        deletedAt = deletedAt,
    )
}

private const val REJECT_REASON_TIMEOUT = "timeout"
private const val OUTGOING_TELECOM_REGISTRATION_TIMEOUT_MS = 1_500L
