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
import io.getstream.result.onErrorSuspend
import io.getstream.video.android.core.MediaManagerImpl
import io.getstream.video.android.core.api.SignalServerService
import io.getstream.video.android.core.call.connection.job.RestartIceJobDelegate
import io.getstream.video.android.core.call.connection.stats.ComputedStats
import io.getstream.video.android.core.call.connection.transceivers.TransceiverCache
import io.getstream.video.android.core.call.connection.utils.DEFAULT_ENCODING_MAX_FRAMERATE
import io.getstream.video.android.core.call.connection.utils.OptimalVideoLayer
import io.getstream.video.android.core.call.connection.utils.computeTransceiverEncodings
import io.getstream.video.android.core.call.connection.utils.findOptimalVideoLayers
import io.getstream.video.android.core.call.connection.utils.isAudioTrackType
import io.getstream.video.android.core.call.connection.utils.isSvcCodec
import io.getstream.video.android.core.call.connection.utils.maxFps
import io.getstream.video.android.core.call.connection.utils.resolveEncodingMaxFramerate
import io.getstream.video.android.core.call.connection.utils.shouldApplyCaptureFrameRate
import io.getstream.video.android.core.call.connection.utils.stringify
import io.getstream.video.android.core.call.connection.utils.toRtcDegradationPreference
import io.getstream.video.android.core.call.connection.utils.toVideoDimension
import io.getstream.video.android.core.call.connection.utils.toVideoLayers
import io.getstream.video.android.core.e2ee.E2EEManager
import io.getstream.video.android.core.e2ee.toE2EETrackType
import io.getstream.video.android.core.model.IceCandidate
import io.getstream.video.android.core.model.StreamPeerType
import io.getstream.video.android.core.trace.Tracer
import io.getstream.video.android.core.trySetEnabled
import io.getstream.video.android.core.utils.SdpSession
import io.getstream.video.android.core.utils.SerialProcessor
import io.getstream.video.android.core.utils.StreamSingleFlightProcessorImpl
import io.getstream.video.android.core.utils.defaultConstraints
import io.getstream.video.android.core.utils.iceRestartConstraints
import io.getstream.video.android.core.utils.safeCall
import io.getstream.video.android.core.utils.safeCallWithDefault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.webrtc.CameraEnumerationAndroid.CaptureFormat
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpParameters
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.RtpTransceiver.RtpTransceiverDirection
import org.webrtc.RtpTransceiver.RtpTransceiverInit
import org.webrtc.SessionDescription
import stream.video.sfu.event.VideoLayerSetting
import stream.video.sfu.event.VideoSender
import stream.video.sfu.models.AudioBitrateProfile
import stream.video.sfu.models.ErrorCode
import stream.video.sfu.models.PublishOption
import stream.video.sfu.models.TrackInfo
import stream.video.sfu.models.TrackType
import stream.video.sfu.models.VideoDimension
import stream.video.sfu.signal.SetPublisherRequest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class Publisher(
    private val mediaManager: MediaManagerImpl,
    private val peerConnectionFactory: StreamPeerConnectionFactory,
    private val publishOptions: List<PublishOption>,
    private val coroutineScope: CoroutineScope,
    private val type: StreamPeerType,
    private val mediaConstraints: MediaConstraints,
    private val onStreamAdded: ((MediaStream) -> Unit)?,
    private val onNegotiationNeeded: (StreamPeerConnection, StreamPeerType) -> Unit,
    private val onIceCandidate: ((IceCandidate, StreamPeerType) -> Unit)?,
    private val maxBitRate: Int,
    private val sfuClient: SignalServerService,
    private val sessionId: String,
    private val rejoin: () -> Unit,
    private val fastReconnect: () -> Unit,
    private val isHifiAudioEnabled: Boolean = false,
    private val transceiverCache: TransceiverCache = TransceiverCache(),
    private val tracer: Tracer,
    private val restartIceJobDelegate: RestartIceJobDelegate =
        RestartIceJobDelegate(coroutineScope),
    /** Set when the call is end-to-end encrypted; installs an encryptor per outgoing track. */
    private val e2eeManager: E2EEManager? = null,
) : StreamPeerConnection(
    type,
    mediaConstraints,
    onStreamAdded,
    onNegotiationNeeded,
    onIceCandidate,
    rejoin,
    fastReconnect,
    maxBitRate,
    true,
    tracer,
    "Publisher",
) {
    private data class EncodingKey(
        val trackType: TrackType,
        val publishOptionId: Int,
        val rid: String?,
    )

    /**
     * The camera frame rate the encodings are currently capped to, or null when unknown. Encodings
     * are capped to it so WebRTC's CPU overuse detector budgets encode time against the real frame
     * interval. This is the last rate that passed [shouldApplyCaptureFrameRate], not the raw
     * measurement, so a meter that flaps between neighbouring values does not churn the senders.
     */
    @Volatile
    private var captureFrameRate: Int? = null

    private val captureFrameRateLock = Any()

    /**
     * Serializes read-modify-write updates on `RtpSender.parameters` across [applyCaptureFrameRate],
     * [changePublishQuality], [applyDegradationPreference], and [setAudioMaxBitrate] so concurrent
     * writers cannot race on WebRTC's parameter transaction ID.
     */
    private val senderParamsLock = Any()

    /** The latest positive `max_framerate` the SFU asked for per encoding; the cap never exceeds it. */
    private val sfuMaxFramerates = ConcurrentHashMap<EncodingKey, Int>()

    /** The negotiated capture-format `maxFps()` per (trackType, publishOptionId), preserved across resets. */
    private val captureFormatMaxFramerates = ConcurrentHashMap<Pair<TrackType, Int>, Int>()

    private val defaultScreenShareFormat = CaptureFormat(1280, 720, 24, 30)
    private val defaultFormat = CaptureFormat(1280, 720, 24, 30)
    private var isIceRestarting = false
    private val sdpProcessor = SerialProcessor(coroutineScope)
    private val singleFlightProcessor = StreamSingleFlightProcessorImpl(coroutineScope)

    override fun onRenegotiationNeeded() {
        coroutineScope.launch {
            delay(500)
            negotiate("[onRenegotiationNeeded]", false)
        }
    }

    fun currentOptions() =
        safeCallWithDefault(emptyList()) { transceiverCache.items().map { it.publishOption } }

    /**
     * Closes the publisher PeerConnection and cleans up the resources.
     */
    fun close(stopTracks: Boolean) {
        if (stopTracks) {
            stopPublishing()
        }
        dispose()
        close()
    }

    private fun dispose() {
        transceiverCache.items().forEach {
            try {
                it.transceiver.stop()
            } catch (e: Exception) {
                logger.w { "Transceiver already stopped: ${e.message}" }
            }

            try {
                it.transceiver.dispose()
            } catch (e: Exception) {
                logger.w { "Transceiver already disposed: ${e.message}" }
            }
        }
    }

    override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
        super.onIceConnectionChange(newState)
        when (newState) {
            PeerConnection.IceConnectionState.CONNECTED -> {
                restartIceJobDelegate.cancelScheduledRestartIce()
            }

            PeerConnection.IceConnectionState.FAILED -> {
                restartIceJobDelegate.scheduleRestartIce {
                    negotiate("negotiate on PeerConnection.IceConnectionState.FAILED", true)
                }
            }
            PeerConnection.IceConnectionState.DISCONNECTED -> {
                restartIceJobDelegate.scheduleRestartIce(3000) {
                    negotiate("negotiate on PeerConnection.IceConnectionState.DISCONNECTED", true)
                }
            }
            else -> {
                // no-op
            }
        }
    }

    @VisibleForTesting
    public suspend fun negotiate(
        source: String = "unknown",
        iceRestart: Boolean = false,
    ) = sdpProcessor.submit("publisherNegotiate") {
        logger.d { "[negotiate] source: $source, iceRestart:$iceRestart" }
        if (isIceRestarting) {
            logger.i { "ICE restart in progress, skipping negotiation" }
            return@submit
        }

        val offer = super.createOffer(
            if (iceRestart) {
                iceRestartConstraints
            } else {
                defaultConstraints
            },
        ).getOrThrow()
        val trackInfos = getAnnouncedTracks(defaultFormat, offer.description)
        tracer.trace(
            "negotiate-with-tracks",
            trackInfos.joinToString(separator = ";") { it.toString() },
        )
        if (trackInfos.isEmpty()) {
            logger.d { "No local tracks to publish, skipping publisher negotiate" }
            return@submit
        }
        logger.i { "Negotiating with tracks: $trackInfos" }
        logger.i { "Offer: ${offer.description}" }

        isIceRestarting = iceRestart
        try {
            setLocalDescription(offer).onErrorSuspend {
                tracer.trace("negotiate-error-setlocaldescription", it.message ?: "unknown")
            }
            val request = SetPublisherRequest(
                sdp = offer.description,
                tracks = trackInfos,
                session_id = sessionId,
            )
            val response = sfuClient.setPublisher(request)
            if (response.error != null) {
                logger.e {
                    "SetPublisherRequest Received error: ${response.error}, SetPublisherRequest: $request"
                }
                tracer.trace("negotiate-error-setpublisher", response.error.message ?: "unknown")
                when (response.error.code) {
                    /**
                     * Historically common right after first join when video layers were omitted
                     * for non-LIVE tracks. Layers are now always computed from publish options, so
                     * remaining validation failures are treated as a real publisher/SFU mismatch.
                     */
                    ErrorCode.ERROR_CODE_REQUEST_VALIDATION_FAILED -> {
                        logger.e {
                            "rejoin cause error in sfuClient.setPublisher, " +
                                "message:${response.error.message}"
                        }
                        rejoin()
                    }

                    else -> {
                        logger.e {
                            "Unhandled SetPublisher error code=${response.error.code}, " +
                                "message=${response.error.message}"
                        }
                    }
                }
                return@submit
            }

            logger.i { "Received answer: ${response.sdp}" }
            setRemoteDescription(SessionDescription(SessionDescription.Type.ANSWER, response.sdp))
                .onErrorSuspend {
                    tracer.trace(
                        "negotiate-error-setremotedescription",
                        it.message ?: "unknown",
                    )
                }.onSuccess {
                    logger.d { "Publisher negotiation successfully done ✅" }
                }
        } catch (e: Exception) {
            logger.e(e) { "[negotiate] Exception occurred: ${e.message}" }
        } finally {
            // Must clear even when returning early from @submit (inline safeCall used to skip this).
            isIceRestarting = false
        }
    }

    override suspend fun stats(): ComputedStats? = safeCallWithDefault(null) {
        return statsTracer?.get(
            transceiverCache.items().associate {
                it.transceiver.sender.track()?.id() to it.publishOption.track_type
            }.filterKeys { it != null }.mapKeys { it.key!! },
        )
    }

    /**
     * Starts publishing the given track.
     */
    suspend fun publishStream(
        streamId: String,
        trackType: TrackType,
        captureFormat: CaptureFormat? = null,
    ): MediaStreamTrack? = sdpProcessor.submit("publishStream") {
        return@submit publishStreamInternal(streamId, trackType, captureFormat)
    }.getOrNull()

    internal fun publishStreamInternal(
        streamId: String,
        trackType: TrackType,
        captureFormat: CaptureFormat? = null,
    ): MediaStreamTrack? {
        logger.i { "[trackPublishing] Publishing track: $trackType" }

        if (publishOptions.none { it.track_type == trackType }) {
            logger.e { "[trackPublishing] No publish options found for $trackType" }
            return null
        }

        for (publishOption in publishOptions) {
            if (publishOption.track_type != trackType) continue

            val transceiver = transceiverCache.get(publishOption)
            if (transceiver != null) {
                try {
                    val sender = transceiver.sender
                    val senderTrack = sender.track()
                    if (senderTrack != null && !senderTrack.isDisposed) {
                        logger.d { "[trackPublishing] Track already exists." }
                        senderTrack.trySetEnabled(true)
                        logTrack(senderTrack)
                        traceTrack(trackType, senderTrack.id())
                        return senderTrack
                    } else {
                        logger.d { "[trackPublishing] Track is disposed, creating new one." }
                        val newTrack = newTrackFromSource(publishOption.track_type)
                        traceTrack(trackType, newTrack.id())
                        sender.setTrack(newTrack, true)
                        return newTrack
                    }
                } catch (e: Exception) {
                    // Fallback if anything happens with the sender. Stop the old transceiver before
                    // replacing it; otherwise it lingers on the PeerConnection as a live sendonly m-line
                    // that SetPublisher.tracks never announces, and the SFU force-rejoins with
                    // "track ... not announced by user". Only stop() (not dispose()): the PC is live and
                    // owns the native sender; disposing here is a use-after-free on network_thread.
                    logger.w { "Failed to set track for ${publishOption.track_type}, replacing transceiver" }
                    safeCall { transceiver.stop() }
                    transceiverCache.remove(publishOption)
                    val fallbackTrack = newTrackFromSource(publishOption.track_type)
                    traceTrack(trackType, fallbackTrack.id())
                    addTransceiver(
                        arrayListOf(streamId),
                        captureFormat,
                        fallbackTrack,
                        publishOption,
                    )
                    return fallbackTrack
                }
            } else {
                logger.d {
                    "[trackPublishing] No transceiver found for $trackType, creating new track and transceiver."
                }
                // This is the first time we are adding the transceiver.
                val newTrack = newTrackFromSource(publishOption.track_type)
                traceTrack(trackType, newTrack.id())
                addTransceiver(arrayListOf(streamId), captureFormat, newTrack, publishOption)
                return newTrack
            }
        }
        return null
    }
    private fun logTrack(senderTrack: MediaStreamTrack?) {
        logger.d {
            "[trackPublishing] Track: ${senderTrack?.enabled()}:${senderTrack?.state()}:${senderTrack?.id()}"
        }
    }

    /**
     * Swaps the track on the live audio sender, without renegotiating.
     *
     * `takeOwnership = false` is deliberate: [MediaManagerImpl] owns and disposes the audio track,
     * and [RtpSender.setTrack] disposes the track it holds only when it owns it, so disposal stays
     * in one place and the replaced track stays valid until the caller disposes it.
     *
     * @return true when a live audio sender was found and accepted the track.
     */
    internal fun replaceAudioTrack(newTrack: MediaStreamTrack): Boolean {
        val senders = safeCallWithDefault(emptyList()) {
            transceiverCache.getByTrackType(TrackType.TRACK_TYPE_AUDIO).mapNotNull { it.sender }
        }
        if (senders.isEmpty()) {
            logger.d { "[replaceAudioTrack] no audio sender to replace the track on" }
            return false
        }
        return senders.any { sender ->
            safeCallWithDefault(false) { sender.setTrack(newTrack, false) }.also { replaced ->
                logger.d { "[replaceAudioTrack] replaced: $replaced, track: ${newTrack.id()}" }
            }
        }
    }

    /**
     * Sets the maximum bitrate on the live audio sender.
     *
     * Applied through the sender's [RtpParameters], like the video layers, so it takes effect on
     * the running encoder with no renegotiation — the audio bitrate is not carried in the SDP on
     * our side, it rides entirely on the encoding.
     *
     * `setParameters` is called for its result rather than through the `parameters` property:
     * WebRTC validates the encodings and answers with a boolean, and assigning the property throws
     * that answer away, which would report a rejected update as an applied one.
     *
     * @return true when a live audio sender accepted the new parameters.
     */
    internal fun setAudioMaxBitrate(maxBitrateBps: Int): Boolean {
        val senders = audioSenders()
        if (senders.isEmpty()) {
            logger.d { "[setAudioMaxBitrate] no audio sender to apply $maxBitrateBps to" }
            return false
        }
        return senders.any { sender ->
            safeCallWithDefault(false) {
                synchronized(senderParamsLock) {
                    val params = sender.parameters ?: return@safeCallWithDefault false
                    if (params.encodings.isEmpty()) return@safeCallWithDefault false
                    params.encodings.forEach { it.maxBitrateBps = maxBitrateBps }
                    sender.setParameters(params).also { accepted ->
                        logger.d {
                            "[setAudioMaxBitrate] maxBitrateBps: $maxBitrateBps, accepted: $accepted"
                        }
                    }
                }
            }
        }
    }

    /**
     * Whether an audio sender exists to take a bitrate ceiling. No sender is not a refused stage:
     * [computeTransceiverEncodings] reads the published profile when the transceiver is added, so
     * the next publish already has the right ceiling.
     */
    internal fun hasLiveAudioSender(): Boolean = audioSenders().isNotEmpty()

    private fun audioSenders(): List<RtpSender> = safeCallWithDefault(emptyList()) {
        transceiverCache.getByTrackType(TrackType.TRACK_TYPE_AUDIO).mapNotNull { it.sender }
    }

    /**
     * The bitrate the SFU offers for [profile], or null when it named none. The server sends one
     * per profile in `PublishOption.audio_bitrate_profiles`, so a mid-call switch does not have to
     * invent a number — this is what a freshly created audio transceiver would be given.
     */
    internal fun audioBitrateFor(profile: AudioBitrateProfile): Int? = safeCallWithDefault(null) {
        publishOptions.firstOrNull { it.track_type == TrackType.TRACK_TYPE_AUDIO }
            ?.audio_bitrate_profiles
            ?.firstOrNull { it.profile == profile }
            ?.bitrate
            ?.takeIf { it > 0 }
    }

    /**
     * The audio bitrate the SFU negotiated at join for the profile the call joined with, or null
     * when it publishes no audio — the value to restore when a switch to music is undone.
     */
    internal fun negotiatedAudioBitrate(): Int? = safeCallWithDefault(null) {
        publishOptions.firstOrNull { it.track_type == TrackType.TRACK_TYPE_AUDIO }?.bitrate
    }

    /** The maximum bitrate currently set on the live audio sender, or null when unknown. */
    internal fun audioMaxBitrate(): Int? = safeCallWithDefault(null) {
        transceiverCache.getByTrackType(TrackType.TRACK_TYPE_AUDIO)
            .mapNotNull { it.sender?.parameters?.encodings?.firstOrNull()?.maxBitrateBps }
            .firstOrNull()
    }

    @VisibleForTesting
    public fun newTrackFromSource(trackType: TrackType): MediaStreamTrack {
        return when (trackType) {
            TrackType.TRACK_TYPE_AUDIO -> {
                val id = UUID.randomUUID().toString()
                peerConnectionFactory.makeAudioTrack(mediaManager.audioSource, id)
            }

            TrackType.TRACK_TYPE_VIDEO -> {
                val id = UUID.randomUUID().toString()
                peerConnectionFactory.makeVideoTrack(mediaManager.videoSource, id)
            }

            TrackType.TRACK_TYPE_SCREEN_SHARE -> {
                val id = UUID.randomUUID().toString()
                peerConnectionFactory.makeVideoTrack(mediaManager.screenShareVideoSource, id)
            }

            else -> throw IllegalArgumentException("Unknown track type: $trackType")
        }
    }

    @VisibleForTesting
    public fun addTransceiver(
        streamIdList: List<String>,
        captureFormat: CaptureFormat?,
        track: MediaStreamTrack,
        publishOption: PublishOption,
    ) {
        // Guard against orphans: never leave two live transceivers for the same
        // [track_type, publish_option_id]. transceiverCache is keyed by that tuple, so add() would
        // silently overwrite the entry and strand the old transceiver on the PeerConnection, where it
        // keeps emitting a sendonly m-line that SetPublisher.tracks doesn't announce -> SFU rejoin loop.
        // Only stop() (not dispose()): the PC is live and owns the native transceiver; disposing here
        // is a use-after-free on network_thread. It is freed safely when the PC is torn down.
        transceiverCache.get(publishOption)?.let { existing ->
            logger.w {
                "Existing ${publishOption.track_type} transceiver found (publishOptionId=${publishOption.id}); " +
                    "stopping it before adding a new one to avoid an orphaned m-line."
            }
            safeCall { existing.stop() }
            transceiverCache.remove(publishOption)
        }
        val rtpParametersEncodings = computeTransceiverEncodings(
            captureFormat,
            publishOption,
            audioBitrateProfileProvider = { mediaManager.microphone.audioBitrateProfile.value },
            captureFrameRate = captureFrameRate,
        )
        try {
            logger.d {
                "Adding ${publishOption.track_type} transceiver. (trackID: ${track.id()}, sendEncodings: $rtpParametersEncodings)"
            }
            logger.d {
                "Transceiver init details - captureFormat: ${captureFormat?.let { "${it.width}x${it.height}@${it.framerate}fps" } ?: "null"}, publishOption: ${publishOption.track_type}, encodings count: ${rtpParametersEncodings.size}"
            }
            rtpParametersEncodings.forEachIndexed { index, encoding ->
                logger.d {
                    "  Encoding[$index]: ${encoding.stringify()}"
                }
            }
            val transceiver = connection.addTransceiver(
                track,
                RtpTransceiverInit(
                    RtpTransceiverDirection.SEND_ONLY,
                    streamIdList,
                    rtpParametersEncodings,
                ),
            )
            applyDegradationPreference(transceiver, publishOption)
            if (!attachEncryptor(transceiver, publishOption)) {
                // Caching this transceiver would publish plaintext on a call the app believes is
                // encrypted, so drop it instead. Stop only — the PeerConnection owns the native
                // transceiver and disposing here is a use-after-free on network_thread.
                logger.e {
                    "Refusing to publish ${publishOption.track_type}: the encryptor could not be attached."
                }
                safeCall { transceiver.stop() }
                return
            }
            logger.d {
                "Added ${publishOption.track_type} transceiver. (trackID: ${track.id()}, encodings: ${transceiver.sender?.parameters?.encodings?.joinToString { it.stringify() }})"
            }
            transceiverCache.add(publishOption, transceiver)
            val formatKey = publishOption.track_type to publishOption.id
            val formatMaxFps = captureFormat?.maxFps()
            if (formatMaxFps != null) {
                captureFormatMaxFramerates[formatKey] = formatMaxFps
            } else {
                captureFormatMaxFramerates.remove(formatKey)
            }
            // The camera rate may have been measured while this transceiver was being built.
            // Only apply when a measurement exists so we don't undo captureFormat.maxFps().
            if (captureFrameRate != null) {
                applyCaptureFrameRate(publishOption, transceiver.sender)
            }
        } catch (e: Exception) {
            logger.e(e) { "Failed to add transceiver for ${publishOption.track_type}" }
        }
    }

    /**
     * Caps the camera video encodings to the frame rate the camera is actually delivering.
     *
     * A camera asked for 30 fps often runs at 15 fps indoors. With `maxFramerate` left at 30,
     * WebRTC's overuse detector measures encode time against a 30 fps budget, overstates the CPU
     * load, and steps the resolution down on phones that are coping. The change is applied to the
     * live senders without renegotiation, and lifted again when the camera speeds back up.
     *
     * A new rate is only taken over when it moves at least
     * [io.getstream.video.android.core.call.connection.utils.CAPTURE_FRAME_RATE_HYSTERESIS_FPS] away
     * from the one already applied, so measurement jitter (8 / 9 fps) does not call
     * `RtpSender.setParameters` on every window. A real drop or recovery always clears that bar.
     *
     * @param fps The measured camera rate in whole fps, or null when it is not known (the encodings
     * then return to the rate negotiated with the SFU, and the next measurement applies afresh).
     */
    internal fun updateCaptureFrameRate(fps: Int?) {
        val measured = fps?.takeIf { it > 0 }
        synchronized(captureFrameRateLock) {
            if (!shouldApplyCaptureFrameRate(applied = captureFrameRate, measured = measured)) {
                return
            }
            captureFrameRate = measured
        }
        for ((publishOption, transceiver) in transceiverCache.items()) {
            applyCaptureFrameRate(publishOption, transceiver.sender)
        }
    }

    private fun applyCaptureFrameRate(publishOption: PublishOption, sender: RtpSender?) {
        if (publishOption.track_type != TrackType.TRACK_TYPE_VIDEO || sender == null) return
        safeCall {
            synchronized(senderParamsLock) {
                val params = sender.parameters ?: return@safeCall
                val formatMaxFps =
                    captureFormatMaxFramerates[publishOption.track_type to publishOption.id]
                var changed = false
                for (encoding in params.encodings) {
                    val sfuCeiling = sfuMaxFramerates[
                        EncodingKey(publishOption.track_type, publishOption.id, encoding.rid),
                    ] ?: publishOption.fps.takeIf { it > 0 } ?: DEFAULT_ENCODING_MAX_FRAMERATE
                    val ceiling = listOfNotNull(sfuCeiling, formatMaxFps).minOrNull()
                        ?: DEFAULT_ENCODING_MAX_FRAMERATE
                    val target = resolveEncodingMaxFramerate(ceiling, captureFrameRate)
                    if (encoding.maxFramerate != target) {
                        encoding.maxFramerate = target
                        changed = true
                    }
                }
                if (changed) {
                    val accepted = sender.setParameters(params)
                    logger.i {
                        "[updateCaptureFrameRate] captureFps: $captureFrameRate, accepted: $accepted, " +
                            "encodings: ${params.encodings.joinToString { it.stringify() }}"
                    }
                }
            }
        }
    }

    /**
     * Installs the frame encryptor on a freshly added transceiver. Returns false only when the
     * call is encrypted and the encryptor could not be attached, which the caller must treat as a
     * publish failure rather than falling through to sending in the clear.
     */
    private fun attachEncryptor(
        transceiver: RtpTransceiver,
        publishOption: PublishOption,
    ): Boolean {
        val manager = e2eeManager ?: return true
        val sender = transceiver.sender
        if (sender == null) {
            logger.e { "No sender on the ${publishOption.track_type} transceiver to encrypt." }
            return false
        }
        return try {
            val result = manager.encrypt(
                sender,
                publishOption.codec?.name?.asE2EECodecHint(),
                publishOption.track_type.toE2EETrackType(),
            )
            result.exceptionOrNull()?.let { error ->
                logger.e(error) { "Failed to attach the encryptor for ${publishOption.track_type}" }
            }
            result.isSuccess
        } catch (e: Exception) {
            logger.e(e) { "Failed to attach the encryptor for ${publishOption.track_type}" }
            false
        }
    }

    /**
     * Normalises a negotiated codec name into the bare lowercase form the encryption layer expects
     * ("vp9", not "video/VP9"). Publish options carry either spelling.
     *
     * Deliberately not filtered against a known-codec list: the encryption layer takes this string
     * as-is and decides for itself, so a list here would silently drop the hint for anything added
     * to the codec set later.
     */
    private fun String.asE2EECodecHint(): String? =
        lowercase().substringAfterLast('/').trim().takeIf { it.isNotEmpty() }

    fun syncPublishOptions(captureFormat: CaptureFormat?, publishOptions: List<PublishOption>) {
        // enable publishing with new options
        logger.d { "New publish options: $publishOptions" }
        for (publishOption in publishOptions) {
            val trackType = publishOption.track_type
            if (!isPublishing(trackType)) {
                logger.d { "Not publishing $trackType" }
                continue
            }
            if (transceiverCache.has(publishOption)) continue

            val track = newTrackFromSource(publishOption.track_type)
            addTransceiver(emptyList(), captureFormat ?: defaultFormat, track, publishOption)
        }

        // stop publishing with options not required anymore
        for (item in transceiverCache.items()) {
            val (option, transceiver) = item
            // Keep transceivers whose option is still requested by the SFU. Comparing against the
            // cache itself (the previous behaviour) was always true, so every transceiver was torn
            // down on each ChangePublishOptions event — dropping tracks and, because dispose() frees
            // senders the still-live PeerConnection keeps using, hard-crashing native WebRTC.
            val stillRequested = publishOptions.any {
                it.id == option.id && it.track_type == option.track_type
            }
            if (stillRequested) continue
            // Only stop() on a live PeerConnection: the m-line goes inactive/recycled in the next
            // offer. Never dispose() here — the PC still owns the native transceiver/sender and frees
            // it safely at teardown. Disposing mid-session is a use-after-free on network_thread.
            safeCall { transceiver.stop() }
            transceiverCache.remove(option)
        }
    }

    suspend fun unpublishStream(trackType: TrackType) {
        transceiverCache.getByTrackType(trackType).forEach { transceiver ->
            logger.d { "[trackPublishing] Unpublishing track: $trackType" }
            val sender = transceiver.sender
            val senderTrack = sender.track()
            senderTrack?.let { track ->
                val result = track.trySetEnabled(false)
                tracer().trace("unpublishtrack", "$trackType:${track.id()}:$result")
                logTrack(track)
            }
        }
    }

    fun isPublishing(trackType: TrackType): Boolean {
        for (item in transceiverCache.items()) {
            if (item.publishOption.track_type != trackType) continue
            val track = item.transceiver.sender.track() ?: continue
            // enabled() is the publish intent. state() goes ENDED while the capturer restarts
            // and is not a mute, so a ChangePublishOptions event in that window must still
            // attach a new option. iOS gates the same update on primaryTrack.isEnabled.
            if (track.enabled()) return true
        }
        return false
    }

    fun getTrackType(trackId: String): TrackType? {
        for (transceiverId in transceiverCache.items()) {
            val (option, transceiver) = transceiverId
            if (transceiver.sender.track()?.id() == trackId) {
                return option.track_type
            }
        }
        return null
    }

    private fun stopPublishing() {
        logger.d { "Stopping publishing all tracks" }
        this.transceiverCache.items().forEach { transceiverId ->
            safeCall {
                transceiverId.transceiver.stop()
            }
        }
    }

    private fun VideoSender.decompose(): Triple<TrackType, List<VideoLayerSetting>, Int> {
        return Triple(track_type, layers, publish_option_id)
    }

    private fun VideoSender.toPublishOption(): PublishOption {
        return PublishOption(
            track_type = track_type,
            codec = codec,
            bitrate = maxBitRate,
            fps = 30,
            max_spatial_layers = 3,
            max_temporal_layers = 3,
            video_dimension = VideoDimension(1920, 1080),
            id = publish_option_id,
        )
    }

    @VisibleForTesting
    internal fun applyDegradationPreference(
        transceiver: RtpTransceiver,
        publishOption: PublishOption,
    ) {
        val preference = publishOption.degradation_preference.toRtcDegradationPreference()
            ?: return
        safeCall {
            val sender = transceiver.sender ?: return@safeCall
            synchronized(senderParamsLock) {
                val params = sender.parameters ?: return@safeCall
                if (params.degradationPreference == preference) return@safeCall
                params.degradationPreference = preference
                sender.parameters = params
            }
            logger.d {
                "Applied initial degradationPreference=$preference for ${publishOption.track_type} (publishOptionId=${publishOption.id})"
            }
        }
    }

    suspend fun changePublishQuality(videoSender: VideoSender) {
        val (trackType, layers, publishOptionId) = videoSender.decompose()
        val enabledLayers = layers.filter { it.active }
        logger.i {
            "Update publish quality ($publishOptionId-$trackType-${videoSender.codec?.name}), requested layers by SFU: $enabledLayers"
        }

        val sender = transceiverCache.get(videoSender.toPublishOption())?.sender?.takeUnless {
            it.track()?.isDisposed == true
        }

        if (sender == null) {
            logger.w { "Update publish quality, no video sender found." }
            return
        }

        synchronized(senderParamsLock) {
            val params = sender.parameters
            if (params.encodings.isEmpty()) {
                logger.w { "Update publish quality, No suitable video encoding quality found" }
                return
            }

            val codecInUse = params.codecs.firstOrNull()
            val usesSvcCodec = codecInUse != null && isSvcCodec(codecInUse.name)
            var changed = updateEncodings(
                params,
                usesSvcCodec,
                enabledLayers,
                trackType = trackType,
                publishOptionId = publishOptionId,
            )

            val degradationPreference = videoSender.degradation_preference.toRtcDegradationPreference()
            if (degradationPreference != null && params.degradationPreference != degradationPreference) {
                params.degradationPreference = degradationPreference
                changed = true
                logger.i {
                    "Update publish quality, applying degradationPreference=$degradationPreference"
                }
            }

            val activeLayers = params.encodings.filter { it.active }
            if (!changed) {
                logger.i { "Update publish quality, no change: $activeLayers" }
                return
            }

            val accepted = sender.setParameters(params)
            if (!accepted) {
                logger.w { "Update publish quality, setParameters was rejected for rids: $activeLayers" }
            }
            logger.i { "Update publish quality, enabled rids: $activeLayers" }
            activeLayers.forEach { layer ->
                logger.i { "Update publish quality, enabled rid: ${layer.rid}" }
            }
        }
    }

    internal fun updateEncodings(
        params: RtpParameters,
        usesSvcCodec: Boolean,
        enabledLayers: List<VideoLayerSetting>,
        trackType: TrackType,
        publishOptionId: Int,
    ): Boolean {
        val captureFps = if (trackType == TrackType.TRACK_TYPE_VIDEO) {
            listOfNotNull(
                captureFormatMaxFramerates[trackType to publishOptionId],
                captureFrameRate,
            ).minOrNull()
        } else {
            null
        }
        var changed = false
        for (encoder in params.encodings) {
            val layer = if (usesSvcCodec) {
                enabledLayers.firstOrNull()
            } else {
                enabledLayers.find { it.name == encoder.rid }
                    ?: (if (params.encodings.size == 1) enabledLayers.firstOrNull() else null)
            }

            val shouldActivate = (layer?.active == true)
            if (shouldActivate != encoder.active) {
                encoder.active = shouldActivate
                changed = true
            }

            if (layer == null) continue

            val (maxFramerate, scaleResolutionDownBy, maxBitrate, scalabilityMode) = layer.decompose()
            if (scaleResolutionDownBy >= 1 && scaleResolutionDownBy != encoder.scaleResolutionDownBy) {
                encoder.scaleResolutionDownBy = scaleResolutionDownBy
                changed = true
            }
            if (maxBitrate > 0 && maxBitrate != encoder.maxBitrateBps) {
                encoder.maxBitrateBps = maxBitrate
                changed = true
            }
            if (maxFramerate > 0) {
                // Remember what the SFU allows so a later camera rate change can lift the cap again.
                sfuMaxFramerates[EncodingKey(trackType, publishOptionId, encoder.rid)] = maxFramerate
                val target = resolveEncodingMaxFramerate(maxFramerate, captureFps)
                if (target != encoder.maxFramerate) {
                    encoder.maxFramerate = target
                    changed = true
                }
            }
            if (scalabilityMode != encoder.scalabilityMode) {
                encoder.scalabilityMode = scalabilityMode
                changed = true
            }
        }
        return changed
    }

    suspend fun restartIce(debugSource: String) = singleFlightProcessor.run("restartIce") {
        logger.i { "[restartIce] debugSource:$debugSource, negotiate on Restarting ICE connection" }
        negotiate("[restartIce]", true)
    }

    fun getAnnouncedTracks(captureFormat: CaptureFormat?, sdp: String? = null): List<TrackInfo> =
        synchronized(this) {
            val sdpStr = sdp ?: localSdp?.description
            val trackInfos = mutableListOf<TrackInfo>()
            for (transceiverId in transceiverCache.items()
                .filter { it.transceiver.sender.track()?.isDisposed == false }) {
                val (publishOption, transceiver) = transceiverId
                val trackInfo = toTrackInfo(captureFormat, transceiver, publishOption, sdpStr)
                logger.i { "Announced track: $publishOption -> $trackInfo" }
                trackInfos.add(trackInfo)
            }
            return trackInfos
        }

    fun getAnnouncedTracksForReconnect(): List<TrackInfo> {
        val sdp = connection.localDescription?.description
        return getAnnouncedTracks(null, sdp)
    }

    private fun toTrackInfo(
        format: CaptureFormat?,
        transceiver: RtpTransceiver,
        publishOption: PublishOption,
        sdp: String?,
    ): TrackInfo {
        val track = transceiver.sender.track()!!
        val isScreenShare = publishOption.track_type == TrackType.TRACK_TYPE_SCREEN_SHARE
        val captureFormat = if (isScreenShare) {
            publishOption.video_dimension ?: defaultScreenShareFormat.toVideoDimension()
        } else {
            format?.toVideoDimension() ?: publishOption.video_dimension
                ?: defaultFormat.toVideoDimension()
        }
        val isAudio = isAudioTrackType(publishOption.track_type)
        // Layer math only needs dimension + PublishOption — not LIVE/frames. Previously we skipped
        // computeLayers when !LIVE, announced empty layers, and SFU rejected SetPublisher on first
        // join (then we rejoined). Always compute so muted/non-LIVE video still has layers.
        val layers = if (!isAudio) {
            computeLayers(
                captureFormat,
                track,
                publishOption,
            ) ?: transceiverCache.getLayers(publishOption)
        } else {
            null
        }

        transceiverCache.setLayers(publishOption, layers ?: emptyList())
        return TrackInfo(
            track_id = track.id(),
            layers = toVideoLayers(layers ?: emptyList()),
            track_type = publishOption.track_type,
            mid = extractMid(transceiver, transceiverCache.indexOf(publishOption), sdp),
            stereo = false,
            muted = !track.enabled(),
            codec = publishOption.codec,
            publish_option_id = publishOption.id,
        )
    }

    fun extractMid(
        transceiver: RtpTransceiver,
        transceiverIndex: Int,
        sdp: String?,
    ): String {
        // If the transceiver already has a mid, return it
        val transceiverMid = transceiver.mid
        logger.v { "Transceiver mid: $transceiverMid" }
        transceiverMid?.let { return it }

        if (transceiverIndex >= 0) {
            return "$transceiverIndex"
        }

        // If there's no SDP, we can't determine the mid
        if (sdp == null) return ""

        val track = transceiver.sender.track() ?: return ""

        // Parse the SDP using a hypothetical SDP parser.
        // You'll need to replace `SDP.parse(sdp)` with your actual parsing logic.

        val sdpSession = SdpSession()
        sdpSession.parse(sdp)

        // Find the media section that corresponds to this track's kind and msid
        val media = sdpSession.media.firstOrNull { m ->
            m.mline?.type == track.kind() && (m.msid?.value?.contains(track.id()) ?: true)
        }

        logger.v { "Media section (mid): ${media?.mid?.value}" }
        // If we found a media section with a mid defined, return it.
        media?.mid?.let { return it.value }

        // If we didn't find a mid and the index is known, return it; otherwise return empty string.
        return ""
    }

    private fun computeLayers(
        format: VideoDimension,
        track: MediaStreamTrack,
        publishOption: PublishOption,
    ): List<OptimalVideoLayer>? {
        if (isAudioTrackType(publishOption.track_type)) return null
        return findOptimalVideoLayers(format, publishOption)
    }

    private data class LayerDecomposition(
        val maxFramerate: Int,
        val scaleResolutionDownBy: Double,
        val maxBitrate: Int,
        val scalabilityMode: String?,
    )

    private fun VideoLayerSetting.decompose(): LayerDecomposition {
        return LayerDecomposition(
            maxFramerate = this.max_framerate,
            scaleResolutionDownBy = this.scale_resolution_down_by.toDouble(),
            maxBitrate = this.max_bitrate,
            scalabilityMode = this.scalability_mode,
        )
    }
}
