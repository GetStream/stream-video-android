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

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioRecord.READ_BLOCKING
import android.media.projection.MediaProjection
import android.os.Build
import android.os.IBinder
import androidx.annotation.RequiresApi
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.core.telecom.CallEndpointCompat
import com.twilio.audioswitch.AudioDevice
import io.getstream.android.video.generated.models.VideoSettingsResponse
import io.getstream.log.taggedLogger
import io.getstream.result.extractCause
import io.getstream.video.android.core.audio.AudioSwitchController
import io.getstream.video.android.core.audio.AudioSwitchDecorator
import io.getstream.video.android.core.audio.StreamAudioDevice
import io.getstream.video.android.core.audio.StreamAudioDevice.Companion.fromAudio
import io.getstream.video.android.core.audio.StreamAudioDevice.Companion.toAudioDevice
import io.getstream.video.android.core.audio.TelecomAudioEndpointMapper
import io.getstream.video.android.core.audio.UsbAudioInputDevice
import io.getstream.video.android.core.audio.UsbAudioInputDevice.Companion.isUsbInputDevice
import io.getstream.video.android.core.call.video.FilterVideoProcessor
import io.getstream.video.android.core.camera.CameraCharacteristicsValidator
import io.getstream.video.android.core.camera.DefaultCameraCharacteristicsValidator
import io.getstream.video.android.core.dispatchers.DispatcherProvider
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.JetpackTelecomRepository
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCall
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCallAction
import io.getstream.video.android.core.screenshare.StreamScreenShareService
import io.getstream.video.android.core.utils.buildAudioConstraints
import io.getstream.video.android.core.utils.captureAudioSourceFor
import io.getstream.video.android.core.utils.defaultHardwareAudioEffectsEnabled
import io.getstream.video.android.core.utils.defaultSoftwareAudioProcessingEnabled
import io.getstream.video.android.core.utils.mapState
import io.getstream.video.android.core.utils.safeCall
import io.getstream.video.android.core.utils.safeCallWithDefault
import io.getstream.video.android.core.utils.targetAudioMaxBitrateBps
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Capturer
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraEnumerationAndroid
import org.webrtc.CameraVideoCapturer
import org.webrtc.EglBase
import org.webrtc.MediaStreamTrack
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import stream.video.sfu.models.AudioBitrateProfile
import stream.video.sfu.models.VideoDimension
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resumeWithException
import kotlin.jvm.Volatile
import kotlin.time.Duration.Companion.seconds

sealed class DeviceStatus {
    data object NotSelected : DeviceStatus()
    data object Disabled : DeviceStatus()
    data object Enabled : DeviceStatus()
}

data class CameraDeviceWrapped(
    val id: String,
    val characteristics: CameraCharacteristics?,
    val supportedFormats: MutableList<CameraEnumerationAndroid.CaptureFormat>?,
    val maxResolution: Int,
    val direction: CameraDirection?,
)

class SpeakerManager(
    val mediaManager: MediaManagerImpl,
    val microphoneManager: MicrophoneManager,
    val initialVolume: Int? = null,
    val audioUsageProvider: (() -> Int) = { defaultAudioUsage },
) {

    private val logger by taggedLogger("Media:SpeakerManager")

    private var priorVolume: Int? = null
    private val _volume = MutableStateFlow(initialVolume)
    val volume: StateFlow<Int?> = _volume

    /** The status of the audio */
    internal val _status = MutableStateFlow<DeviceStatus>(DeviceStatus.NotSelected)
    val status: StateFlow<DeviceStatus> = _status

    /** Represents whether the speakerphone is enabled */
    public val isEnabled: StateFlow<Boolean> = _status.mapState { it is DeviceStatus.Enabled }

    /** The current audio usage value (USAGE_MEDIA or USAGE_VOICE_COMMUNICATION) */
    private val _audioUsage = MutableStateFlow(audioUsageProvider.invoke())
    val audioUsage: StateFlow<Int> = _audioUsage

    val selectedDevice: StateFlow<StreamAudioDevice?> = microphoneManager.selectedDevice

    val devices: StateFlow<List<StreamAudioDevice>> = microphoneManager.devices

    private val _speakerPhoneEnabled = MutableStateFlow(true)
    val speakerPhoneEnabled: StateFlow<Boolean> = _speakerPhoneEnabled

    internal var selectedBeforeSpeaker: StreamAudioDevice? = null

    internal fun updateSpeakerPhoneEnabled(enabled: Boolean) {
        _speakerPhoneEnabled.value = enabled
    }

    internal fun enable(fromUser: Boolean = true) {
        if (fromUser) {
            _status.value = DeviceStatus.Enabled
        }
        setSpeakerPhone(true)
    }

    fun disable(fromUser: Boolean = true) {
        if (fromUser) {
            _status.value = DeviceStatus.Disabled
        }
        setSpeakerPhone(false)
    }

    /**
     * Enable or disable the speakerphone.
     */
    fun setEnabled(enabled: Boolean, fromUser: Boolean = true) {
        logger.i { "setEnabled $enabled" }
        if (enabled) {
            enable(fromUser = fromUser)
        } else {
            disable(fromUser = fromUser)
        }
    }

    /**
     * Enables or disables the speakerphone.
     *
     * When the speaker is disabled the device that gets selected next is by default the first device
     * that is NOT a speakerphone. To override this use [defaultFallback].
     * If you want the earpice to be selected if the speakerphone is disabled do
     * ```kotlin
     * setSpeakerPhone(enable, StreamAudioDevice.Earpiece)
     * ```
     *
     * @param enable if true, enables the speakerphone, if false disables it and selects another device.
     * @param defaultFallback when [enable] is false this is used to select the next device after the speaker.
     * */
    fun setSpeakerPhone(enable: Boolean, defaultFallback: StreamAudioDevice? = null) {
        microphoneManager.enforceSetup(preferSpeaker = enable) {
            val devices = devices.value
            if (enable) {
                val speaker =
                    devices.filterIsInstance<StreamAudioDevice.Speakerphone>().firstOrNull()
                selectedBeforeSpeaker = selectedDevice.value.takeUnless {
                    it is StreamAudioDevice.Speakerphone
                } ?: devices.firstOrNull {
                    it !is StreamAudioDevice.Speakerphone
                }

                logger.d { "#deviceDebug; selectedBeforeSpeaker: $selectedBeforeSpeaker" }

                _speakerPhoneEnabled.value = true
                microphoneManager.select(speaker)
            } else {
                _speakerPhoneEnabled.value = false
                // Prefer a connected headset (Bluetooth, then wired) when turning speaker off,
                // unless the caller specified an explicit defaultFallback.
                val defaultFallbackFromType = defaultFallback?.let {
                    devices.filterIsInstance(defaultFallback::class.java)
                }?.firstOrNull()

                val preferredHeadset =
                    devices.filterIsInstance<StreamAudioDevice.BluetoothHeadset>().firstOrNull()
                        ?: devices.filterIsInstance<StreamAudioDevice.WiredHeadset>().firstOrNull()

                val firstNonSpeaker = devices.firstOrNull { it !is StreamAudioDevice.Speakerphone }

                val fallback: StreamAudioDevice? = when {
                    defaultFallbackFromType != null -> defaultFallbackFromType
                    preferredHeadset != null -> preferredHeadset
                    selectedBeforeSpeaker != null &&
                        selectedBeforeSpeaker !is StreamAudioDevice.Speakerphone &&
                        devices.contains(selectedBeforeSpeaker) -> selectedBeforeSpeaker

                    else -> firstNonSpeaker
                }

                microphoneManager.select(fallback)
            }
        }
    }

    /**
     * Set the volume as a percentage, 0-100
     */
    fun setVolume(volumePercentage: Int) {
        microphoneManager.enforceSetup {
            microphoneManager.audioManager?.let {
                val max = it.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
                val level = max / 100 * volumePercentage
                _volume.value = volumePercentage
                it.setStreamVolume(AudioManager.STREAM_VOICE_CALL, level, 0)
            }
        }
    }

    fun pause() {
        priorVolume = _volume.value
        setVolume(0)
    }

    fun resume() {
        priorVolume?.let {
            if (it > 0) {
                setVolume(it)
            }
        }
    }

    /**
     * Set the audio usage value.
     * This allows toggling between USAGE_MEDIA and USAGE_VOICE_COMMUNICATION.
     * Updates the StateFlow immediately for responsive UI, then attempts to update the ADM.
     * If the ADM update fails, the StateFlow is rolled back to the previous value.
     *
     * @param audioUsage The audio usage value to set (e.g., AudioAttributes.USAGE_MEDIA or AudioAttributes.USAGE_VOICE_COMMUNICATION)
     * @return true if the update was successful, false otherwise
     */
    fun setAudioUsage(audioUsage: Int): Boolean {
        logger.i { "setAudioUsage: $audioUsage" }

        val success = mediaManager.call.peerConnectionFactory.updateAudioTrackUsage(audioUsage)
        if (success) {
            _audioUsage.value = audioUsage
            logger.d { "setAudioUsage: successfully updated audio usage to $audioUsage" }
            return true
        } else {
            // Rollback to previous value if ADM update failed
            logger.w { "setAudioUsage: failed to update audio usage to $audioUsage" }
            return false
        }
    }
}

class ScreenShareManager internal constructor(
    val mediaManager: MediaManagerImpl,
    val eglBaseContext: EglBase.Context,
    private val screenCapturerFactory: (
        Intent?,
        MediaProjection.Callback,
    ) -> ScreenCapturerAndroid,
) {

    companion object {
        // TODO: This could be configurable by the client
        internal val screenShareResolution = VideoDimension(1920, 1080)
        internal val screenShareBitrate = 1_000_000
        internal val screenShareFps = 15
        private const val INPUT_NUM_OF_CHANNELS = 1 // 1 for mono, 2 for stereo output

        // Requested size of each recorded buffer provided to the client.
        private const val CALLBACK_BUFFER_SIZE_MS = 10

        // Average number of callbacks per second.
        private const val BUFFERS_PER_SECOND = 1000 / CALLBACK_BUFFER_SIZE_MS

        // Bits per sample (16-bit PCM)
        private const val INPUT_BITS_PER_SAMPLE = 16
    }

    /**
     * Production entry point. Tests pass a capturer through the internal constructor.
     */
    constructor(
        mediaManager: MediaManagerImpl,
        eglBaseContext: EglBase.Context,
    ) : this(
        mediaManager,
        eglBaseContext,
        { permissionData, callback ->
            ScreenCapturerAndroid(permissionData, callback)
        },
    )

    private val logger by taggedLogger("Media:ScreenShareManager")

    private val _status = MutableStateFlow<DeviceStatus>(DeviceStatus.NotSelected)
    val status: StateFlow<DeviceStatus> = _status

    public val isEnabled: StateFlow<Boolean> = _status.mapState { it is DeviceStatus.Enabled }

    private val _audioEnabled = MutableStateFlow<Boolean>(false)

    /** Represents whether screen share audio is enabled */
    public val audioEnabled: StateFlow<Boolean> = _audioEnabled

    private lateinit var screenCapturerAndroid: ScreenCapturerAndroid
    private var screenCapturerDisposed = false
    internal lateinit var surfaceTextureHelper: SurfaceTextureHelper
    private var surfaceTextureHelperDisposed = false
    private var setupCompleted = false

    internal fun hasSurfaceTextureHelper(): Boolean =
        ::surfaceTextureHelper.isInitialized && !surfaceTextureHelperDisposed

    /** Written when a share is published and read from [disable] on the caller thread. */
    @Volatile
    private var isScreenSharing = false
    private var mediaProjectionPermissionResultData: Intent? = null
    private var mediaProjection: MediaProjection? = null
    private var screenAudioRecord: AudioRecord? = null
    private val inputSampleRate = 48000 // Standard WebRTC sample rate

    /**
     * Bumped on every enable/disable so a late service callback cannot start a cancelled share.
     * The start coroutine and the caller thread both write this.
     */
    @Volatile
    private var shareAttempt = 0

    /** The attempt that owns the in-flight bind. */
    @Volatile
    private var boundShareAttempt = 0

    /** Written from the start coroutine and read from [disable] on the caller thread. */
    @Volatile
    private var screenShareServiceBound = false

    /** The connection published for [boundShareAttempt]. Each attempt binds its own. */
    @Volatile
    private var boundConnection: ServiceConnection? = null

    /**
     * Covers ownership updates, [android.content.Context.bindService], publication of
     * [screenShareServiceBound], and the unbind of a superseded attempt. Held across
     * the bind so an older attempt cannot unbind a connection a newer attempt has
     * already published.
     */
    private val screenShareBindLock = Any()
    private var shareRequestedByUser = true

    // ByteBuffer for reading screen audio on demand
    private var screenAudioBuffer: ByteBuffer? = null

    /**
     * Binding only means the service process is up. Capture starts from
     * [StreamScreenShareService.LocalBinder.setForegroundListener], which fires after
     * [android.app.Service.startForeground] has returned with the media-projection type.
     *
     * Each attempt gets its own connection. The bind, the flag publish, and a
     * superseded unbind share [screenShareBindLock], so an older start cannot drop
     * a newer attempt's binding.
     */
    private fun connectionFor(attempt: Int): ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            val localBinder = service as StreamScreenShareService.LocalBinder
            localBinder.setForegroundListener { started ->
                if (attempt != shareAttempt) {
                    return@setForegroundListener
                }
                if (started) {
                    onMediaProjectionForegroundReady(attempt)
                } else {
                    onMediaProjectionForegroundFailed(attempt)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            // BIND_AUTO_CREATE keeps this connection registered after a disconnect.
            // The flag is cleared only next to unbindService.
        }
    }

    fun enable(mediaProjectionPermissionResultData: Intent, fromUser: Boolean = true, includeAudio: Boolean = false) {
        if (mediaManager.isReleased()) {
            logger.w { "MediaManager already cleaned up; ignoring screen share enable" }
            return
        }
        // A second start would stop the foreground service, then bail because a share is
        // already running, leaving capture going with no media-projection service.
        if (isScreenSharing) {
            logger.w { "Screen share is already running" }
            return
        }
        if (!setup()) {
            logger.w { "Screen share setup failed; ignoring screen share enable" }
            return
        }
        shareRequestedByUser = fromUser
        _audioEnabled.value = includeAudio
        startScreenShare(mediaProjectionPermissionResultData)
    }

    fun disable(fromUser: Boolean = true) {
        // The attempt bump and the sharing flag change together. A publish checks the
        // attempt under this lock and sets the flag before it releases, so it cannot
        // land after this disable has decided there is nothing to stop.
        val wasSharing = synchronized(screenShareBindLock) {
            shareAttempt++
            val sharing = isScreenSharing
            isScreenSharing = false
            sharing
        }
        if (fromUser) {
            _status.value = DeviceStatus.Disabled
        }
        _audioEnabled.value = false

        if (wasSharing) {
            mediaManager.screenShareTrack.setEnabled(false)
            runCatching { screenCapturerAndroid.stopCapture() }
            stopScreenAudioCapture()
        }
        stopScreenShareService()
    }

    /**
     * Stops a running share and releases the capture EGL helper. Does not touch
     * [MediaManagerImpl.screenShareTrack]: that getter creates a track, and leave has already
     * disposed it. The helper is created in [setup] and is not released by [disable].
     */
    internal fun cleanup() {
        synchronized(screenShareBindLock) {
            shareAttempt++
            isScreenSharing = false
        }
        _status.value = DeviceStatus.Disabled
        _audioEnabled.value = false
        disposeScreenCapturer()
        stopScreenAudioCapture()
        stopScreenShareService()
        disposeSurfaceTextureHelper()
        setupCompleted = false
    }

    private fun disposeScreenCapturer() {
        if (!::screenCapturerAndroid.isInitialized || screenCapturerDisposed) return
        try {
            runCatching { screenCapturerAndroid.stopCapture() }
            runCatching { screenCapturerAndroid.dispose() }
        } finally {
            screenCapturerDisposed = true
        }
    }

    private fun disposeSurfaceTextureHelper() {
        if (!::surfaceTextureHelper.isInitialized || surfaceTextureHelperDisposed) return
        try {
            runCatching { surfaceTextureHelper.dispose() }
        } finally {
            surfaceTextureHelperDisposed = true
        }
    }

    /**
     * Called only after the media-projection foreground service is running.
     * The track and enabled status are published after [ScreenCapturerAndroid.startCapture] returns.
     */
    private fun onMediaProjectionForegroundReady(attempt: Int) {
        if (
            isScreenSharing ||
            attempt != shareAttempt ||
            mediaManager.isReleased() ||
            !hasSurfaceTextureHelper()
        ) {
            return
        }

        try {
            disposeScreenCapturer()
            screenCapturerAndroid = screenCapturerFactory(
                mediaProjectionPermissionResultData,
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        super.onStop()
                        // The system menu stops this projection. A stop of a capturer whose
                        // attempt was already cancelled must not tear down a newer share.
                        if (attempt == shareAttempt) {
                            disable()
                        }
                    }
                },
            )
            screenCapturerDisposed = false
            screenCapturerAndroid.initialize(
                surfaceTextureHelper,
                mediaManager.context,
                mediaManager.screenShareVideoSource.capturerObserver,
            )
            screenCapturerAndroid.startCapture(
                screenShareResolution.width,
                screenShareResolution.height,
                0,
            )
            // disable() can run from the projection callback before startCapture returns.
            // isScreenSharing is still false then, so disable() does not stop this capturer.
            if (attempt != shareAttempt) {
                runCatching { screenCapturerAndroid.stopCapture() }
                return
            }
            val startedProjection = screenCapturerAndroid.mediaProjection
            mediaProjection = startedProjection
            if (_audioEnabled.value) {
                startScreenAudioCapture()
            }
            val startedAudio = screenAudioRecord
            // The check above is outside the lock. disable() can still run before the
            // publish and stop the service while isScreenSharing is false. The last
            // check and these writes share the lock with disable()'s attempt bump.
            val published = synchronized(screenShareBindLock) {
                if (attempt != shareAttempt) {
                    false
                } else {
                    isScreenSharing = true
                    try {
                        mediaManager.screenShareTrack.setEnabled(true)
                    } catch (t: Exception) {
                        isScreenSharing = false
                        throw t
                    }
                    if (attempt != shareAttempt) {
                        isScreenSharing = false
                        false
                    } else {
                        if (shareRequestedByUser) {
                            _status.value = DeviceStatus.Enabled
                        }
                        true
                    }
                }
            }
            if (!published) {
                runCatching { screenCapturerAndroid.stopCapture() }
                val audioStillOurs = screenAudioRecord === startedAudio && startedAudio != null
                if (attempt == shareAttempt || audioStillOurs) {
                    runCatching { stopScreenAudioCapture() }
                } else if (mediaProjection === startedProjection) {
                    mediaProjection = null
                }
                return
            }
        } catch (t: Exception) {
            logger.e(t) { "Failed to start screen capture" }
            val startedAudio = screenAudioRecord
            if (::screenCapturerAndroid.isInitialized) {
                runCatching { screenCapturerAndroid.stopCapture() }
            }
            // Recording can be running before setEnabled throws. disable() does not
            // stop it while isScreenSharing is still false, and stopCapture can
            // re-enter disable() and bump the attempt. Release the record this
            // attempt started unless a newer attempt has already replaced it.
            val audioStillOurs = screenAudioRecord === startedAudio && startedAudio != null
            if (attempt == shareAttempt || audioStillOurs) {
                runCatching { stopScreenAudioCapture() }
            }
            // A newer attempt owns the service and the published status.
            if (attempt != shareAttempt) {
                return
            }
            isScreenSharing = false
            mediaProjection = null
            _audioEnabled.value = false
            runCatching { mediaManager.screenShareTrack.setEnabled(false) }
            if (shareRequestedByUser) {
                _status.value = DeviceStatus.Disabled
            }
            synchronized(screenShareBindLock) {
                if (attempt == shareAttempt) {
                    stopScreenShareService()
                }
            }
        }
    }

    private fun onMediaProjectionForegroundFailed(attempt: Int) {
        synchronized(screenShareBindLock) {
            if (attempt != shareAttempt) {
                return
            }
            logger.e { "Screen share foreground service did not start" }
            _audioEnabled.value = false
            if (shareRequestedByUser) {
                _status.value = DeviceStatus.Disabled
            }
            stopScreenShareService()
        }
    }

    private fun stopScreenShareService() {
        synchronized(screenShareBindLock) {
            val connection = boundConnection
            if (screenShareServiceBound && connection != null) {
                runCatching { mediaManager.context.unbindService(connection) }
                screenShareServiceBound = false
                boundConnection = null
            }
            mediaManager.context.stopService(
                Intent(mediaManager.context, StreamScreenShareService::class.java),
            )
        }
    }

    /**
     * Gets the next set of screen audio bytes on demand by reading directly from AudioRecord.
     * Returns null if screen audio capture is not active.
     * This method is called from the AudioBufferCallback in StreamPeerConnectionFactory when mixing is needed.
     *
     * @param bytesRequested The number of bytes requested
     * @return ByteBuffer containing the requested bytes (may have fewer bytes if not enough data is available), or null if no data
     */
    internal fun getScreenAudioBytes(bytesRequested: Int): ByteBuffer? {
        val record = screenAudioRecord ?: return null

        if (bytesRequested <= 0) return null

        // Ensure buffer has enough capacity
        val buffer = screenAudioBuffer?.takeIf { it.capacity() >= bytesRequested }
            ?: ByteBuffer.allocateDirect(bytesRequested).also { screenAudioBuffer = it }

        buffer.clear()
        buffer.limit(bytesRequested)

        // Read directly from AudioRecord using READ_BLOCKING mode
        val bytesRead = record.read(buffer, bytesRequested, READ_BLOCKING)

        if (bytesRead > 0) {
            buffer.limit(bytesRead)
            // Return a duplicate to avoid position/limit conflicts with concurrent access
            return buffer
        }

        return null
    }

    /**
     * Starts capturing screen audio using AudioRecord with AudioPlaybackCaptureConfiguration.
     */
    private fun startScreenAudioCapture() {
        val mediaProj = mediaProjection ?: run {
            logger.e { "MediaProjection is null, cannot start screen audio capture" }
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            logger.w { "Screen audio capture requires Android Q (API 29) or higher" }
            return
        }

        if (ActivityCompat.checkSelfPermission(
                mediaManager.context,
                Manifest.permission.RECORD_AUDIO,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            logger.w { "RECORD_AUDIO permission not granted, cannot capture screen audio" }
            return
        }

        try {
            // Calculate buffer size using the correct formula
            val bytesPerFrame: Int = INPUT_NUM_OF_CHANNELS * (INPUT_BITS_PER_SAMPLE / 8)
            val capacity = bytesPerFrame * (inputSampleRate / BUFFERS_PER_SECOND)

            // Create ByteBuffer for reading audio on demand
            screenAudioBuffer = ByteBuffer.allocateDirect(capacity)

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(inputSampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()

            val playbackConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .build()

            screenAudioRecord = AudioRecord.Builder()
                .setAudioFormat(format)
                .setAudioPlaybackCaptureConfig(playbackConfig)
                .build()

            screenAudioRecord?.startRecording()

            logger.d { "Screen audio capture started" }
        } catch (e: Exception) {
            logger.e(e) { "Failed to start screen audio capture" }
        }
    }

    /**
     * Stops capturing screen audio and releases resources.
     */
    private fun stopScreenAudioCapture() {
        try {
            screenAudioRecord?.stop()
            screenAudioRecord?.release()
            screenAudioRecord = null
            logger.d { "Screen audio capture stopped" }
        } catch (e: Exception) {
            logger.e(e) { "Error stopping screen audio capture" }
        }

        // Note: MediaProjection is managed by ScreenCapturerAndroid and will be stopped
        // when screenCapturerAndroid.stopCapture() is called, so we don't need to stop it here
        mediaProjection = null
        screenAudioBuffer = null
    }

    private fun startScreenShare(mediaProjectionPermissionResultData: Intent) {
        // Invalidate an in-flight start before stopping its service, so its callback cannot publish.
        // The bump and the unbind share the lock so this cannot clear a binding that a newer
        // attempt has already published.
        val attempt = synchronized(screenShareBindLock) {
            val next = ++shareAttempt
            boundShareAttempt = next
            stopScreenShareService()
            next
        }
        mediaManager.scope.launch {
            if (attempt != shareAttempt) {
                return@launch
            }
            this@ScreenShareManager.mediaProjectionPermissionResultData =
                mediaProjectionPermissionResultData

            // Capture waits until the service reports that startForeground has returned.
            val intent = StreamScreenShareService.createIntent(
                mediaManager.context,
                mediaManager.call.cid,
            )
            ContextCompat.startForegroundService(mediaManager.context, intent)
            val connection = connectionFor(attempt)
            val failedToBind = synchronized(screenShareBindLock) {
                if (attempt != shareAttempt) {
                    if (boundShareAttempt == attempt) {
                        stopScreenShareService()
                    }
                    return@synchronized false
                }
                val bound = mediaManager.context.bindService(
                    intent,
                    connection,
                    Context.BIND_AUTO_CREATE,
                )
                // Another thread cannot change the attempt while this lock is held.
                // bindService can still reenter on this thread, and that callback must
                // not leave this attempt's connection published over the share it started.
                // disable() takes the same lock, so it cannot observe the bind as
                // unpublished and skip unbindService.
                if (boundShareAttempt == attempt) {
                    if (bound) {
                        boundConnection = connection
                    }
                    screenShareServiceBound = bound
                } else if (bound) {
                    runCatching { mediaManager.context.unbindService(connection) }
                }
                if (attempt != shareAttempt) {
                    if (boundShareAttempt == attempt) {
                        if (bound) {
                            stopScreenShareService()
                        } else {
                            mediaManager.context.stopService(intent)
                        }
                    }
                    return@synchronized false
                }
                !bound
            }
            if (failedToBind) {
                onMediaProjectionForegroundFailed(attempt)
            }
        }
    }

    private fun setup(): Boolean {
        if (mediaManager.isReleased()) {
            return false
        }
        if (setupCompleted && hasSurfaceTextureHelper()) {
            return true
        }

        disposeSurfaceTextureHelper()
        val helper = SurfaceTextureHelper.create("CaptureThread", eglBaseContext) ?: return false
        surfaceTextureHelper = helper
        surfaceTextureHelperDisposed = false
        setupCompleted = true
        return true
    }
}

/**
 * The Microphone manager makes it easy to use your microphone in a call
 *
 * @sample
 *
 * val call = client.call("default", "123")
 * val microphone = call.microphone
 *
 * microphone.enable() // enable the microphone
 * microphone.disable() // disable the microphone
 * microphone.setEnabled(true) // enable the microphone
 * microphone.setSpeaker(true) // enable the speaker
 *
 * microphone.listDevices() // return stateflow with the list of available devices
 * microphone.status // the status of the microphone
 * microphone.selectedDevice // the selected device
 * microphone.speakerPhoneEnabled // the status of the speaker. true/false
 */
class MicrophoneManager(
    val mediaManager: MediaManagerImpl,
    @Deprecated("Use audioUsageProvider instead", replaceWith = ReplaceWith("audioUsageProvider"))
    val audioUsage: Int,
    val audioUsageProvider: (() -> Int),
) {
    private companion object {
        val TELECOM_ENDPOINT_WAIT_TIMEOUT = 2.seconds
    }

    // Internal data
    private val logger by taggedLogger("Media:MicrophoneManager")

    private var audioHandler: AudioSwitchDecorator? = null
    private val handedOffAudioHandlers = mutableListOf<AudioSwitchDecorator>()
    private var telecomAudioObserverJob: Job? = null
    private var observedTelecomRepository: JetpackTelecomRepository? = null
    private var telecomRepositoryListener: ((JetpackTelecomRepository?) -> Unit)? = null
    private var telecomAudioRoutingActive: Boolean = false
    private var pendingTelecomSetupCallback: (() -> Unit)? = null

    private var setupCompleted = AtomicBoolean(false)
    private val telecomEndpointSwitchCoordinator = TelecomEndpointSwitchCoordinator()
    internal var audioManager: AudioManager? = null
    internal var priorStatus: DeviceStatus? = null

    // USB audio device detection (API 23+)
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private val _usbInputDevices = MutableStateFlow<List<UsbAudioInputDevice>>(emptyList())

    /**
     * List of detected USB audio input devices.
     *
     * These devices are detected using Android's AudioDeviceCallback API and include
     * USB microphones that may not appear in [devices] because AudioSwitch only
     * detects devices with both input and output capabilities.
     *
     * Requires Android M (API 23) or higher.
     */
    val usbInputDevices: StateFlow<List<UsbAudioInputDevice>> = _usbInputDevices

    private val _selectedUsbDevice = MutableStateFlow<UsbAudioInputDevice?>(null)

    /**
     * The currently selected USB input device, or null if using default routing.
     */
    val selectedUsbDevice: StateFlow<UsbAudioInputDevice?> = _selectedUsbDevice

    // Exposed state
    private val _status = MutableStateFlow<DeviceStatus>(DeviceStatus.NotSelected)

    /** The status of the audio */
    val status: StateFlow<DeviceStatus> = _status

    /** Represents whether the audio is enabled */
    public val isEnabled: StateFlow<Boolean> = _status.mapState { it is DeviceStatus.Enabled }

    private val _selectedDevice = MutableStateFlow<StreamAudioDevice?>(null)
    internal var nonHeadsetFallbackDevice: StreamAudioDevice? = null

    /** Currently selected device */
    val selectedDevice: StateFlow<StreamAudioDevice?> = _selectedDevice

    private val _devices = MutableStateFlow<List<StreamAudioDevice>>(emptyList())

    /** List of available devices. */
    val devices: StateFlow<List<StreamAudioDevice>> = _devices

    private val _audioBitrateProfile =
        MutableStateFlow<AudioBitrateProfile>(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
        )

    /**
     * The audio bitrate profile currently in force — observe this to drive a music/voice toggle.
     *
     * Only moves when the profile actually took. Set before joining it always does, since the
     * pipeline is then built from it. On a running call it moves only if every reachable stage
     * accepted the change; otherwise it keeps reporting the previous profile, so a toggle bound to
     * it snaps back rather than claiming a switch the audio did not make, and
     * [setAudioBitrateProfile] fails naming the stages that refused.
     */
    val audioBitrateProfile: StateFlow<AudioBitrateProfile> = _audioBitrateProfile

    /**
     * The platform (hardware) noise suppressor and echo canceller state this call has asked the
     * device for. Derived from [audioBitrateProfile] alone — on, except under MUSIC_HIGH_QUALITY
     * or below Android Q. There is no per-stage setter, so the two cannot disagree.
     */
    private var hardwareNoiseSuppressorEnabled =
        defaultHardwareAudioEffectsEnabled(_audioBitrateProfile.value)

    /**
     * Whether WebRTC's own software audio processing — echo cancellation, noise suppression,
     * automatic gain control, high-pass filter — is applied to captured audio. A separate stage
     * from [hardwareNoiseSuppressorEnabled], which runs in the audio device module. Also derived
     * from [audioBitrateProfile] alone.
     */
    private var softwareAudioProcessingEnabled =
        defaultSoftwareAudioProcessingEnabled(_audioBitrateProfile.value)

    /** The value audio sources are built with; see [softwareAudioProcessingEnabled]. */
    internal val effectiveSoftwareAudioProcessingEnabled: Boolean
        get() = softwareAudioProcessingEnabled

    private val _communicationAudioModeEnabled = MutableStateFlow(true)

    /**
     * Whether the device is being asked to stay in `AudioManager.MODE_IN_COMMUNICATION`, which is
     * where a call puts it by default, rather than `AudioManager.MODE_NORMAL`.
     *
     * Follows [audioBitrateProfile] — off under MUSIC_HIGH_QUALITY. Not a public knob:
     * the profile decides the mode so this state and [audioBitrateProfile] cannot disagree.
     */
    internal val communicationAudioModeEnabled: StateFlow<Boolean> = _communicationAudioModeEnabled

    // API
    /** Enable the audio, the rtc engine will automatically inform the SFU */
    internal fun enable(fromUser: Boolean = true) {
        enforceSetup {
            if (fromUser) {
                _status.value = DeviceStatus.Enabled
            }
            mediaManager.runOnAudioTrackIfAvailable { it.trySetEnabled(true) }
        }
    }

    fun pause(fromUser: Boolean = true) {
        enforceSetup {
            // pause the microphone, and when resuming switched back to the previous state
            priorStatus = _status.value
            disable(fromUser = fromUser)
        }
    }

    fun resume(fromUser: Boolean = true) {
        enforceSetup {
            priorStatus?.let {
                if (it == DeviceStatus.Enabled) {
                    enable(fromUser = fromUser)
                }
            }
        }
    }

    /** Disable the audio track. Audio is still captured, but not send.
     * This allows for the "you are muted" toast to indicate you are talking while muted */
    fun disable(fromUser: Boolean = true) {
        enforceSetup {
            if (fromUser) {
                _status.value = DeviceStatus.Disabled
            }
            mediaManager.runOnAudioTrackIfAvailable { it.trySetEnabled(false) }
        }
    }

    /**
     * Disables the microphone state and any already-created audio track without running [setup].
     * Used on call leave so leaving a call that never initialized audio routing does not start
     * AudioSwitch or lazily build a new native track.
     */
    internal fun disableWithoutSetup(fromUser: Boolean = true) {
        if (fromUser) {
            _status.value = DeviceStatus.Disabled
        }
        mediaManager.disableAudioTrackIfCreated()
    }

    /**
     * Enable or disable the microphone
     */
    fun setEnabled(enabled: Boolean, fromUser: Boolean = true) {
        if (enabled) {
            enable(fromUser = fromUser)
        } else {
            disable(fromUser = fromUser)
        }
    }

    /**
     * Select a specific device
     */
    fun select(device: StreamAudioDevice?) {
        logger.i { "[select] selecting device $device" }
        val telecomOwned = synchronized(this) { isTelecomOwnedRoutingLocked() }
        if (!telecomOwned) {
            ifAudioHandlerInitialized { it.selectDevice(device?.toAudioDevice()) }
        }

        // For Telecom-managed calls, the Telecom framework is the sole owner of audio routing.
        // Route the switch through the Telecom API without invoking AudioSwitch so the two
        // routing layers do not fight each other.
        val pendingEndpointWaitJob = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val requestToken = telecomEndpointSwitchCoordinator.beginRequest {
                _selectedDevice.value = device
            }
            requestTelecomEndpointSwitch(device, requestToken)
        } else {
            _selectedDevice.value = device
            null
        }
        pendingEndpointWaitJob?.start()

        if (device !is StreamAudioDevice.Speakerphone && mediaManager.speaker.isEnabled.value == true) {
            mediaManager.speaker._status.value = DeviceStatus.Disabled
        }

        if (device is StreamAudioDevice.Speakerphone) {
            mediaManager.speaker._status.value = DeviceStatus.Enabled
        }

        if (device !is StreamAudioDevice.BluetoothHeadset && device !is StreamAudioDevice.WiredHeadset) {
            nonHeadsetFallbackDevice = device
        }
    }

    /**
     * When a call is registered with the Android Telecom framework, the framework owns audio
     * routing. This function routes device selections through the Telecom endpoint API.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    private fun requestTelecomEndpointSwitch(
        device: StreamAudioDevice?,
        requestToken: TelecomEndpointSwitchCoordinator.RequestToken,
    ): Job? {
        if (device == null) return null
        val telecomRepository = mediaManager.call.state.jetpackTelecomRepository ?: return null
        val telecomCall =
            telecomRepository.currentCall.value as? TelecomCall.Registered ?: return null

        val targetEndpointType = TelecomAudioEndpointMapper.toEndpointType(device) ?: return null

        val endpoint = TelecomAudioEndpointMapper.findMatchingEndpoint(
            telecomCall.availableCallEndpoints,
            device,
        )

        if (endpoint == null) {
            logger.w {
                "[requestTelecomEndpointSwitch] No Telecom endpoint of type=$targetEndpointType " +
                    "available; waiting up to $TELECOM_ENDPOINT_WAIT_TIMEOUT; " +
                    "available=${telecomCall.availableCallEndpoints.map { it.name }}"
            }

            val pendingEndpointWaitJob = mediaManager.scope.launch(start = CoroutineStart.LAZY) {
                val availableEndpoint = withTimeoutOrNull(TELECOM_ENDPOINT_WAIT_TIMEOUT) {
                    telecomRepository.currentCall.mapNotNull { call ->
                        (call as? TelecomCall.Registered)
                            ?.takeIf { it.id == telecomCall.id }
                            ?.availableCallEndpoints
                            ?.let { endpoints ->
                                TelecomAudioEndpointMapper.findMatchingEndpoint(endpoints, device)
                            }
                    }.first()
                }

                if (availableEndpoint == null) {
                    logger.w {
                        "[requestTelecomEndpointSwitch] Telecom endpoint of " +
                            "type=$targetEndpointType did not appear within " +
                            TELECOM_ENDPOINT_WAIT_TIMEOUT
                    }
                    return@launch
                }

                telecomEndpointSwitchCoordinator.runIfCurrent(requestToken) {
                    if (_selectedDevice.value != device) {
                        return@runIfCurrent
                    }

                    val currentCall =
                        (telecomRepository.currentCall.value as? TelecomCall.Registered)
                            ?.takeIf { it.id == telecomCall.id }
                            ?: return@runIfCurrent
                    switchTelecomEndpoint(currentCall, availableEndpoint)
                }
            }
            return if (
                telecomEndpointSwitchCoordinator.tryRegisterPendingJob(
                    requestToken,
                    pendingEndpointWaitJob,
                )
            ) {
                pendingEndpointWaitJob
            } else {
                pendingEndpointWaitJob.cancel()
                null
            }
        }

        telecomEndpointSwitchCoordinator.runIfCurrent(requestToken) {
            switchTelecomEndpoint(telecomCall, endpoint)
        }
        return null
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun switchTelecomEndpoint(
        telecomCall: TelecomCall.Registered,
        endpoint: CallEndpointCompat,
    ) {
        if (telecomCall.currentCallEndpoint?.identifier == endpoint.identifier) {
            logger.d { "[switchTelecomEndpoint] Telecom endpoint already set to '${endpoint.name}'" }
            return
        }

        logger.i {
            "[switchTelecomEndpoint] Switching Telecom endpoint to " +
                "'${endpoint.name}' (type=${endpoint.type})"
        }
        telecomCall.processAction(TelecomCallAction.SwitchAudioEndpoint(endpoint.identifier))
    }

    /**
     * List the devices, returns a stateflow with audio devices
     */
    fun listDevices(): StateFlow<List<StreamAudioDevice>> {
        setup()
        return devices
    }

    // ==================== USB Audio Input Device Support ====================

    /**
     * Sets up USB audio device detection using Android's AudioDeviceCallback.
     *
     * This detects USB input devices (microphones),
     * such as the Rode Wireless Go II and other professional USB microphones.
     *
     * Requires Android M (API 23) or higher.
     */
    fun setupUsbDeviceDetection() {
        if (audioDeviceCallback != null) {
            logger.d { "[setupUsbDeviceDetection] Already set up" }
            return
        }

        val am = audioManager ?: mediaManager.context.getSystemService<AudioManager>()
        audioManager = am

        if (am == null) {
            logger.e { "[setupUsbDeviceDetection] AudioManager not available" }
            return
        }

        audioDeviceCallback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                logger.i { "[onAudioDevicesAdded] ${addedDevices.size} devices added" }
                updateUsbDeviceList()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                logger.i { "[onAudioDevicesRemoved] ${removedDevices.size} devices removed" }
                updateUsbDeviceList()

                // If the selected USB device was removed, clear selection
                val selectedId = _selectedUsbDevice.value?.id
                if (selectedId != null && removedDevices.any { it.id == selectedId }) {
                    logger.i { "[onAudioDevicesRemoved] Selected USB device was removed, clearing selection" }
                    clearUsbDeviceSelection()
                }
            }
        }

        am.registerAudioDeviceCallback(audioDeviceCallback, null)
        logger.i { "[setupUsbDeviceDetection] Registered AudioDeviceCallback" }

        // Initial device scan
        updateUsbDeviceList()
    }

    /**
     * Updates the list of available USB input devices.
     */
    private fun updateUsbDeviceList() {
        val am = audioManager ?: return

        val usbDevices = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.isUsbInputDevice() }
            .map { UsbAudioInputDevice(it) }

        logger.i {
            "[updateUsbDeviceList] Found ${usbDevices.size} USB input devices: ${usbDevices.map { it.name }}"
        }
        _usbInputDevices.value = usbDevices

        if (_selectedUsbDevice.value == null && usbDevices.isNotEmpty()) {
            val defaultUsbDevice = usbDevices.first()
            logger.i {
                "[updateUsbDeviceList] Auto-selecting USB device: ${defaultUsbDevice.name}"
            }
            selectUsbDevice(defaultUsbDevice)
        }
    }

    /**
     * Selects a USB input device as the preferred audio input source.
     *
     * This routes audio recording to the specified USB device, bypassing AudioSwitch's
     * default device selection. Use this for USB microphones that don't appear in [devices].
     *
     * @param device The USB device to use, or null to restore default routing.
     * @return true if the device was selected successfully, false otherwise.
     */
    fun selectUsbDevice(device: UsbAudioInputDevice?): Boolean {
        logger.i { "[selectUsbDevice] Selecting USB device: ${device?.name}" }

        val result = mediaManager.call.peerConnectionFactory.setPreferredAudioInputDevice(
            device?.deviceInfo,
        )

        if (result) {
            _selectedUsbDevice.value = device
            logger.i { "[selectUsbDevice] Successfully selected USB device: ${device?.name}" }
        } else {
            logger.e { "[selectUsbDevice] Failed to select USB device: ${device?.name}" }
        }

        return result
    }

    /**
     * Clears the USB device selection, restoring default audio routing.
     *
     * Resets the state directly rather than going through [selectUsbDevice] with null,
     * because the WebRTC ADM's setPreferredInputDevice does not accept null safely.
     * When the USB device is physically removed, the system automatically falls back
     * to default audio routing, so an explicit ADM call is unnecessary.
     */
    fun clearUsbDeviceSelection() {
        logger.i { "[clearUsbDeviceSelection] Clearing USB device selection" }
        _selectedUsbDevice.value = null
    }

    /**
     * Lists all detected USB input devices.
     *
     * @return StateFlow of available USB input devices.
     */
    fun listUsbDevices(): StateFlow<List<UsbAudioInputDevice>> {
        setupUsbDeviceDetection()
        return usbInputDevices
    }

    /**
     * Cleans up USB device detection callback.
     */
    private fun cleanupUsbDeviceDetection() {
        audioDeviceCallback?.let { callback ->
            audioManager?.unregisterAudioDeviceCallback(callback)
            audioDeviceCallback = null
            logger.i { "[cleanupUsbDeviceDetection] Unregistered AudioDeviceCallback" }
        }
    }

    // ==================== End USB Audio Input Device Support ====================

    /**
     * Sets the audio bitrate profile, before joining or on a running call, so a broadcaster who
     * starts playing music can switch to MUSIC_HIGH_QUALITY without rejoining.
     *
     * Requires HiFi audio enabled in the dashboard settings. The Opus bitrate and channel count
     * come from the server at join, so a mid-call switch does not renegotiate them.
     *
     * **Expect a brief gap in captured audio** on a mid-call switch: the platform rebuilds its
     * capture path. The call is not interrupted otherwise.
     *
     * **Echo cancellation goes off under MUSIC_HIGH_QUALITY**, so treat music as a headphones
     * setting. It also costs communication routing and Bluetooth capture — SCO only runs in
     * communication mode.
     *
     * Read the profile in force back from [audioBitrateProfile].
     *
     * @return success once the profile is in force; failure when HiFi audio is off, the call
     * settings could not be fetched, or a running stage refused — the profile is then left where
     * it was so the caller can retry.
     */
    suspend fun setAudioBitrateProfile(
        profile: AudioBitrateProfile,
    ): Result<Unit> {
        val connectionState = mediaManager.call.state.connection.value
        val isJoined = connectionState is RealtimeConnection.Joined ||
            connectionState is RealtimeConnection.Connected

        // get the call settings if they are not present
        if (mediaManager.call.state.settings.value == null) {
            val result = mediaManager.call.get()
            if (result.isFailure) {
                logger.w {
                    "[setAudioBitrateProfile] call.get() returned error: ${result.errorOrNull()?.extractCause()}"
                }
                return Result.failure(IllegalStateException(result.errorOrNull()?.extractCause()))
            }
        }

        // Check if HiFi audio is enabled in dashboard. This gates a mid-call switch too: the
        // profiles mean the same thing whenever they are set, so they answer to the same setting.
        val hifiAudioEnabled = mediaManager.call.state.settings.value?.audio?.hifiAudioEnabled ?: false
        if (!hifiAudioEnabled) {
            logger.w {
                "[setAudioBitrateProfile] called but HiFi audio is not enabled " +
                    "in dashboard settings. ."
            }
            return Result.failure(
                IllegalArgumentException("Hi-fi audio is not enabled on dashboard settings"),
            )
        }

        logger.i { "[setAudioBitrateProfile] Setting audio bitrate profile to: $profile" }
        val previousProfile = _audioBitrateProfile.value
        // The profile decides how the audio device module and the audio sources are built, so
        // these have to follow it — the pipeline rebuild below reads them. A switch that does not
        // complete puts them back; see [revertProfileDerivedState].
        hardwareNoiseSuppressorEnabled = defaultHardwareAudioEffectsEnabled(profile)
        // Whether the source constraints actually change decides whether the pipeline has to be
        // rebuilt below, so it has to be read before the new value lands.
        val softwareAudioProcessingChanged =
            softwareAudioProcessingEnabled != defaultSoftwareAudioProcessingEnabled(profile)
        softwareAudioProcessingEnabled = defaultSoftwareAudioProcessingEnabled(profile)

        if (!isJoined) {
            // Nothing is capturing or publishing yet, so there is no stage to move and the profile
            // is in force by construction. The audio mode has to be requested now: routing enters
            // communication mode when it activates, after this returns, and some vendors bind the
            // VoIP capture chain to the mode at AudioRecord open.
            applyCommunicationAudioModeForProfile(profile)
            _audioBitrateProfile.value = profile
            return Result.success(Unit)
        }

        val result = applyProfileToRunningCall(profile, softwareAudioProcessingChanged)
        if (!result.complete) {
            // A stage still processing the old way means the audio is not what this profile
            // means, so the profile is not published: a toggle stuck on MUSIC while a suppressor
            // still eats the music looks exactly like success. Leaving the flow where it was is
            // the truth and lets the caller retry.
            logger.w { "[setAudioBitrateProfile] $profile only partly applied: $result" }
            revertProfileDerivedState(previousProfile)
            return Result.failure(
                IllegalStateException(
                    "$profile not applied; still on the previous profile: " +
                        result.missedStages.joinToString(),
                ),
            )
        }
        _audioBitrateProfile.value = profile
        return Result.success(Unit)
    }

    /**
     * Puts the pipeline and the state derived from it back to [previousProfile] after a switch that
     * did not complete, so nothing disagrees with [audioBitrateProfile] about which profile this
     * call is on.
     *
     * Every stage with a live setter is put back, the bitrate included — it is applied before the
     * source rebuild, so it can be the stage that already moved when a later one refused. The
     * software audio processing stage is not here: it has no setter, and it runs last in
     * [applyProfileToRunningCall] precisely so a refusal cannot leave it moved.
     *
     * Mode and capture source revert together; `MODE_NORMAL` against `VOICE_COMMUNICATION` (or the
     * reverse) is the pair that parks capture on a near-silent path on some vendors.
     */
    private suspend fun revertProfileDerivedState(previousProfile: AudioBitrateProfile) {
        hardwareNoiseSuppressorEnabled = defaultHardwareAudioEffectsEnabled(previousProfile)
        softwareAudioProcessingEnabled = defaultSoftwareAudioProcessingEnabled(previousProfile)

        val call = mediaManager.call
        call.setHardwareNoiseSuppressorEnabled(hardwareNoiseSuppressorEnabled)
        call.setHardwareAcousticEchoCancelerEnabled(hardwareNoiseSuppressorEnabled)
        applyNoiseCancellationFor(previousProfile)
        applyCommunicationAudioModeForProfile(previousProfile)
        applyCaptureAudioSourceForProfile(previousProfile)
        call.setAudioMaxBitrate(
            targetAudioMaxBitrateBps(
                previousProfile,
                serverBitrateBps = call.audioBitrateFor(previousProfile),
                negotiatedBitrateBps = call.negotiatedAudioBitrate(),
            ),
        )
    }

    /**
     * What the noise-cancellation processor was doing before this call switched into music, or null
     * while not in music.
     *
     * Remembered rather than derived from the profile: [Call.setAudioProcessingEnabled] is public
     * and released, so an app or user may have turned the processor off deliberately, and deriving
     * "voice means on" would switch it back on for them on the way out of music.
     */
    private var noiseCancellationBeforeMusic: Boolean? = null

    /**
     * Moves the noise-cancellation processor to what [profile] needs and reports whether it got
     * there. An unreachable processor counts as applied — nothing is processing.
     *
     * Music turns it off: where one is configured it is the dominant suppressor, and leaving it
     * running makes every other stage inaudible. Leaving music restores what ran before.
     */
    private fun applyNoiseCancellationFor(profile: AudioBitrateProfile): Boolean {
        val call = mediaManager.call
        val isMusic = profile == AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY
        val reachable = call.isAudioProcessingReachable()

        val wanted = if (isMusic) {
            // Captured once, on the way in. A second request for music must not overwrite it with
            // the false this stage itself wrote the first time.
            if (noiseCancellationBeforeMusic == null) {
                noiseCancellationBeforeMusic = call.isAudioProcessingEnabled()
            }
            false
        } else {
            // Nothing remembered means this call was never switched into music, so there is
            // nothing to put back and no business touching the processor at all.
            noiseCancellationBeforeMusic ?: return true
        }

        call.setAudioProcessingEnabled(wanted)
        if (!isMusic) {
            noiseCancellationBeforeMusic = null
        }
        return !reachable || call.isAudioProcessingEnabled() == wanted
    }

    /**
     * Moves each stage of the running pipeline onto [profile], reporting what reached the device.
     *
     * Stages fail independently and for unrelated reasons, so each is applied and reported on its
     * own instead of short-circuiting on the first refusal.
     */
    private suspend fun applyProfileToRunningCall(
        profile: AudioBitrateProfile,
        softwareAudioProcessingChanged: Boolean,
    ): AudioProfileResult {
        val call = mediaManager.call

        // The audio mode selects the vendor capture graph on some devices, so it goes first: a
        // new AudioRecord then opens under the right graph rather than being migrated afterwards.
        applyCommunicationAudioModeForProfile(profile)
        val captureAudioSourceApplied = applyCaptureAudioSourceForProfile(profile)
        if (!captureAudioSourceApplied) {
            logger.w {
                "[setAudioBitrateProfile] capture source did not move; the audio device " +
                    "module is still on the previous source"
            }
        }

        val noiseCancellationApplied = applyNoiseCancellationFor(profile)

        // No audio sender means nothing was ever published, so there is no stage to move: the
        // requests are remembered and land when the transceiver is created. Note this is not the
        // same as being muted — mute only flips the track's enabled flag, the sender survives.
        val audioIsLive = call.hasLiveAudioSender()

        // The setters return false for "unsupported" and "refused" alike, so an absent effect is
        // read as satisfied: nothing is suppressing, nothing for the profile to fix. Music turns
        // both platform effects off, voice turns them back on, from the same profile bit.
        val platformNoiseSuppressorApplied =
            call.setHardwareNoiseSuppressorEnabled(hardwareNoiseSuppressorEnabled) ||
                !call.isHardwareNoiseSuppressorSupported() ||
                !audioIsLive
        if (!platformNoiseSuppressorApplied) {
            logger.w {
                "[setAudioBitrateProfile] the platform did not take the noise suppressor " +
                    "request; it will be retried when capture restarts"
            }
        }

        val platformAcousticEchoCancelerApplied =
            call.setHardwareAcousticEchoCancelerEnabled(hardwareNoiseSuppressorEnabled) ||
                !call.isHardwareAcousticEchoCancelerSupported() ||
                !audioIsLive
        if (!platformAcousticEchoCancelerApplied) {
            logger.w {
                "[setAudioBitrateProfile] the platform did not take the acoustic echo " +
                    "canceller request; it will be retried when capture restarts"
            }
        }

        val maxBitrateBps = targetAudioMaxBitrateBps(
            profile,
            serverBitrateBps = call.audioBitrateFor(profile),
            negotiatedBitrateBps = call.negotiatedAudioBitrate(),
        )
        val bitrateReachedASender = call.setAudioMaxBitrate(maxBitrateBps)
        val audioMaxBitrateApplied = bitrateReachedASender || !audioIsLive
        if (!audioMaxBitrateApplied) {
            logger.w {
                "[setAudioBitrateProfile] requested $maxBitrateBps bps but the live audio " +
                    "sender did not take it"
            }
        }

        // Last, and the only stage that is skipped when an earlier one refused. The goog*
        // constraints are fixed when the AudioSource is created, so moving them means building a
        // new source and track and swapping the live sender — no setter, and nothing
        // [revertProfileDerivedState] can undo without a second swap and another audio gap. Since
        // the switch is already going to fail, moving them would strand the one stage that cannot
        // be put back. Not moving them is also the truthful answer: the source is still on the
        // previous profile's constraints, so the stage reports unapplied either way.
        val earlierStagesApplied = captureAudioSourceApplied && noiseCancellationApplied &&
            platformNoiseSuppressorApplied && platformAcousticEchoCancelerApplied &&
            audioMaxBitrateApplied
        val softwareAudioProcessingApplied =
            if (!softwareAudioProcessingChanged) {
                // Already the value this profile wants; rebuilding would drop audio for nothing.
                true
            } else if (!earlierStagesApplied) {
                logger.w {
                    "[setAudioBitrateProfile] skipped the audio pipeline rebuild because an " +
                        "earlier stage refused; the source keeps the previous constraints"
                }
                false
            } else {
                val rebuilt = call.rebuildAudioCapturePipeline()
                (rebuilt || !audioIsLive).also { applied ->
                    if (!applied) {
                        logger.w {
                            "[setAudioBitrateProfile] the audio pipeline was not rebuilt; the " +
                                "next source built will use the new constraints"
                        }
                    }
                }
            }

        return AudioProfileResult(
            profile = profile,
            audioMaxBitrateBps = maxBitrateBps.takeIf { bitrateReachedASender },
            noiseCancellationApplied = noiseCancellationApplied,
            platformNoiseSuppressorApplied = platformNoiseSuppressorApplied,
            platformAcousticEchoCancelerApplied = platformAcousticEchoCancelerApplied,
            softwareAudioProcessingApplied = softwareAudioProcessingApplied,
            audioMaxBitrateApplied = audioMaxBitrateApplied,
            captureAudioSourceApplied = captureAudioSourceApplied,
        ).also { logger.i { "[setAudioBitrateProfile] $it" } }
    }

    /**
     * MUSIC_HIGH_QUALITY asks for [AudioManager.MODE_NORMAL]; every voice profile asks for
     * [AudioManager.MODE_IN_COMMUNICATION]. Recorded even when routing is not running yet so
     * [setup] can apply it before AudioSwitch activates.
     */
    private fun applyCommunicationAudioModeForProfile(profile: AudioBitrateProfile) {
        setCommunicationAudioModeEnabled(
            profile != AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
        )
    }

    /**
     * Puts the live AudioRecord on the capture source [profile] asks for.
     *
     * Off the main thread: the audio device module rebuilds the record and can join the capture
     * thread doing it. Same source as the last call is a no-op in the module.
     */
    private suspend fun applyCaptureAudioSourceForProfile(profile: AudioBitrateProfile): Boolean =
        withContext(DispatcherProvider.IO) {
            mediaManager.call.setCaptureAudioSource(captureAudioSourceFor(profile))
        }

    /**
     * Applies the audio mode [setAudioBitrateProfile] asked for. Not a public override — the
     * profile is the only way to change it.
     */
    internal fun setCommunicationAudioModeEnabled(enabled: Boolean): Boolean {
        _communicationAudioModeEnabled.value = enabled
        var applied = false
        ifAudioHandlerInitialized { applied = it.setCommunicationModeEnabled(enabled) }
        if (!applied) {
            logger.w {
                "[setCommunicationAudioModeEnabled] requested $enabled but audio routing is not " +
                    "managed for this call; the mode was left alone"
            }
        }
        return applied
    }

    /**
     * Stops audio routing (AudioSwitch / audio focus / communication audio mode), cancels any
     * pending Telecom endpoint switch, and unregisters USB audio device detection.
     *
     * Idempotent: subsequent calls after routing has already been stopped do not invoke
     * [AudioSwitchDecorator.stop] again. Must only be invoked when this call owns process-wide
     * audio routing.
     */
    internal fun stopAudioRouting() {
        val handlerToStop: AudioSwitchDecorator?
        val handedOffToStop: List<AudioSwitchDecorator>
        synchronized(this) {
            telecomEndpointSwitchCoordinator.cancel()
            stopTelecomAudioObserverLocked()
            handlerToStop = audioHandler
            audioHandler = null
            handedOffToStop = handedOffAudioHandlers.toList()
            handedOffAudioHandlers.clear()
            cleanupUsbDeviceDetection()
            setupCompleted.set(false)
        }
        if (handlerToStop != null) {
            try {
                handlerToStop.stop()
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                logger.e(t) { "[stopAudioRouting] Failed to stop audio handler" }
            }
        }
        for (handedOff in handedOffToStop.asReversed()) {
            try {
                handedOff.stop()
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                logger.e(t) { "[stopAudioRouting] Failed to stop handed-off audio handler" }
            }
        }
    }

    fun cleanup() {
        cleanup(releaseAudioRouting = true)
    }

    internal fun cleanup(releaseAudioRouting: Boolean) {
        try {
            if (releaseAudioRouting) {
                stopAudioRouting()
            } else {
                val handlerToStop: AudioSwitchDecorator?
                synchronized(this) {
                    telecomEndpointSwitchCoordinator.cancel()
                    stopTelecomAudioObserverLocked()
                    handlerToStop = audioHandler
                    audioHandler = null
                    // Another call now owns process-wide audio routing: discard handed-off
                    // AudioSwitch handles without releasing active routing (their listeners were
                    // already stopped during the Telecom handoff).
                    handedOffAudioHandlers.clear()
                    cleanupUsbDeviceDetection()
                    setupCompleted.set(false)
                }
                if (handlerToStop != null) {
                    try {
                        handlerToStop.stop(releaseActiveAudioRouting = false)
                    } catch (t: CancellationException) {
                        throw t
                    } catch (t: Throwable) {
                        logger.e(t) {
                            "[cleanup] Failed to stop audio handler without releasing routing"
                        }
                    }
                }
            }
        } finally {
            // Dropped with the call that captured it, so a value remembered from a call that ended
            // in music cannot be put back onto the next one.
            noiseCancellationBeforeMusic = null
        }
    }

    private fun stopTelecomAudioObserverLocked() {
        telecomRepositoryListener?.let { listener ->
            mediaManager.call.state.removeTelecomRepositoryListener(listener)
        }
        telecomRepositoryListener = null
        telecomAudioObserverJob?.cancel()
        telecomAudioObserverJob = null
        observedTelecomRepository = null
        telecomAudioRoutingActive = false
        pendingTelecomSetupCallback = null
    }

    fun canHandleDeviceSwitch() = audioUsageProvider.invoke() != AudioAttributes.USAGE_MEDIA

    internal fun isTelecomOwnedRouting(): Boolean = synchronized(this) {
        isTelecomOwnedRoutingLocked()
    }

    private fun isTelecomOwnedRoutingLocked(): Boolean {
        if (telecomAudioRoutingActive) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return mediaManager.call.state.jetpackTelecomRepository?.currentCall?.value is
        TelecomCall.Registered
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun startTelecomAudioObserverLocked() {
        val callState = mediaManager.call.state
        if (telecomRepositoryListener == null) {
            val listener: (JetpackTelecomRepository?) -> Unit = { repo ->
                synchronized(this@MicrophoneManager) {
                    if (telecomRepositoryListener != null) {
                        attachTelecomRepositoryLocked(repo)
                    }
                }
            }
            telecomRepositoryListener = listener
            callState.addTelecomRepositoryListener(listener)
        }
        attachTelecomRepositoryLocked(callState.jetpackTelecomRepository)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun attachTelecomRepositoryLocked(repo: JetpackTelecomRepository?) {
        if (repo === observedTelecomRepository) return
        telecomAudioObserverJob?.cancel()
        telecomAudioObserverJob = null
        observedTelecomRepository = repo
        if (repo == null) return

        // Only start collecting when the repository actually belongs to a call with a real
        // currentCall flow (or already holds a Registered call); non-Telecom calls have repo == null.
        telecomAudioObserverJob = mediaManager.scope.launch {
            repo.currentCall.collect { telecomCall ->
                handleTelecomCallState(telecomCall)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun handleTelecomCallState(telecomCall: TelecomCall) {
        var callbackToInvoke: (() -> Unit)? = null
        var handlerToStop: AudioSwitchDecorator? = null

        synchronized(this) {
            when (telecomCall) {
                is TelecomCall.Registered -> {
                    if (!telecomAudioRoutingActive) {
                        logger.i {
                            "[telecomAudio] Telecom call registered; taking ownership of audio routing"
                        }
                        telecomAudioRoutingActive = true
                        // Detach AudioSwitch so it cannot race with Telecom. Leave audio mode and
                        // audio focus in place while capture is live. The app communication device
                        // is cleared after listener detach. Retain the handle so focus, mode, and
                        // any deferred route are released when the call ends.
                        handlerToStop = audioHandler
                        audioHandler = null
                        handlerToStop?.let { handedOffAudioHandlers.add(it) }
                    }
                    callbackToInvoke = applyTelecomEndpointsLocked(telecomCall)
                }

                TelecomCall.None,
                is TelecomCall.Unregistered,
                -> {
                    if (telecomAudioRoutingActive) {
                        logger.d {
                            "[telecomAudio] Telecom call unregistered; releasing Telecom audio ownership"
                        }
                        telecomAudioRoutingActive = false
                        pendingTelecomSetupCallback = null
                    }
                }
            }
        }

        // Outside the lock so an AudioSwitch callback cannot re-enter it. The handle was retained
        // above, before either step. stop(false) only schedules listener detach; the trailing
        // block runs after that detach (and still runs if detach throws) so AudioSwitch cannot
        // set a communication device again. Only run when this MicrophoneManager actually handed
        // off an AudioSwitch handle, so re-registrations without a local AudioSwitch do not clear
        // another call's route. clearCommunicationDevice() drops only the calling uid's request,
        // so Telecom's route from another uid stays. Mode and audio focus are not touched.
        // Nothing set is a no-op, and a thrown clear does not fail the handoff.
        handlerToStop?.let { handler ->
            try {
                handler.stop(releaseActiveAudioRouting = false) {
                    clearCallingUidCommunicationDevice()
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                logger.e(t) { "[handleTelecomCallState] Failed to stop handed-off audio handler" }
            }
        }
        callbackToInvoke?.let { callback ->
            try {
                callback.invoke()
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                logger.e(t) { "[handleTelecomCallState] Pending Telecom setup callback failed" }
            }
        }
    }

    /**
     * Drops this process's communication-device request after Telecom takes routing.
     *
     * API 31+ only. Older releases have no such request to clear; headset SCO stays on the
     * existing leave path. Safe when nothing is set: the platform does nothing and this does
     * not fail the handoff.
     */
    private fun clearCallingUidCommunicationDevice() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val am = audioManager ?: mediaManager.context.getSystemService<AudioManager>()
        if (am == null) {
            logger.w {
                "[telecomAudio] AudioManager unavailable; left the app communication device unchanged"
            }
            return
        }
        try {
            // No return value in the platform stub. Nothing set means the call does nothing
            // and must not fail the handoff.
            am.clearCommunicationDevice()
        } catch (t: Exception) {
            logger.w { "[telecomAudio] clearCommunicationDevice failed: ${t.message}" }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun applyTelecomEndpointsLocked(registered: TelecomCall.Registered): (() -> Unit)? {
        val mappedDevices = TelecomAudioEndpointMapper.toOrderedStreamAudioDevices(
            registered.availableCallEndpoints,
        )
        val mappedCurrent = registered.currentCallEndpoint?.let { current ->
            val mapped = TelecomAudioEndpointMapper.toStreamAudioDevice(current)
            mapped?.let { candidate ->
                mappedDevices.firstOrNull { it == candidate } ?: candidate
            }
        }

        // The first Registered emission often has no endpoints yet. Writing that empty list
        // would drop the AudioSwitch devices already shown for the call.
        if (mappedDevices.isNotEmpty()) {
            _devices.value = mappedDevices
        }
        if (mappedCurrent != null) {
            _selectedDevice.value = mappedCurrent
            syncSpeakerStatusWithDevice(mappedCurrent)
        }

        return if (mappedDevices.isNotEmpty()) {
            setupCompleted.set(true)
            val callback = pendingTelecomSetupCallback
            pendingTelecomSetupCallback = null
            callback
        } else {
            null
        }
    }

    private fun syncSpeakerStatusWithDevice(device: StreamAudioDevice) {
        if (device is StreamAudioDevice.Speakerphone) {
            mediaManager.speaker._status.value = DeviceStatus.Enabled
            mediaManager.speaker.updateSpeakerPhoneEnabled(true)
        } else {
            if (mediaManager.speaker.isEnabled.value) {
                mediaManager.speaker._status.value = DeviceStatus.Disabled
            }
            mediaManager.speaker.updateSpeakerPhoneEnabled(false)
        }
    }

    // Internal logic
    internal fun setup(preferSpeaker: Boolean = false, onAudioDevicesUpdate: (() -> Unit)? = null) {
        var immediateCallback: (() -> Unit)? = null
        synchronized(this) {
            if (setupCompleted.get()) {
                immediateCallback = onAudioDevicesUpdate
            } else {
                var capturedOnAudioDevicesUpdate = onAudioDevicesUpdate

                audioManager = mediaManager.context.getSystemService()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    audioManager?.allowedCapturePolicy = AudioAttributes.ALLOW_CAPTURE_BY_ALL
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    setupUsbDeviceDetection()
                }

                if (canHandleDeviceSwitch() && telecomAudioRoutingActive) {
                    if (capturedOnAudioDevicesUpdate != null) {
                        val previous = pendingTelecomSetupCallback
                        val next = capturedOnAudioDevicesUpdate
                        pendingTelecomSetupCallback = {
                            if (previous != null) {
                                try {
                                    previous.invoke()
                                } catch (t: CancellationException) {
                                    throw t
                                } catch (t: Throwable) {
                                    logger.e(t) {
                                        "[setup] Previous pending Telecom setup callback failed"
                                    }
                                }
                            }
                            try {
                                next.invoke()
                            } catch (t: CancellationException) {
                                throw t
                            } catch (t: Throwable) {
                                logger.e(t) { "[setup] Pending Telecom setup callback failed" }
                            }
                        }
                    }
                } else if (canHandleDeviceSwitch() && audioHandler == null) {
                    val registeredTelecomCall = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startTelecomAudioObserverLocked()
                        mediaManager.call.state.jetpackTelecomRepository?.currentCall?.value
                            as? TelecomCall.Registered
                    } else {
                        null
                    }

                    if (registeredTelecomCall != null) {
                        logger.i {
                            "[setup] Telecom call already registered; skipping AudioSwitch startup"
                        }
                        telecomAudioRoutingActive = true
                        pendingTelecomSetupCallback = capturedOnAudioDevicesUpdate
                        immediateCallback = applyTelecomEndpointsLocked(registeredTelecomCall)
                    } else {
                        lateinit var createdHandler: AudioSwitchDecorator
                        createdHandler = AudioSwitchDecorator(
                            AudioSwitchController(
                                context = mediaManager.context,
                                preferredDeviceList = listOf(
                                    AudioDevice.BluetoothHeadset::class.java,
                                    AudioDevice.WiredHeadset::class.java,
                                ) + if (preferSpeaker) {
                                    listOf(
                                        AudioDevice.Speakerphone::class.java,
                                        AudioDevice.Earpiece::class.java,
                                    )
                                } else {
                                    listOf(
                                        AudioDevice.Earpiece::class.java,
                                        AudioDevice.Speakerphone::class.java,
                                    )
                                },
                                audioDeviceChangeListener = { devices, selected ->
                                    var pendingCallback: (() -> Unit)? = null
                                    val shouldInvoke = synchronized(this@MicrophoneManager) {
                                        if (audioHandler !== createdHandler || telecomAudioRoutingActive) {
                                            logger.d {
                                                "[audioSwitch] Ignoring audio devices update for stopped audio handler"
                                            }
                                            false
                                        } else {
                                            logger.i {
                                                "[audioSwitch] audio devices. selected $selected, available devices are $devices"
                                            }

                                            _devices.value = devices.map { it.fromAudio() }
                                            _selectedDevice.value = selected?.fromAudio()

                                            setupCompleted.set(true)
                                            pendingCallback = capturedOnAudioDevicesUpdate
                                            capturedOnAudioDevicesUpdate = null
                                            true
                                        }
                                    }
                                    if (shouldInvoke) {
                                        pendingCallback?.invoke()
                                    }
                                },
                            ),
                        )
                        audioHandler = createdHandler

                        // A mode chosen before routing existed was reported but never applied. Hand it to
                        // the handler that can now hold it, rather than leaving the flow claiming a state
                        // the device is not in. Set before starting so the handler re-applies it over the
                        // communication mode it enters when it activates a device.
                        if (!_communicationAudioModeEnabled.value) {
                            createdHandler.setCommunicationModeEnabled(false)
                        }

                        logger.d { "[setup] Calling start on instance $createdHandler" }
                        createdHandler.start()
                    }
                } else {
                    logger.d { "[MediaManager#setup] Usage is MEDIA or audioHandler is already initialized" }
                    immediateCallback = capturedOnAudioDevicesUpdate
                }
            }
        }
        immediateCallback?.invoke()
    }

    internal fun enforceSetup(preferSpeaker: Boolean = false, actual: () -> Unit) = setup(
        preferSpeaker,
        onAudioDevicesUpdate = actual,
    )

    private inline fun ifAudioHandlerInitialized(
        then: (audioHandler: AudioSwitchDecorator) -> Unit,
    ) {
        synchronized(this) {
            val handler = audioHandler
            if (handler != null) {
                then(handler)
            } else {
                logger.e { "Audio handler not initialized. Ensure calling setup(), before using the handler." }
            }
        }
    }
}

public sealed class CameraDirection {
    public data object Front : CameraDirection()
    public data object Back : CameraDirection()
}

/**
 * The CameraManager class makes it easy to manage the camera for your video call
 *
 * @sample
 *
 * camera.enable() // enables the camera. starts capture
 * camera.disable() // disables the camera. stops capture
 * camera.flip() // flips the camera
 * camera.listDevices() // the list of available camera devices
 *
 * // stateflow objects:
 * camera.status // the status of the camera. enabled or disabled
 * camera.direction // if we're using the front facing or back facing camera
 * camera.selectedDevice // the selected camera device
 * camera.resolution // the selected camera resolution
 *
 */
class CameraManager(
    public val mediaManager: MediaManagerImpl,
    public val eglBaseContext: EglBase.Context,
    public val cameraCharacteristicsValidator: CameraCharacteristicsValidator,
    defaultCameraDirection: CameraDirection = CameraDirection.Front,
) {
    private var priorStatus: DeviceStatus? = null
    internal lateinit var surfaceTextureHelper: SurfaceTextureHelper

    internal fun hasSurfaceTextureHelper(): Boolean =
        ::surfaceTextureHelper.isInitialized && !surfaceTextureHelperDisposed
    private lateinit var devices: List<CameraDeviceWrapped>
    private var isCapturingVideo: Boolean = false
    private lateinit var videoCapturer: Camera2Capturer
    private var videoCapturerDisposed = true
    private var surfaceTextureHelperDisposed = true
    private lateinit var enumerator: Camera2Enumerator
    private var cameraManager: CameraManager? = null
    private val logger by taggedLogger("Media:CameraManager")

    /** The status of the camera. enabled or disabled */
    private val _status = MutableStateFlow<DeviceStatus>(DeviceStatus.NotSelected)
    public val status: StateFlow<DeviceStatus> = _status

    /** Represents whether the camera is enabled */
    public val isEnabled: StateFlow<Boolean> = _status.mapState { it is DeviceStatus.Enabled }

    /** if we're using the front facing or back facing camera */
    private val _direction = MutableStateFlow(defaultCameraDirection)
    public val direction: StateFlow<CameraDirection> = _direction

    private val _selectedDevice = MutableStateFlow<CameraDeviceWrapped?>(null)
    public val selectedDevice: StateFlow<CameraDeviceWrapped?> = _selectedDevice

    private val _resolution = MutableStateFlow<CameraEnumerationAndroid.CaptureFormat?>(null)
    public val resolution: StateFlow<CameraEnumerationAndroid.CaptureFormat?> = _resolution

    private val _availableResolutions:
        MutableStateFlow<List<CameraEnumerationAndroid.CaptureFormat>> =
        MutableStateFlow(emptyList())
    public val availableResolutions: StateFlow<List<CameraEnumerationAndroid.CaptureFormat>> =
        _availableResolutions

    public fun listDevices(): List<CameraDeviceWrapped> {
        setup()
        return devices
    }

    internal fun enable(fromUser: Boolean = true) {
        if (mediaManager.isReleased()) {
            logger.w { "[enable] MediaManager already cleaned up; ignoring camera enable" }
            if (_status.value == DeviceStatus.Enabled) {
                _status.value = DeviceStatus.Disabled
            }
            return
        }
        val setupResult = setup()
        val captureStarted = setupResult.isSuccess && startCapture()
        // Devices with no camera never select a capturer. Develop still reports Enabled
        // so lobby/call toggles stay usable; capture simply does not start.
        val noCameraAvailable = setupResult.isSuccess && _selectedDevice.value == null
        if (!captureStarted && !noCameraAvailable) {
            logger.w { "[enable] Camera could not start; not marking camera enabled" }
            if (_status.value == DeviceStatus.Enabled) {
                _status.value = DeviceStatus.Disabled
            }
            return
        }
        if (!captureStarted) {
            logger.w { "[enable] No camera device available; reporting camera enabled without capture" }
        }
        if (mediaManager.isReleased()) {
            logger.w { "[enable] MediaManager already cleaned up; ignoring camera enable" }
            if (_status.value == DeviceStatus.Enabled) {
                _status.value = DeviceStatus.Disabled
            }
            return
        }
        // 1. update the track enabled status
        // 2. update our local state
        // 3. Rtc listens and sends the update mute state request
        mediaManager.runOnVideoTrackIfAvailable { it.trySetEnabled(true) }
        if (fromUser) {
            _status.value = DeviceStatus.Enabled
        }
    }

    fun pause(fromUser: Boolean = true) {
        // pause the camera, and when resuming switched back to the previous state
        priorStatus = _status.value
        disable(fromUser = fromUser)
    }

    fun resume(fromUser: Boolean = true) {
        priorStatus?.let {
            if (it == DeviceStatus.Enabled) {
                enable(fromUser = fromUser)
            }
        }
    }

    fun setEnabled(enabled: Boolean, fromUser: Boolean = true) {
        if (enabled) {
            enable(fromUser = fromUser)
        } else {
            disable(fromUser = fromUser)
        }
    }

    fun disable(fromUser: Boolean = true) {
        if (fromUser) _status.value = DeviceStatus.Disabled

        if (isCapturingVideo) {
            // 1. update our local state
            // 2. update the track enabled status
            // 3. Rtc listens and sends the update mute state request
            mediaManager.runOnVideoTrackIfAvailable { it.trySetEnabled(false) }
            try {
                videoCapturer.stopCapture()
            } finally {
                isCapturingVideo = false
            }
        }
    }

    fun setDirection(cameraDirection: CameraDirection) {
        val previousDirection = _direction.value
        _direction.value = cameraDirection

        // flip camera if necessary
        if (previousDirection != cameraDirection) {
            flip()
        }
    }

    private var job: Job? = null

    private suspend fun flipInternal(): Boolean =
        suspendCancellableCoroutine { cont ->
            videoCapturer.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
                override fun onCameraSwitchDone(isFrontCamera: Boolean) {
                    if (cont.isActive) cont.resumeWith(Result.success(isFrontCamera))
                }

                override fun onCameraSwitchError(error: String?) {
                    if (cont.isActive) {
                        cont.resumeWithException(
                            RuntimeException(
                                error ?: "Unknown",
                            ),
                        )
                    }
                }
            })
            cont.invokeOnCancellation {
                // No direct cancel for switchCamera; nothing to do here.
            }
        }

    /** Flips the camera */
    fun flip() {
        logger.v { "[flip] no args" }
        if (!isCapturingVideo) {
            return
        }

        if (job != null) {
            logger.v { "[flip] job already running" }
            return
        }

        job = mediaManager.scope.launch {
            logger.v { "[flip] launched" }
            try {
                val isFront = flipInternal()
                logger.v { "[flip] isFront: $isFront" }

                // 3) Update state ONLY after success; no select()/restart.
                val newDir = if (isFront) CameraDirection.Front else CameraDirection.Back
                _direction.value = newDir

                val dev = devices.firstOrNull { it.direction == newDir }
                _selectedDevice.value = dev
                _availableResolutions.value = dev?.supportedFormats?.toList().orEmpty()

                _resolution.value = selectDesiredResolution(
                    dev?.supportedFormats,
                    mediaManager.call.state.settings.value?.video,
                )
                if (_resolution.value != null) {
                    videoCapturer.changeCaptureFormat(
                        _resolution.value!!.width,
                        _resolution.value!!.height,
                        _resolution.value!!.framerate.max,
                    )
                }

                // preview.mirror = (newDir == CameraDirection.Front)
            } catch (t: Throwable) {
                logger.e(t) { "[flip] failed" }
            } finally {
                logger.v { "[flip] finally, wait to settle" }
                delay(500)
                job = null
            }
        }
    }

    fun select(deviceId: String, triggeredByFlip: Boolean = false) {
        if (mediaManager.isReleased()) {
            logger.w { "[select] MediaManager already cleaned up; ignoring camera select" }
            return
        }
        if (!triggeredByFlip) {
            stopCapture()
            if (!::devices.isInitialized) initDeviceList()
        }

        val selectedDevice = devices.firstOrNull { it.id == deviceId }
        if (selectedDevice != null) {
            _direction.value = selectedDevice.direction ?: CameraDirection.Back
            _selectedDevice.value = selectedDevice
            _availableResolutions.value = selectedDevice.supportedFormats?.toList() ?: emptyList()
            _resolution.value = selectDesiredResolution(
                selectedDevice.supportedFormats,
                mediaManager.call.state.settings.value?.video,
            )
            if (_resolution.value == null) {
                retryResolutionSelection()
            }

            if (!triggeredByFlip) {
                if (setup(force = true).isFailure || !startCapture()) {
                    if (_status.value == DeviceStatus.Enabled) {
                        _status.value = DeviceStatus.Disabled
                    }
                }
            }
        }
    }

    private var setupCompleted: Boolean = false

    /**
     * Capture is called whenever you call enable()
     */
    internal fun startCapture(): Boolean = synchronized(this) {
        if (mediaManager.isReleased()) {
            logger.w { "[startCapture] MediaManager already cleaned up; skipping capture" }
            return@synchronized false
        }
        if (!hasSurfaceTextureHelper()) {
            logger.w { "[startCapture] SurfaceTextureHelper not ready; skipping capture" }
            return@synchronized false
        }
        if (isCapturingVideo) {
            stopCapture()
        }

        val selectedDevice = _selectedDevice.value ?: return@synchronized false
        val selectedResolution = resolution.value ?: return@synchronized false

        // A previous enable() leaves the last capturer alive after stopCapture().
        disposeVideoCapturer()

        try {
            // setup the camera 2 capturer
            videoCapturer = Camera2Capturer(mediaManager.context, selectedDevice.id, null)
            videoCapturerDisposed = false

            // initialize it
            videoCapturer.initialize(
                surfaceTextureHelper,
                mediaManager.context,
                mediaManager.videoSource.capturerObserver,
            )

            // and start capture
            videoCapturer.startCapture(
                selectedResolution.width,
                selectedResolution.height,
                selectedResolution.framerate.max,
            )
            isCapturingVideo = true
            true
        } catch (t: Throwable) {
            logger.e(t) { "[startCapture] Failed to start camera capture" }
            isCapturingVideo = false
            disposeVideoCapturer()
            false
        }
    }

    /**
     * Stops capture if it's running
     */
    internal fun stopCapture() = synchronized(this) {
        if (isCapturingVideo) {
            try {
                safeCall { videoCapturer.stopCapture() }
            } finally {
                isCapturingVideo = false
            }
        }
    }

    /**
     * Handle the setup of the camera manager and enumerator
     * You should only call this once the permissions have been granted
     */
    internal fun setup(force: Boolean = false): Result<Unit> = runCatching {
        if (mediaManager.isReleased()) {
            error("MediaManager already cleaned up")
        }
        if (setupCompleted && hasSurfaceTextureHelper() && !force) {
            return@runCatching
        }

        initDeviceList()

        val devicesMatchingDirection = filterDevicesByAvailableDirection(devices, _direction.value)
        val selectedDevice = devicesMatchingDirection.firstOrNull()
        if (selectedDevice != null) {
            _selectedDevice.value = selectedDevice
            _resolution.value = selectDesiredResolution(
                selectedDevice.supportedFormats,
                mediaManager.call.state.settings.value?.video,
            )
            if (_resolution.value == null) {
                retryResolutionSelection()
            }
            _availableResolutions.value =
                selectedDevice.supportedFormats?.toList() ?: emptyList()

            // select() forces setup again. Drop the previous helper before replacing it,
            // otherwise its CaptureThread and EGL context survive until process death.
            disposeVideoCapturer()
            disposeSurfaceTextureHelper()
            val helper = SurfaceTextureHelper.create("CaptureThread", eglBaseContext)
                ?: error("Failed to create SurfaceTextureHelper")
            surfaceTextureHelper = helper
            surfaceTextureHelperDisposed = false
            setupCompleted = true
        }
    }

    /**
     * Returns a list of camera devices filtered by the preferred direction (e.g., FRONT or BACK).
     * If no device matches the preferred direction, the original list is returned unfiltered.
     *
     * This ensures graceful fallback behavior on devices with non-standard or limited camera configurations.
     *
     * @param devices The full list of available camera devices.
     * @param preferredDirection The camera direction to prioritize.
     * @return A list of devices matching the preferred direction, or all devices if none match.
     */
    private fun filterDevicesByAvailableDirection(
        devices: List<CameraDeviceWrapped>,
        preferredDirection: CameraDirection,
    ): List<CameraDeviceWrapped> {
        return if (devices.any { it.direction == preferredDirection }) {
            devices.filter { it.direction == preferredDirection }
        } else {
            devices
        }
    }

    private fun initDeviceList() {
        cameraManager = mediaManager.context.getSystemService()
        enumerator = Camera2Enumerator(mediaManager.context)
        val cameraIds = cameraManager?.cameraIdList ?: emptyArray()
        devices = sortDevices(cameraIds, cameraManager, enumerator)
    }

    /**
     * Creates a sorted list of camera devices
     *
     * @param cameraManager the system camera manager ([CameraManager].
     * @param enumerator the enumerator of cameras ([Camera2Enumerator]
     */
    internal fun sortDevices(
        ids: Array<String>,
        cameraManager: CameraManager?,
        enumerator: Camera2Enumerator,
    ): List<CameraDeviceWrapped> {
        val devices = mutableListOf<CameraDeviceWrapped>()

        for (id in ids) {
            try {
                createCameraDeviceWrapper(id, cameraManager, enumerator)?.let {
                    devices.add(it)
                }
            } catch (t: Throwable) {
                logger.e(t) { "Could not create camera device for camera with id: $id" }
            }
        }
        return devices.sortedBy { it.maxResolution }
    }

    /**
     * Gets the resolution that's closest to our target resolution
     */
    internal fun selectDesiredResolution(
        supportedFormats: MutableList<CameraEnumerationAndroid.CaptureFormat>?,
        videoSettings: VideoSettingsResponse?,
    ): CameraEnumerationAndroid.CaptureFormat? {
        // needs the settings that we're going for
        // sort and get the one closest to 960
        val targetWidth = videoSettings?.targetResolution?.width ?: 1280
        val targetHeight = videoSettings?.targetResolution?.height ?: 720

        val matchingTarget =
            supportedFormats?.toList()
                ?.sortedBy { kotlin.math.abs(it.height - targetHeight) + kotlin.math.abs(it.width - targetWidth) }
        val selectedFormat = matchingTarget?.firstOrNull()
        logger.i { "selectDesiredResolution: $selectedFormat" }
        return selectedFormat
    }

    fun cleanup() {
        _status.value = DeviceStatus.Disabled
        stopCapture()
        disposeVideoCapturer()
        disposeSurfaceTextureHelper()
        setupCompleted = false
    }

    private fun disposeVideoCapturer() {
        if (!::videoCapturer.isInitialized || videoCapturerDisposed) return
        try {
            runCatching { videoCapturer.dispose() }
        } finally {
            videoCapturerDisposed = true
        }
    }

    private fun disposeSurfaceTextureHelper() {
        if (!::surfaceTextureHelper.isInitialized || surfaceTextureHelperDisposed) return
        try {
            runCatching { surfaceTextureHelper.dispose() }
        } finally {
            surfaceTextureHelperDisposed = true
        }
    }

    private fun createCameraDeviceWrapper(
        id: String,
        cameraManager: CameraManager?,
        enumerator: Camera2Enumerator,
    ): CameraDeviceWrapped? {
        val characteristics = cameraManager?.getCameraCharacteristics(id)

        val direction = when (cameraCharacteristicsValidator.getLensFacing(characteristics) ?: -1) {
            CameraCharacteristics.LENS_FACING_FRONT -> CameraDirection.Front
            CameraCharacteristics.LENS_FACING_BACK -> CameraDirection.Back
            // Note: The camera device is an external camera, and has no fixed facing relative to the device's screen.
            CameraCharacteristics.LENS_FACING_EXTERNAL -> CameraDirection.Back
            else -> null
        }
        val supportedFormats = enumerator.getSupportedFormats(id)
        val maxResolution = supportedFormats?.maxOfOrNull { it.width * it.height } ?: 0

        val isCameraUsable = cameraCharacteristicsValidator.isUsable(characteristics)

        if (!isCameraUsable) {
            logger.d { "Camera device $id is not usable" }
            return null
        }

        return CameraDeviceWrapped(
            id = id,
            direction = direction,
            characteristics = characteristics,
            supportedFormats = supportedFormats,
            maxResolution = maxResolution,
        )
    }

    private fun retryResolutionSelection(retries: Int = 5) {
        mediaManager.scope.launch {
            repeat(retries) { attempt ->
                delay((1000L * (attempt + 1)).coerceAtLeast(3000L))
                if (mediaManager.isReleased()) return@launch
                val selectedDevice = selectedDevice.value
                if (selectedDevice != null) {
                    val desired = selectDesiredResolution(
                        selectedDevice.supportedFormats,
                        mediaManager.call.state.settings.value?.video,
                    )
                    if (desired != null) {
                        _resolution.value = desired
                        startCapture()
                        return@launch
                    }
                }
            }
            logger.w { "Resolution selection failed after $retries retries" }
        }
    }
}

/**
 * Wrap all the audio/video interactions
 * This makes it easier to test our codebase
 *
 * This class knows about audio/ video.
 * It shouldn't be aware of webrtc tracks. Those are handled in the RtcSession
 *
 * @see RtcSession
 *
 * The Rtc session observes these stateflows and updates accordingly
 *
 * For development on this library also see:
 *
 * @see AudioSwitchHandler
 * @see AudioSwitch
 * @see BluetoothHeadsetManager
 */
class MediaManagerImpl(
    val context: Context,
    val call: Call,
    val scope: CoroutineScope,
    val eglBaseContext: EglBase.Context,
    @Deprecated("Use audioUsageProvider instead", replaceWith = ReplaceWith("audioUsageProvider"))
    val audioUsage: Int = defaultAudioUsage,
    val audioUsageProvider: (() -> Int) = { audioUsage },
) {
    internal val camera =
        CameraManager(this, eglBaseContext, DefaultCameraCharacteristicsValidator())
    internal val microphone = MicrophoneManager(this, audioUsage, audioUsageProvider)
    internal val speaker = SpeakerManager(this, microphone, audioUsageProvider = audioUsageProvider)
    internal val screenShare = ScreenShareManager(this, eglBaseContext)

    private val logger by taggedLogger("Media:MediaManagerImpl")

    private val filterVideoProcessor =
        FilterVideoProcessor({ call.videoFilter }, { camera.surfaceTextureHelper })
    private val screenShareFilterVideoProcessor =
        FilterVideoProcessor({ null }, { screenShare.surfaceTextureHelper })

    // videoSource and videoTrack are nullable and recreated when factory changes (before joining)
    private var _videoSource: VideoSource? = null
    private var _screenShareVideoSource: VideoSource? = null
    private var _videoTrack: VideoTrack? = null
    private var _screenShareTrack: VideoTrack? = null

    /**
     * Guards lazy creation and disposal of the audio/video sources and tracks below.
     *
     * Sources and tracks can be disposed and recreated concurrently: [disposeTracksAndSources]
     * (called from factory recreation before joining, and from [cleanup] on call teardown) may run
     * while the AudioSwitch device-change callback triggers [MicrophoneManager.disable], which
     * accesses [audioTrack]/[audioSource] on a different thread. Without a lock, a getter could
     * observe a source that has already been disposed but not yet nulled out and pass it to WebRTC,
     * leading to "MediaSource has been disposed" crashes. The lock is reentrant so the track getters
     * can safely access their source getters.
     */
    private val mediaLock = Any()

    /**
     * Marks that the owning call has been torn down via [cleanup]. Guarded by [mediaLock].
     *
     * The [mediaLock] alone prevents observing a disposed-but-not-yet-nulled source (the crash). But
     * it does not stop the mic/camera mute paths from lazily rebuilding a track *after* a terminal
     * cleanup — which would also resurrect the [Call.peerConnectionFactory] via its lazy getter and
     * leak those native objects (nothing disposes them post-teardown).
     *
     * Once released, [runOnAudioTrackIfAvailable] / [runOnVideoTrackIfAvailable] become no-ops. Set
     * only on the terminal [cleanup] path and NOT in [disposeTracksAndSources], because
     * CallMediaManager.recreateFactoryAndAudioTracks disposes and then deliberately recreates
     * before joining.
     */
    private var released = false

    internal fun isReleased(): Boolean = synchronized(mediaLock) { released }

    /**
     * Runs [block] on the audio track when one exists or can be created. After [cleanup], does not
     * lazy-create a new track — a no-op if none exists (e.g. deferred mic-disable after leave).
     */
    internal fun runOnAudioTrackIfAvailable(block: (AudioTrack) -> Unit) {
        synchronized(mediaLock) {
            if (released) {
                logger.e {
                    "[runOnAudioTrackIfAvailable] MediaManager already cleaned up; skipping audio track operation"
                }
                return
            }
            if (_audioTrack == null) {
                _audioTrack = call.peerConnectionFactory.makeAudioTrack(
                    source = audioSource,
                    trackId = UUID.randomUUID().toString(),
                )
            }
            block(_audioTrack!!)
        }
    }

    /**
     * Runs [block] on the video track when one exists or can be created. After [cleanup], does not
     * lazy-create a new track — a no-op if none exists.
     */
    internal fun runOnVideoTrackIfAvailable(block: (VideoTrack) -> Unit) {
        synchronized(mediaLock) {
            if (released) {
                logger.e {
                    "[runOnVideoTrackIfAvailable] MediaManager already cleaned up; skipping video track operation"
                }
                return
            }
            if (_videoTrack == null) {
                _videoTrack = call.peerConnectionFactory.makeVideoTrack(
                    source = videoSource,
                    trackId = UUID.randomUUID().toString(),
                )
            }
            block(_videoTrack!!)
        }
    }

    val videoSource: VideoSource
        get() = synchronized(mediaLock) {
            if (_videoSource == null) {
                _videoSource = call.peerConnectionFactory.makeVideoSource(false, filterVideoProcessor)
            }
            _videoSource!!
        }

    val screenShareVideoSource: VideoSource
        get() = synchronized(mediaLock) {
            if (_screenShareVideoSource == null) {
                _screenShareVideoSource = call.peerConnectionFactory.makeVideoSource(true, screenShareFilterVideoProcessor)
            }
            _screenShareVideoSource!!
        }

    // for track ids we emulate the browser behaviour of random UUIDs, doing something different would be confusing
    // Todo : make videoTrack val in next major release and also move it out of MediaManager
    var videoTrack: VideoTrack
        get() = synchronized(mediaLock) {
            if (_videoTrack == null) {
                _videoTrack = call.peerConnectionFactory.makeVideoTrack(
                    source = videoSource,
                    trackId = UUID.randomUUID().toString(),
                )
            }
            _videoTrack!!
        }
        set(value) = synchronized(mediaLock) {
            _videoTrack = value
        }

    // Todo : make screenShareTrack val in next major release and also move it out of MediaManager
    var screenShareTrack: VideoTrack
        get() = synchronized(mediaLock) {
            if (_screenShareTrack == null) {
                _screenShareTrack = call.peerConnectionFactory.makeVideoTrack(
                    source = screenShareVideoSource,
                    trackId = UUID.randomUUID().toString(),
                )
            }
            _screenShareTrack!!
        }
        set(value) = synchronized(mediaLock) {
            _screenShareTrack = value
        }

    // audioSource and audioTrack are nullable and recreated when profile changes (before joining)
    private var _audioSource: AudioSource? = null
    private var _audioTrack: AudioTrack? = null

    val audioSource: AudioSource
        get() = synchronized(mediaLock) {
            if (_audioSource == null) {
                _audioSource = call.peerConnectionFactory.makeAudioSource(
                    buildAudioConstraints(microphone.effectiveSoftwareAudioProcessingEnabled),
                )
            }
            _audioSource!!
        }

    /**
     * Rebuilds the audio source and track with the current audio constraints and hands the new
     * track to [swap] so a live sender can be moved onto it.
     *
     * The constraints are fixed when a source is created, so this is the only way to change them
     * without rejoining. Runs under [mediaLock] so a racing getter cannot observe a half-swapped
     * pair, and rolls the new pair back if [swap] reports nothing was replaced — the live source
     * is never torn down for a swap that did not happen.
     *
     * The replaced track and source are disposed here and nowhere else: the sender is handed the
     * new track with ownership left behind, so disposal stays in one place.
     *
     * @param swap moves the published track over; true when it did, or when there is nothing
     * published yet and the new pair should simply become current.
     */
    internal fun replaceAudioSourceAndTrack(swap: (AudioTrack) -> Boolean): Boolean =
        synchronized(mediaLock) {
            if (released) return false
            val previousTrack = _audioTrack
            val previousSource = _audioSource
            val newSource = call.peerConnectionFactory.makeAudioSource(
                buildAudioConstraints(microphone.effectiveSoftwareAudioProcessingEnabled),
            )
            val newTrack = call.peerConnectionFactory.makeAudioTrack(
                source = newSource,
                trackId = UUID.randomUUID().toString(),
            )
            // A fresh track starts enabled, so the state the swap is replacing has to be carried
            // over. The outgoing track is the truth and `microphone.isEnabled` is not: `enable`
            // and `disable` only move `_status` when `fromUser` is true, so a lifecycle-driven
            // pause leaves the flow reading enabled while the track is off, and reading the flow
            // would unmute a call the app had muted. The flow is the fallback for the first
            // build, where there is no outgoing track to ask.
            newTrack.trySetEnabled(previousTrack?.tryEnabled() ?: microphone.isEnabled.value)

            if (!swap(newTrack)) {
                newTrack.dispose()
                newSource.dispose()
                return false
            }

            _audioSource = newSource
            _audioTrack = newTrack
            previousTrack?.dispose()
            previousSource?.dispose()
            true
        }

    // for track ids we emulate the browser behaviour of random UUIDs, doing something different would be confusing
    // Todo : make audioTrack val in next major release and also move it out of MediaManager
    var audioTrack: AudioTrack
        get() = synchronized(mediaLock) {
            if (_audioTrack == null) {
                _audioTrack = call.peerConnectionFactory.makeAudioTrack(
                    source = audioSource,
                    trackId = UUID.randomUUID().toString(),
                )
            }
            _audioTrack!!
        }
        set(value) = synchronized(mediaLock) {
            _audioTrack = value
        }

    /**
     * Disposes all tracks and sources without cleaning up camera/microphone infrastructure.
     * This is used when recreating the factory before joining, so it intentionally does NOT mark
     * the manager as [released] — the caller is expected to recreate the tracks afterwards.
     *
     * Disposes and nulls references atomically under [mediaLock], so a racing getter can never
     * observe a disposed-but-non-null source (it either runs before disposal and gets a valid
     * source, or after and lazily recreates a fresh one).
     */
    internal fun disposeTracksAndSources() = synchronized(mediaLock) {
        _audioTrack?.dispose()
        _audioSource?.dispose()
        _videoTrack?.dispose()
        _videoSource?.dispose()
        _screenShareTrack?.dispose()
        _screenShareVideoSource?.dispose()

        // Clear references
        _audioTrack = null
        _audioSource = null
        _videoTrack = null
        _videoSource = null
        _screenShareTrack = null
        _screenShareVideoSource = null
    }

    /**
     * Disables the audio track only if one has already been created. Avoids lazily constructing a
     * peer connection factory and native track during leave teardown.
     */
    internal fun disableAudioTrackIfCreated() {
        synchronized(mediaLock) {
            if (released) return
            _audioTrack?.trySetEnabled(false)
        }
    }

    /**
     * Releases process-wide audio routing immediately without disposing WebRTC tracks or sources.
     */
    internal fun releaseAudioRouting() {
        microphone.stopAudioRouting()
    }

    fun cleanup() {
        cleanup(releaseAudioRouting = true)
    }

    internal fun cleanup(releaseAudioRouting: Boolean) {
        // Terminal teardown: dispose tracks/sources and mark released so the mic/camera mute paths
        // ([runOnAudioTrackIfAvailable]/[runOnVideoTrackIfAvailable]) no-op afterwards instead of
        // lazily recreating native tracks/sources that nothing would dispose (leak).
        synchronized(mediaLock) {
            released = true
            disposeTracksAndSources()
        }
        // While the capture helpers' GL threads are still running. Disposing a helper quits that
        // thread, and the converter has to be released on it.
        releaseVideoProcessors()
        // Cleanup camera and microphone infrastructure
        camera.cleanup()
        screenShare.cleanup()
        microphone.cleanup(releaseAudioRouting = releaseAudioRouting)
    }

    private fun releaseVideoProcessors() {
        if (camera.hasSurfaceTextureHelper()) {
            filterVideoProcessor.release(camera.surfaceTextureHelper)
        }
        if (screenShare.hasSurfaceTextureHelper()) {
            screenShareFilterVideoProcessor.release(screenShare.surfaceTextureHelper)
        }
    }
}

fun MediaStreamTrack.trySetEnabled(enabled: Boolean) = safeCall { setEnabled(enabled) }

/**
 * The track's own enabled flag, or null when it cannot answer — a disposed track throws from
 * native rather than reporting a value.
 */
internal fun MediaStreamTrack.tryEnabled(): Boolean? = safeCallWithDefault(null) { enabled() }
