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

package io.getstream.video.android.core.call.connection

import androidx.annotation.VisibleForTesting
import io.getstream.result.flatMap
import io.getstream.result.onErrorSuspend
import io.getstream.video.android.core.ParticipantState
import io.getstream.video.android.core.api.SignalServerService
import io.getstream.video.android.core.call.TrackDimensions
import io.getstream.video.android.core.call.components.IncomingAudioPreference
import io.getstream.video.android.core.call.connection.job.RestartIceJobDelegate
import io.getstream.video.android.core.call.connection.stats.ComputedStats
import io.getstream.video.android.core.call.connection.utils.safeApiCall
import io.getstream.video.android.core.call.utils.TrackOverridesHandler
import io.getstream.video.android.core.call.utils.stringify
import io.getstream.video.android.core.e2ee.E2EEManager
import io.getstream.video.android.core.e2ee.toE2EETrackType
import io.getstream.video.android.core.internal.module.SfuConnectionModule
import io.getstream.video.android.core.model.AudioTrack
import io.getstream.video.android.core.model.IceCandidate
import io.getstream.video.android.core.model.MediaTrack
import io.getstream.video.android.core.model.StreamPeerType
import io.getstream.video.android.core.model.VideoTrack
import io.getstream.video.android.core.trace.PeerConnectionTraceKey
import io.getstream.video.android.core.trace.Tracer
import io.getstream.video.android.core.trySetEnabled
import io.getstream.video.android.core.utils.SerialProcessor
import io.getstream.video.android.core.utils.enableStereo
import io.getstream.video.android.core.utils.safeCall
import io.getstream.video.android.core.utils.safeCallWithDefault
import io.getstream.video.android.core.utils.safeSuspendingCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import stream.video.sfu.models.Participant
import stream.video.sfu.models.PeerType
import stream.video.sfu.models.TrackType
import stream.video.sfu.models.VideoDimension
import stream.video.sfu.signal.ICERestartRequest
import stream.video.sfu.signal.SendAnswerRequest
import stream.video.sfu.signal.TrackSubscriptionDetails
import stream.video.sfu.signal.UpdateSubscriptionsRequest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import org.webrtc.AudioTrack as RtcAudioTrack

internal class Subscriber(
    private val sessionId: String,
    private val sfuClient: SignalServerService,
    private val coroutineScope: CoroutineScope,
    private val enableStereo: Boolean = true,
    private val tracer: Tracer,
    private val rejoin: () -> Unit,
    private val fastReconnect: () -> Unit,
    private val restartIceJobDelegate: RestartIceJobDelegate =
        RestartIceJobDelegate(coroutineScope),
    onIceCandidateRequest: ((IceCandidate, StreamPeerType) -> Unit)?,
    private val sfuConnectionModule: SfuConnectionModule,
    /** Set when the call is end-to-end encrypted; installs a decryptor per incoming track. */
    private val e2eeManager: E2EEManager? = null,
    /** Resolves the user a session belongs to. Keys are per user, so this must be exact. */
    private val userIdForSession: (String) -> String? = { null },
    /** Persisted incoming audio mute preference shared with [CallSessionManager]. */
    private val incomingAudioPreference: IncomingAudioPreference,
) : StreamPeerConnection(
    type = StreamPeerType.SUBSCRIBER,
    mediaConstraints = MediaConstraints(),
    onStreamAdded = { _ -> },
    onNegotiationNeeded = { _, _ -> },
    onIceCandidate = { candidate, _ ->
        onIceCandidateRequest?.invoke(
            candidate,
            StreamPeerType.SUBSCRIBER,
        )
    },
    onRejoinNeeded = rejoin,
    onFastReconnectNeeded = fastReconnect,
    traceCreateAnswer = false,
    tracer = tracer,
    maxBitRate = 0, // Set as needed,
    tag = "Subscriber",
) {

    /**
     * Represents a received media stream.
     *
     * @property sessionId The session ID of the participant.
     * @property trackType The type of track.
     * @property mediaStream The media stream.
     */
    data class ReceivedMediaStream(
        val sessionId: String,
        val trackType: TrackType,
        val mediaStream: MediaTrack,
    )

    /**
     * Represents a removed media stream.
     *
     * @property sessionId The session ID of the participant.
     * @property trackType The type of track.
     */
    data class RemovedMediaStream(
        val sessionId: String,
        val trackType: TrackType,
    )

    private data class ViewportCompositeKey(
        val sessionId: String,
        val viewportId: String,
        val trackType: TrackType,
    )

    companion object {
        /**
         * Default video dimension.
         */
        val defaultVideoDimension = VideoDimension(720, 1280)
        val throttledVideoDimension = VideoDimension(180, 320)
        val unknownVideoDimension = VideoDimension(0, 0)
    }

    private var enabled = MutableStateFlow(true)
    private var subscriptionsJob: Job? = null
    private val subscriptionsActive = AtomicBoolean(true)

    // Track dimensions and viewport visibility state for this subscriber
    private val trackDimensions = ConcurrentHashMap<ViewportCompositeKey, TrackDimensions>()
    private val subscriptions =
        ConcurrentHashMap<Pair<String, TrackType>, TrackSubscriptionDetails>()
    private val previousSubscriptions =
        ConcurrentHashMap<Pair<String, TrackType>, TrackSubscriptionDetails>()
    private val trackIdToTrackType = ConcurrentHashMap<String, TrackType>()

    // Tracks for all participants (sessionId -> (TrackType -> MediaTrack))
    internal val tracks: ConcurrentHashMap<String, ConcurrentHashMap<TrackType, MediaTrack>> =
        ConcurrentHashMap()

    private val sdpProcessor = SerialProcessor(coroutineScope)

    override suspend fun stats(): ComputedStats? = safeCallWithDefault(null) {
        return statsTracer?.get(trackIdToTrackType)
    }

    override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
        super.onIceConnectionChange(newState)
        when (newState) {
            PeerConnection.IceConnectionState.CONNECTED -> {
                restartIceJobDelegate.cancelScheduledRestartIce()
            }

            PeerConnection.IceConnectionState.FAILED -> {
                restartIceJobDelegate.scheduleRestartIce {
                    restartIce()
                }
            }

            PeerConnection.IceConnectionState.DISCONNECTED -> {
                restartIceJobDelegate.scheduleRestartIce(3000) {
                    restartIce()
                }
            }

            else -> {
                // no-op
            }
        }
    }

    /**
     * Returns the track dimensions for this subscriber.
     *
     * @return [Map] of track dimensions.
     */
    fun viewportDimensions(): Map<String, Map<TrackType, TrackDimensions>> {
        val result = mutableMapOf<String, Map<TrackType, TrackDimensions>>()
        trackDimensions.forEach { (key, value) ->
            val added = result[key.sessionId]
            if (added != null) {
                val currentDimension = added[key.trackType]
                if (currentDimension != null) {
                    if (currentDimension.dimensions.height * currentDimension.dimensions.width <
                        value.dimensions.height * value.dimensions.width
                    ) {
                        result[key.sessionId] = added + Pair(key.trackType, value)
                    }
                } else {
                    result[key.sessionId] = added + Pair(key.trackType, value)
                }
            } else {
                result[key.sessionId] = mapOf(Pair(key.trackType, value))
            }
        }
        return result
    }

    /**
     * Returns all subscriptions.
     *
     * @return [List] of all subscriptions.
     */
    fun subscriptions() = subscriptions.values.toList()

    /**
     * Returns the track for the given [sessionId] and [type].
     *
     * @param sessionId The session ID of the participant.
     * @param type The type of track.
     * @return [MediaTrack] for the given [sessionId] and [type].
     */
    fun getTrack(sessionId: String, type: TrackType): MediaTrack? {
        tracks.putIfAbsent(sessionId, ConcurrentHashMap())
        return tracks[sessionId]?.get(type)
    }

    /**
     * Sets the track for the given [sessionId] and [type].
     *
     * @param sessionId The session ID of the participant.
     * @param type The type of track.
     * @param track The track to set.
     */
    fun setTrack(sessionId: String, type: TrackType, track: MediaTrack) {
        tracks.putIfAbsent(sessionId, ConcurrentHashMap())
        tracks[sessionId]?.set(type, track)
    }

    /**
     * Removes all tracks.
     */
    fun clear() {
        stopSubscriptions()
        sdpProcessor.stop()
        tracks.clear()
        trackDimensions.clear()
        subscriptions.clear()
        pendingDecryptors.clear()
        decryptedTrackIds.clear()
    }

    /**
     * Cancels any debounced [setVideoSubscriptions] work and blocks later updates.
     * Leave uses this so a renderer detach cannot send [UpdateSubscriptionsRequest]
     * after the SFU has already dropped the participant.
     */
    internal fun stopSubscriptions() {
        subscriptionsActive.set(false)
        subscriptionsJob?.cancel()
        subscriptionsJob = null
    }

    /**
     * Disables all tracks.
     */
    fun disable() = safeCall {
        logger.d { "Disable all transceivers" }
        enabled.value = false
        connection.transceivers?.forEach {
            it.receiver.track()?.trySetEnabled(false)
        }
    }

    /**
     * Enables all tracks.
     */
    fun enable() = safeCall {
        logger.d { "Enable all transceivers" }
        enabled.value = true
        connection.transceivers?.forEach {
            it.receiver.track()?.trySetEnabled(true)
        }
    }

    /**
     * Negotiates the connection with the SFU.
     *
     * @param offerSdp The offer SDP from the SFU.
     */
    suspend fun negotiate(offerSdp: String) = sdpProcessor.submit("subscriberNegotiate") {
        val offerDescription = SessionDescription(SessionDescription.Type.OFFER, offerSdp)
        val result = setRemoteDescription(offerDescription)
            .onErrorSuspend {
                tracer.trace("negotiate-error-setremotedescription", it.message ?: "unknown")
                rejoin()
            }
            .flatMap {
                createAnswer()
            }.map { answerSdp ->
                if (enableStereo) {
                    val stereoEnabled =
                        SessionDescription(
                            SessionDescription.Type.ANSWER,
                            enableStereo(offerSdp, answerSdp.description),
                        )
                    tracer.trace(
                        PeerConnectionTraceKey.CREATE_ANSWER.value,
                        stereoEnabled.description,
                    )
                    stereoEnabled
                } else {
                    answerSdp
                }
            }.flatMap { answerSdp ->
                setLocalDescription(answerSdp)
                    .onErrorSuspend {
                        tracer.trace(
                            "negotiate-error-setlocaldescription",
                            it.message ?: "unknown",
                        )
                    }
                    .map { answerSdp }
            }.flatMap { answerSdp ->
                val request = SendAnswerRequest(
                    PeerType.PEER_TYPE_SUBSCRIBER,
                    answerSdp.description,
                    sessionId,
                )
                safeApiCall {
                    sfuClient.sendAnswer(request)
                }.onErrorSuspend {
                    tracer.trace("negotiate-error-sendanswer", it.message ?: "unknown")
                }
            }
        logger.d { "Subscriber negotiate: $result" }
        result.getOrThrow()
    }.onFailure {
        tracer.trace("negotiate-error-submit", it.message ?: "unknown")
    }

    /**
     * Restarts the ICE connection with the SFU.
     * Terminal errors (e.g. PARTICIPANT_NOT_FOUND) are propagated by the
     * signaling decorator and trigger a rejoin; we cancel scheduled retries
     * so this session stops attempting recovery on a dead SFU participant.
     */
    suspend fun restartIce() = safeApiCall {
        val request = ICERestartRequest(
            session_id = sessionId,
            peer_type = PeerType.PEER_TYPE_SUBSCRIBER,
        )
        sfuClient.iceRestart(request)
    }.onError {
        tracer.trace("iceRestart-error", it.message ?: "unknown")
        restartIceJobDelegate.cancelScheduledRestartIce()
    }

    /**
     * Sets the video subscriptions for the subscriber.
     *
     * @param useDefaults Whether to use the default tracks or not.
     */
    suspend fun setVideoSubscriptions(
        trackOverridesHandler: TrackOverridesHandler,
        participants: List<ParticipantState>,
        remoteParticipants: List<ParticipantState>,
        useDefaults: Boolean = false,
    ) = safeSuspendingCall {
        if (!subscriptionsActive.get()) {
            subscriptionsJob?.cancel()
            subscriptionsJob = null
            return@safeSuspendingCall
        }
        subscriptionsJob?.cancel()

        subscriptionsJob = coroutineScope.launch {
            delay(300)
            if (!subscriptionsActive.get()) {
                return@launch
            }
            logger.d { "[setVideoSubscriptions] #sfu; #track; useDefaults: $useDefaults" }
            val tracks = if (useDefaults) {
                // default is to subscribe to the top 5 sorted participants
                defaultTracks(participants)
            } else {
                // if we're not using the default, sub to visible tracks
                visibleTracks(remoteParticipants)
            }.let(trackOverridesHandler::applyOverrides)

            val newTracks = tracks.associateBy { it.session_id to it.track_type }
            subscriptions.clear()
            subscriptions.putAll(newTracks)

            val subscriptionsChanged = newTracks.size != previousSubscriptions.size ||
                newTracks.any { (key, value) ->
                    val previous = previousSubscriptions[key]
                    previous == null || value != previous
                }

            if (!subscriptionsChanged) {
                logger.w { "[setVideoSubscriptions] Skipped — subscriptions unchanged." }
                return@launch
            }

            val request = UpdateSubscriptionsRequest(
                session_id = sessionId,
                tracks = subscriptions.map { it.value },
            )

            logger.d {
                "[setVideoSubscriptions] #sfu; #track; subscriptions: ${subscriptions.size} -> $subscriptions"
            }
            logger.d { "[setVideoSubscriptions] #sfu; #track; request: $request" }
            if (!subscriptionsActive.get()) {
                return@launch
            }
            try {
                val response = sfuClient.updateSubscriptions(request)
                if (response.error == null) {
                    logger.v { "[setVideoSubscriptions] #sfu; #track; no error, remembering subscriptions" }
                    previousSubscriptions.clear()
                    previousSubscriptions.putAll(subscriptions)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Leave can still race a late SFU reply. Catching it keeps the
                // failure on this job after the call is gone.
                logger.e(e) { "[setVideoSubscriptions] #sfu; #track; failed: ${e.message}" }
            }
        }
    }

    internal fun addTransceivers() {
        connection.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
        )
        connection.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
        )
    }

    private fun defaultTracks(participants: List<ParticipantState>): List<TrackSubscriptionDetails> {
        val otherParticipants = participants.filter { it.sessionId != sessionId }.take(5)
        val tracks = mutableListOf<TrackSubscriptionDetails>()
        otherParticipants.forEach { participant ->
            if (participant.videoEnabled.value) {
                recordedDefaultDimension(
                    participant.sessionId,
                    TrackType.TRACK_TYPE_VIDEO,
                )?.let { dimension ->
                    val track = TrackSubscriptionDetails(
                        user_id = participant.userId.value,
                        track_type = TrackType.TRACK_TYPE_VIDEO,
                        dimension = dimension,
                        session_id = participant.sessionId,
                    )
                    tracks.add(track)
                }
            }
            if (participant.screenSharingEnabled.value) {
                recordedDefaultDimension(
                    participant.sessionId,
                    TrackType.TRACK_TYPE_SCREEN_SHARE,
                )?.let { dimension ->
                    val track = TrackSubscriptionDetails(
                        user_id = participant.userId.value,
                        track_type = TrackType.TRACK_TYPE_SCREEN_SHARE,
                        dimension = dimension,
                        session_id = participant.sessionId,
                    )
                    tracks.add(track)
                }
            }
        }

        return tracks
    }

    /**
     * Resolves the subscription dimension for [participantSessionId] and [trackType] during
     * default subscription setup so viewport dimensions recorded before SFU join acceptance
     * (or across fast reconnect) are honored:
     * - If no viewport has been recorded for this track yet, falls back to [defaultVideoDimension].
     * - If at least one recorded viewport is visible, picks the largest visible dimension.
     * - If viewports were recorded and all of them are hidden (`visible == false`), returns `null`
     *   so the track is not subscribed.
     */
    private fun recordedDefaultDimension(
        participantSessionId: String,
        trackType: TrackType,
    ): VideoDimension? {
        val matching = trackDimensions.entries.filter { (key, _) ->
            key.sessionId == participantSessionId && key.trackType == trackType
        }
        if (matching.isEmpty()) return defaultVideoDimension
        val visible = matching.filter { it.value.visible }
        if (visible.isEmpty()) return null
        val largest = visible.maxBy {
            it.value.dimensions.width.toLong() * it.value.dimensions.height.toLong()
        }
        return largest.value.dimensions.orThrottled()
    }

    private fun visibleTracks(remoteParticipants: List<ParticipantState>): List<TrackSubscriptionDetails> {
        val trackDisplayResolution = trackDimensions
        val tracks = remoteParticipants.map { participant ->
            val trackDisplay =
                trackDisplayResolution.filter { it.key.sessionId == participant.sessionId }

            trackDisplay.entries.filter { it.value.visible }.map { display ->
                logger.i {
                    "[visibleTracks] $sessionId subscribing ${participant.sessionId} to : ${display.key}"
                }
                TrackSubscriptionDetails(
                    user_id = participant.userId.value,
                    track_type = display.key.trackType,
                    dimension = display.value.dimensions.orThrottled(),
                    session_id = participant.sessionId,
                )
            }
        }.flatten()
        return tracks
    }

    override fun onAddStream(stream: MediaStream?) {
        super.onAddStream(stream)
        if (stream == null) {
            logger.w { "[onAddStream] #sfu; #track; stream is null" }
            return
        }
        onNewStream(stream)
    }

    fun participantLeft(participant: Participant) {
        tracks.remove(participant.session_id)
        trackDimensions.keys.removeAll { it.sessionId == participant.session_id }
        // Otherwise a track that never resolved a user would be retried on every participant
        // update for the rest of the call.
        pendingDecryptors.entries.removeAll { it.value.first == participant.session_id }
    }

    private fun VideoDimension.isUnknown() =
        width == unknownVideoDimension.width && height == unknownVideoDimension.height

    private fun adjustForSubscriptionsSize(dimension: VideoDimension = defaultVideoDimension): VideoDimension {
        return if (subscriptions.size > 2 && dimension.height > throttledVideoDimension.height && dimension.width > throttledVideoDimension.width) {
            throttledVideoDimension
        } else {
            dimension
        }
    }

    private fun VideoDimension.normalized(): VideoDimension {
        return if (width <= height) this else VideoDimension(height, width)
    }

    fun setTrackDimension(
        viewportId: String,
        sessionId: String,
        trackType: TrackType,
        visible: Boolean,
        dimensions: VideoDimension,
    ) {
        val key = ViewportCompositeKey(sessionId, viewportId, trackType)
        val actual = if (dimensions.isUnknown()) {
            val exists = trackDimensions.getOrDefault(key, TrackDimensions(defaultVideoDimension))
            adjustForSubscriptionsSize(exists.dimensions)
        } else {
            adjustForSubscriptionsSize(dimensions)
        }
        trackDimensions[key] = TrackDimensions(actual.normalized(), visible)
    }

    private fun VideoDimension.orThrottled(): VideoDimension {
        return if (subscriptions.size > 2 && width > throttledVideoDimension.width && height > throttledVideoDimension.height) {
            throttledVideoDimension
        } else {
            this
        }
    }

    private val trackPrefixToSessionIdMap = ConcurrentHashMap<String, String>()
    private val trackIdToParticipant = ConcurrentHashMap<String, String>()
    private val pendingStreams = mutableListOf<MediaStream>()

    override fun applyIncomingAudioTrack(
        mediaStream: MediaStream,
        remoteAudioTrack: RtcAudioTrack,
    ) {
        val sessionId = resolveSessionId(mediaStream)
        if (sessionId != null) {
            incomingAudioPreference.applyFor(sessionId) { isEnabled ->
                remoteAudioTrack.setEnabled(isEnabled)
            }
            return
        }
        incomingAudioPreference.applyForUnresolvedSession { isEnabled ->
            remoteAudioTrack.setEnabled(isEnabled)
        }
        // Re-check in case setTrackLookupPrefixes populated the map and drained this stream
        // while the unresolved-session preference was being applied.
        resolveSessionId(mediaStream)?.let { resolvedSessionId ->
            incomingAudioPreference.applyFor(resolvedSessionId) { isEnabled ->
                remoteAudioTrack.setEnabled(isEnabled)
            }
        }
    }

    internal fun applyPendingIncomingAudioPreference() {
        val snapshot = synchronized(pendingStreams) { pendingStreams.toList() }
        snapshot.forEach { mediaStream ->
            mediaStream.audioTracks?.forEach { track ->
                applyIncomingAudioTrack(mediaStream, track)
            }
        }
    }

    private fun resolveSessionId(mediaStream: MediaStream): String? {
        val streamId = mediaStream.id ?: return null
        val separatorIndex = streamId.indexOf(':')
        if (separatorIndex <= 0) return null
        val trackPrefix = streamId.substring(0, separatorIndex)
        return trackPrefixToSessionIdMap[trackPrefix]?.takeIf { it.isNotEmpty() }
    }

    fun setTrackLookupPrefixes(lookupPrefixes: Map<String, String>) {
        val streamsToProcess = synchronized(pendingStreams) {
            logger.d { "[setTrackLookupPrefixes] #sfu; #track; lookupPrefixes: $lookupPrefixes" }
            trackPrefixToSessionIdMap.clear()
            trackPrefixToSessionIdMap.putAll(lookupPrefixes)
            if (trackPrefixToSessionIdMap.isNotEmpty() && pendingStreams.isNotEmpty()) {
                pendingStreams.toList().also { pendingStreams.clear() }
            } else {
                emptyList()
            }
        }
        safeCall {
            streamsToProcess.forEach {
                onNewStream(it)
            }
        }
        // This runs off the participant list, so it is also the point where a session that had no
        // known user when its track arrived becomes resolvable.
        flushPendingDecryptors()
    }

    private val streamsFlow =
        MutableSharedFlow<ReceivedMediaStream>(
            replay = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
            extraBufferCapacity = 100,
        )

    private val removedStreamsFlow =
        MutableSharedFlow<RemovedMediaStream>(
            replay = 0,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
            extraBufferCapacity = 100,
        )

    fun streams(): Flow<ReceivedMediaStream> = streamsFlow

    fun removedStreams(): Flow<RemovedMediaStream> = removedStreamsFlow

    @VisibleForTesting
    internal fun onNewStream(mediaStream: MediaStream) {
        logger.d { "[addStream] #sfu; #track; mediaStream: $mediaStream" }
        val isPending = synchronized(pendingStreams) {
            if (trackPrefixToSessionIdMap.isEmpty()) {
                pendingStreams.add(mediaStream)
                true
            } else {
                false
            }
        }
        if (isPending) {
            logger.d { "[addStream] #sfu; #track; trackPrefixToSessionIdMap is empty, adding to pending" }
            mediaStream.audioTracks?.forEach { track ->
                applyIncomingAudioTrack(mediaStream, track)
            }
            return
        }
        val (trackPrefix, trackTypeString) = mediaStream.id.split(':')
        logger.d {
            "[addStream] #sfu; #track; trackPrefix: $trackPrefix, trackTypeString: $trackTypeString"
        }
        val sessionId = trackPrefixToSessionIdMap[trackPrefix]
        if (sessionId == null || trackPrefixToSessionIdMap[trackPrefix].isNullOrEmpty()) {
            logger.d { "[addStream] skipping unrecognized trackPrefix $trackPrefix $mediaStream.id" }
            return
        }
        val trackTypeMap = mapOf(
            "TRACK_TYPE_UNSPECIFIED" to TrackType.TRACK_TYPE_UNSPECIFIED,
            "TRACK_TYPE_AUDIO" to TrackType.TRACK_TYPE_AUDIO,
            "TRACK_TYPE_VIDEO" to TrackType.TRACK_TYPE_VIDEO,
            "TRACK_TYPE_SCREEN_SHARE" to TrackType.TRACK_TYPE_SCREEN_SHARE,
            "TRACK_TYPE_SCREEN_SHARE_AUDIO" to TrackType.TRACK_TYPE_SCREEN_SHARE_AUDIO,
        )
        val trackType =
            trackTypeMap[trackTypeString] ?: TrackType.fromValue(trackTypeString.toInt())
                ?: throw IllegalStateException("trackType not recognized: $trackTypeString")

        logger.i { "[addStream] #sfu; mediaStream: $mediaStream" }
        mediaStream.audioTracks.forEach { track ->
            logger.v { "[addStream] #sfu; audioTrack: ${track.stringify()}" }
            val audioTrack = AudioTrack(
                streamId = mediaStream.id,
                audio = track,
            )
            // Register before applying the preference so a concurrent setIncomingAudioEnabled
            // either updates this track or bumps the version observed by applyFor.
            setTrack(sessionId, trackType, audioTrack)
            incomingAudioPreference.applyFor(sessionId) { isEnabled ->
                track.setEnabled(isEnabled)
            }
            trackIdToParticipant[track.id()] = sessionId
            trackIdToTrackType[track.id()] = trackType
            traceTrack(trackType, track.id(), listOf(mediaStream.id))
            attachDecryptor(track.id(), sessionId, trackType)
            streamsFlow.tryEmit(ReceivedMediaStream(sessionId, trackType, audioTrack))
        }

        mediaStream.videoTracks.forEach { track ->
            logger.w { "[addStream] #sfu; #track; videoTrack: ${track.stringify()}" }
            track.setEnabled(true)
            val videoTrack = VideoTrack(
                streamId = mediaStream.id,
                video = track,
            )
            trackIdToParticipant[track.id()] = sessionId
            trackIdToTrackType[track.id()] = trackType
            traceTrack(trackType, track.id(), listOf(mediaStream.id))
            attachDecryptor(track.id(), sessionId, trackType)
            setTrack(sessionId, trackType, videoTrack)
            streamsFlow.tryEmit(ReceivedMediaStream(sessionId, trackType, videoTrack))
        }
    }

    override fun onRemoveStream(stream: MediaStream?) {
        super.onRemoveStream(stream)
        if (stream == null) {
            return
        }

        logger.i { "[onRemoveStream] #sfu; #track; #orphaned-track; stream: $stream" }

        // Process audio tracks
        stream.audioTracks.forEach { track ->
            val trackId = track.id()
            removeDecryptorTracking(trackId)
            val sessionId = trackIdToParticipant[trackId]
            val trackType = trackIdToTrackType[trackId]

            if (sessionId != null && trackType != null) {
                logger.i {
                    "[onRemoveStream] #sfu; #track; #orphaned-track; Removing audio track for " +
                        "sessionId=$sessionId, trackType=$trackType, trackId=$trackId"
                }

                // Remove from internal tracking
                tracks[sessionId]?.remove(trackType)
                trackIdToParticipant.remove(trackId)
                trackIdToTrackType.remove(trackId)

                // Emit removal event
                removedStreamsFlow.tryEmit(RemovedMediaStream(sessionId, trackType))
            } else {
                logger.w {
                    "[onRemoveStream] #sfu; #track; #orphaned-track; Could not find sessionId or trackType " +
                        "for removed audio track: $trackId"
                }
            }
        }

        // Process video tracks
        stream.videoTracks.forEach { track ->
            val trackId = track.id()
            removeDecryptorTracking(trackId)
            val sessionId = trackIdToParticipant[trackId]
            val trackType = trackIdToTrackType[trackId]

            if (sessionId != null && trackType != null) {
                logger.i {
                    "[onRemoveStream] #sfu; #track; #orphaned-track; Removing video track for " +
                        "sessionId=$sessionId, trackType=$trackType, trackId=$trackId"
                }

                // Remove from internal tracking
                tracks[sessionId]?.remove(trackType)
                trackIdToParticipant.remove(trackId)
                trackIdToTrackType.remove(trackId)

                // Emit removal event
                removedStreamsFlow.tryEmit(RemovedMediaStream(sessionId, trackType))
            } else {
                logger.w {
                    "[onRemoveStream] #sfu; #track; #orphaned-track; Could not find sessionId or trackType " +
                        "for removed video track: $trackId"
                }
            }
        }
    }

    fun trackIdToParticipant(): Map<String, String> = trackIdToParticipant.toMap()

    fun isEnabled() = enabled

    // region End-to-end encryption

    /** Tracks whose owning session had no known user yet, keyed by track id. */
    private val pendingDecryptors = ConcurrentHashMap<String, Pair<String, TrackType>>()

    /** Track ids already handed to the manager, so re-delivered streams don't attach twice. */
    private val decryptedTrackIds = ConcurrentHashMap.newKeySet<String>()

    /**
     * Installs a decryptor for an incoming track. Keys are looked up per user, so this needs the
     * publisher's user id — not their session id. That mapping comes from the participant list,
     * which can lag the track, so unresolved tracks are parked and retried by
     * [flushPendingDecryptors] on the next participant update.
     */
    private fun attachDecryptor(trackId: String, sessionId: String, trackType: TrackType) {
        val manager = e2eeManager ?: return
        // A track may be delivered more than once. Installing another native decryptor on the
        // same active receiver is not guaranteed to be idempotent, so claim the track atomically.
        // Removal and failed attachment clear this claim, allowing a replacement receiver or retry.
        if (!decryptedTrackIds.add(trackId)) return

        val userId = userIdForSession(sessionId)
        if (userId == null) {
            logger.d {
                "[attachDecryptor] #e2ee; no user yet for session $sessionId, parking track $trackId"
            }
            // Undo the claim so the flush can pick it up.
            decryptedTrackIds.remove(trackId)
            pendingDecryptors[trackId] = sessionId to trackType
            return
        }

        val receiver = receiverForTrack(trackId)
        if (receiver == null) {
            logger.w {
                "[attachDecryptor] #e2ee; no receiver for track $trackId, parking until it appears"
            }
            decryptedTrackIds.remove(trackId)
            pendingDecryptors[trackId] = sessionId to trackType
            return
        }

        pendingDecryptors.remove(trackId)
        val result = runCatching {
            logger.d { "[attachDecryptor] #e2ee; track $trackId of $userId ($trackType)" }
            manager.decrypt(receiver, userId, trackType.toE2EETrackType())
        }.getOrElse { Result.failure(it) }
        result.onFailure { error ->
            logger.e(error) {
                "[attachDecryptor] #e2ee; failed for track $trackId of $userId ($trackType)"
            }
            // Attachment did not succeed, so do not suppress a later retry.
            decryptedTrackIds.remove(trackId)
            pendingDecryptors[trackId] = sessionId to trackType
        }
    }

    /** Retries every parked track. Called whenever the participant list changes. */
    private fun flushPendingDecryptors() {
        if (e2eeManager == null || pendingDecryptors.isEmpty()) return
        pendingDecryptors.toMap().forEach { (trackId, pending) ->
            val (pendingSessionId, trackType) = pending
            attachDecryptor(trackId, pendingSessionId, trackType)
        }
    }

    private fun receiverForTrack(trackId: String) = safeCallWithDefault(null) {
        connection.transceivers?.firstOrNull { it.receiver?.track()?.id() == trackId }?.receiver
    }

    private fun removeDecryptorTracking(trackId: String) {
        pendingDecryptors.remove(trackId)
        decryptedTrackIds.remove(trackId)
    }

    // endregion
}
