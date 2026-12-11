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

package io.getstream.video.android.core.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.getstream.log.taggedLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Listener interface for audio device changes using StreamAudioDevice.
 */
internal typealias StreamAudioDeviceChangeListener = (
    devices: List<StreamAudioDevice>,
    selectedDevice: StreamAudioDevice?,
) -> Unit

/**
 * Custom AudioSwitch implementation using Android's AudioManager APIs.
 * Replaces Twilio's AudioSwitch library with native Android functionality.
 * Uses StreamAudioDevice for all device operations.
 */
internal class StreamAudioSwitch(
    private val context: Context,
    preferredDeviceList: List<Class<out StreamAudioDevice>>? = null,
    private val onDeviceSelected: ((StreamAudioDevice) -> Unit)? = null,
) {
    private val logger by taggedLogger(TAG)

    private val preferredDeviceList: List<Class<out StreamAudioDevice>> =
        preferredDeviceList ?: getDefaultPreferredDeviceList()

    private val audioManager: AudioManager = context.getSystemService(
        Context.AUDIO_SERVICE,
    ) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var audioDeviceChangeListener: StreamAudioDeviceChangeListener? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var isStarted = false
    private var previousAudioMode: Int? = null

    // Device manager - selected based on SDK version in start()
    private var deviceManager: AudioDeviceManager? = null

    // Audio focus management
    private var audioFocusRequest: AudioFocusRequest? = null
    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        val typeOfChange: String = when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> "AUDIOFOCUS_GAIN"
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT -> "AUDIOFOCUS_GAIN_TRANSIENT"
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE -> "AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE"
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK -> "AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK"
            AudioManager.AUDIOFOCUS_LOSS -> "AUDIOFOCUS_LOSS"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "AUDIOFOCUS_LOSS_TRANSIENT"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK"
            else -> "AUDIOFOCUS_INVALID"
        }
        logger.d { "[onAudioFocusChange] focusChange: $typeOfChange" }
    }

    private val _availableDevices = MutableStateFlow<List<StreamAudioDevice>>(emptyList())
    public val availableDevices: StateFlow<List<StreamAudioDevice>> = _availableDevices.asStateFlow()

    private val _selectedDeviceState = MutableStateFlow<StreamAudioDevice?>(null)
    public val selectedDeviceState: StateFlow<StreamAudioDevice?> = _selectedDeviceState.asStateFlow()

    // Track previous device before Bluetooth was selected (for fallback on Bluetooth failure)
    private var previousDeviceBeforeBluetooth: StreamAudioDevice? = null

    /**
     * Starts monitoring audio devices and begins device enumeration.
     * @param listener Callback that receives device updates
     */
    public fun start(listener: StreamAudioDeviceChangeListener? = null) {
        synchronized(this) {
            if (isStarted) {
                logger.w { "[start] AudioSwitch already started" }
                return
            }

            audioDeviceChangeListener = listener
            isStarted = true

            logger.d { "[start] Starting AudioSwitch" }

            // Create appropriate device manager based on SDK version
            deviceManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                logger.d { "[start] Using ModernAudioDeviceManager (API 31+)" }
                ModernAudioDeviceManager(audioManager)
            } else {
                logger.d { "[start] Using LegacyAudioDeviceManager (API 24-30)" }
                LegacyAudioDeviceManager(
                    context = context,
                    audioManager = audioManager,
                    onDeviceChange = { enumerateDevices() },
                    onBluetoothConnectionFailure = { handleBluetoothConnectionFailure() },
                )
            }

            // Set audio mode to communication for call audio
            setAudioModeInCommunication()

            // Request audio focus for voice communication
            requestAudioFocus()

            // Start the device manager
            deviceManager?.start()

            // Register device callback (always available since minSdk is 24)
            registerDeviceCallback()

            // Initial device enumeration
            enumerateDevices()
        }
    }

    /**
     * Stops monitoring audio devices and releases resources.
     */
    public fun stop() {
        synchronized(this) {
            if (!isStarted) {
                logger.w { "[stop] AudioSwitch not started" }
                return
            }

            logger.d { "[stop] Stopping AudioSwitch" }

            // Deactivate audio routing
            deactivate()

            // Abandon audio focus
            abandonAudioFocus()

            // Restore previous audio mode
            restoreAudioMode()

            // Unregister device callback
            unregisterDeviceCallback()

            // Stop and clear device manager
            deviceManager?.stop()
            deviceManager = null

            audioDeviceChangeListener = null
            isStarted = false
            _availableDevices.value = emptyList()
            _selectedDeviceState.value = null
            previousDeviceBeforeBluetooth = null
        }
    }

    /**
     * Stops monitoring audio devices without touching the process-wide audio route.
     *
     * Unlike [stop], the audio mode is not restored and the device manager's route (communication
     * device, Bluetooth SCO, speakerphone) is not cleared, so another call that owns audio routing
     * keeps its mode and output. The device callback, the device manager's listeners and this
     * switch's own audio focus request are released.
     */
    public fun stopKeepingAudioRouting() {
        synchronized(this) {
            if (!isStarted) {
                logger.w { "[stopKeepingAudioRouting] AudioSwitch not started" }
                return
            }

            logger.d { "[stopKeepingAudioRouting] Stopping AudioSwitch, audio route left as is" }

            // Only this switch's request: the call that owns routing keeps its own.
            abandonAudioFocus()

            unregisterDeviceCallback()

            deviceManager?.release()
            deviceManager = null

            // The owning call's mode stays; a later stop() must not restore this snapshot.
            previousAudioMode = null
            audioDeviceChangeListener = null
            isStarted = false
            _availableDevices.value = emptyList()
            _selectedDeviceState.value = null
            previousDeviceBeforeBluetooth = null
        }
    }

    /**
     * Selects an audio device for routing.
     * @param device The device to select, or null for automatic selection
     */
    public fun selectDevice(device: StreamAudioDevice?) {
        selectStreamAudioDevice(device)
    }

    /**
     * Deactivates audio routing.
     */
    public fun deactivate() {
        synchronized(this) {
            logger.d { "[deactivate] Deactivating audio routing" }
            // Note: Audio focus is managed by WebRTC, not by device switching
        }
    }

    /**
     * Gets the currently selected device.
     */
    public fun getSelectedDevice(): StreamAudioDevice? = _selectedDeviceState.value

    /**
     * Gets the list of available devices.
     */
    public fun getAvailableDevices(): List<StreamAudioDevice> = _availableDevices.value

    /**
     * Selects a native audio device for routing.
     * @param device The device to select, or null for automatic selection
     */
    public fun selectStreamAudioDevice(device: StreamAudioDevice?) {
        synchronized(this) {
            if (!isStarted) {
                logger.w { "[selectStreamAudioDevice] AudioSwitch not started" }
                return
            }

            logger.i { "[selectStreamAudioDevice] Selecting native device: $device" }

            val deviceToSelect = device ?: selectCustomDeviceByPriority()
            val currentSelected = _selectedDeviceState.value

            if (deviceToSelect != null) {
                val manager = deviceManager
                if (manager != null) {
                    // If switching to Bluetooth, save the previous device for fallback
                    if (deviceToSelect is StreamAudioDevice.BluetoothHeadset &&
                        currentSelected != null &&
                        currentSelected !is StreamAudioDevice.BluetoothHeadset
                    ) {
                        previousDeviceBeforeBluetooth = currentSelected
                        logger.d {
                            "[selectNativeDevice] Saving previous device before Bluetooth: $previousDeviceBeforeBluetooth"
                        }
                    }

                    val success = manager.selectDevice(deviceToSelect)
                    if (success) {
                        _selectedDeviceState.value = deviceToSelect
                        logger.d { "[selectNativeDevice] Native device selected: $deviceToSelect" }
                        traceDeviceSelected(deviceToSelect)
                    } else {
                        logger.w { "[selectNativeDevice] Failed to select native device: $deviceToSelect" }
                        // Fallback to automatic selection if the requested device is not available
                        val autoSelected = selectCustomDeviceByPriority()
                        if (autoSelected != null && autoSelected != deviceToSelect) {
                            selectStreamAudioDevice(autoSelected)
                        }
                    }
                } else {
                    logger.w { "[selectNativeDevice] Device manager not initialized" }
                }
            } else {
                logger.w { "[selectNativeDevice] No device available to select" }
                deviceManager?.clearDevice()
                _selectedDeviceState.value = null
            }
        }
    }

    /**
     * Selects a device by priority from available native devices.
     */
    private fun selectCustomDeviceByPriority(): StreamAudioDevice? {
        val availableDevices = _availableDevices.value
        if (availableDevices.isEmpty()) {
            return null
        }

        // Select device based on preferredDeviceList priority
        for (preferredType in preferredDeviceList) {
            val device = availableDevices.find { preferredType.isInstance(it) }
            if (device != null) {
                return device
            }
        }

        // Fallback to first available device
        return availableDevices.firstOrNull()
    }

    private fun registerDeviceCallback() {
        if (audioDeviceCallback != null) {
            return
        }

        audioDeviceCallback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                logger.d { "[onAudioDevicesAdded] Devices added: ${addedDevices.size}" }
                enumerateDevices()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                logger.d { "[onAudioDevicesRemoved] Devices removed: ${removedDevices.size}" }
                enumerateDevices()
            }
        }

        StreamAudioManager.registerAudioDeviceCallback(
            audioManager,
            audioDeviceCallback!!,
            mainHandler,
        )
    }

    private fun unregisterDeviceCallback() {
        audioDeviceCallback?.let { callback ->
            StreamAudioManager.unregisterAudioDeviceCallback(audioManager, callback)
            audioDeviceCallback = null
        }
    }

    private fun enumerateDevices() {
        // Enumerate devices using the device manager (which works with NativeStreamAudioDevice)
        val manager = deviceManager
        val nativeDevices = manager?.enumerateDevices() ?: emptyList()

        _availableDevices.value = nativeDevices

        // Update selected device
        val currentSelected = _selectedDeviceState.value
        val selectedStillAvailable = currentSelected?.let { selected ->
            nativeDevices.any { candidate -> isSameAudioDevice(candidate, selected, nativeDevices) }
        } ?: false
        if (currentSelected != null && !selectedStillAvailable) {
            logger.w { "[enumerateDevices] Selected device no longer available: $currentSelected" }
            deviceManager?.clearDevice()
            _selectedDeviceState.value = null
        } else {
            // Update from manager
            val managerSelected = manager?.getSelectedDevice()
            if (managerSelected != null) {
                val hasChanged = currentSelected == null ||
                    !isSameAudioDevice(managerSelected, currentSelected, nativeDevices)
                _selectedDeviceState.value = managerSelected
                if (hasChanged) {
                    traceDeviceSelected(managerSelected)
                }
            }
        }

        // Notify listener
        audioDeviceChangeListener?.invoke(nativeDevices, _selectedDeviceState.value)
    }

    private fun isSameAudioDevice(
        first: StreamAudioDevice,
        second: StreamAudioDevice,
        availableDevices: List<StreamAudioDevice>,
    ): Boolean {
        if (first::class != second::class) return false
        if (first is StreamAudioDevice.BluetoothHeadset && second is StreamAudioDevice.BluetoothHeadset) {
            val firstId = first.audioDeviceInfo?.id
            val secondId = second.audioDeviceInfo?.id
            return firstId != null && secondId != null && firstId == secondId
        }

        return true
    }

    private fun traceDeviceSelected(device: StreamAudioDevice) {
        try {
            onDeviceSelected?.invoke(device)
        } catch (e: Exception) {
            logger.e(e) { "[traceDeviceSelected] Failed to emit trace: ${e.message}" }
        }
    }

    /**
     * Handles Bluetooth connection failure by reverting to the previously selected device.
     */
    private fun handleBluetoothConnectionFailure() {
        logger.w {
            "[handleBluetoothConnectionFailure] Bluetooth connection failed, reverting to previous device"
        }

        val availableDevices = _availableDevices.value

        // First, try to revert to the device that was selected before Bluetooth
        val previousDevice = previousDeviceBeforeBluetooth
        if (previousDevice != null) {
            if (availableDevices.contains(previousDevice)) {
                logger.d { "[handleBluetoothConnectionFailure] Reverting to previous device: $previousDevice" }
                previousDeviceBeforeBluetooth = null // Clear after use
                selectStreamAudioDevice(previousDevice)
                return
            } else {
                logger.d {
                    "[handleBluetoothConnectionFailure] Previous device no longer available: $previousDeviceBeforeBluetooth"
                }
                previousDeviceBeforeBluetooth = null
            }
        }

        // Fallback to automatic selection by priority if no previous device
        logger.d { "[handleBluetoothConnectionFailure] No previous device, using automatic selection" }
        val autoSelected = selectCustomDeviceByPriority()
        if (autoSelected != null) {
            selectStreamAudioDevice(autoSelected)
        }
    }

    /**
     * Requests audio focus for audio routing.
     * Uses AudioFocusRequest on API 26+ and legacy requestAudioFocus on older versions.
     */
    private fun requestAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // Use generic audio attributes - the actual usage will be set by AudioTrack
                val audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()

                val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(audioAttributes)
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener(audioFocusChangeListener)
                    .build()

                val result = audioManager.requestAudioFocus(focusRequest)
                audioFocusRequest = focusRequest

                logger.d { "[requestAudioFocus] Audio focus request result: $result" }
                if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    logger.d { "[requestAudioFocus] Audio focus granted" }
                } else {
                    logger.w { "[requestAudioFocus] Audio focus not granted, result: $result" }
                }
            } else {
                // Legacy API - uses stream type instead of usage
                @Suppress("DEPRECATION")
                val result = audioManager.requestAudioFocus(
                    audioFocusChangeListener,
                    AudioManager.STREAM_VOICE_CALL,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
                )
                logger.d { "[requestAudioFocus] Audio focus request result: $result" }
                if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    logger.d { "[requestAudioFocus] Audio focus granted" }
                } else {
                    logger.w { "[requestAudioFocus] Audio focus not granted, result: $result" }
                }
            }
        } catch (e: Exception) {
            logger.e(e) { "[requestAudioFocus] Error requesting audio focus: ${e.message}" }
        }
    }

    /**
     * Abandons audio focus.
     */
    private fun abandonAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { request ->
                    val result = audioManager.abandonAudioFocusRequest(request)
                    logger.d { "[abandonAudioFocus] Audio focus abandoned, result: $result" }
                    audioFocusRequest = null
                }
            } else {
                @Suppress("DEPRECATION")
                val result = audioManager.abandonAudioFocus(audioFocusChangeListener)
                logger.d { "[abandonAudioFocus] Audio focus abandoned, result: $result" }
            }
        } catch (e: Exception) {
            logger.e(e) { "[abandonAudioFocus] Error abandoning audio focus: ${e.message}" }
        }
    }

    /**
     * False asks for [AudioManager.MODE_NORMAL] so a music profile can leave the vendor VoIP
     * capture chain. Remembered because [start] sets the mode again.
     */
    private var communicationModeEnabled: Boolean = true

    /**
     * Chooses between [AudioManager.MODE_IN_COMMUNICATION] and [AudioManager.MODE_NORMAL].
     *
     * @return true when the mode was applied.
     */
    public fun setCommunicationModeEnabled(enabled: Boolean): Boolean {
        communicationModeEnabled = enabled
        return applyRequestedAudioMode()
    }

    private fun setAudioModeInCommunication() {
        applyRequestedAudioMode()
    }

    private fun applyRequestedAudioMode(): Boolean {
        return try {
            if (previousAudioMode == null) {
                previousAudioMode = audioManager.mode
            }
            val mode = if (communicationModeEnabled) {
                AudioManager.MODE_IN_COMMUNICATION
            } else {
                AudioManager.MODE_NORMAL
            }
            audioManager.mode = mode
            logger.d { "[applyRequestedAudioMode] mode=${audioManager.mode}" }
            true
        } catch (e: Exception) {
            logger.e(e) { "[applyRequestedAudioMode] Error setting audio mode: ${e.message}" }
            false
        }
    }

    private fun restoreAudioMode() {
        val modeToRestore = previousAudioMode ?: return
        try {
            audioManager.mode = modeToRestore
            logger.d { "[restoreAudioMode] mode=${audioManager.mode}" }
        } catch (e: Exception) {
            logger.e(e) { "[restoreAudioMode] Error restoring audio mode: ${e.message}" }
        } finally {
            previousAudioMode = null
        }
    }

    public companion object {
        private const val TAG = "StreamAudioSwitch"

        /**
         * Returns the default preferred device list:
         * BluetoothHeadset -> WiredHeadset -> Earpiece -> Speakerphone
         */
        @JvmStatic
        fun getDefaultPreferredDeviceList(): List<Class<out StreamAudioDevice>> {
            return listOf(
                StreamAudioDevice.BluetoothHeadset::class.java,
                StreamAudioDevice.WiredHeadset::class.java,
                StreamAudioDevice.Earpiece::class.java,
                StreamAudioDevice.Speakerphone::class.java,
            )
        }
    }
}
