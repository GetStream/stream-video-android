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

import android.media.AudioAttributes
import io.getstream.video.android.core.moderations.ModerationConfig
import io.getstream.video.android.core.utils.isAndroid17OrHigher
import io.getstream.video.android.model.StreamCallId

// Constants
/** Marker for all the call types. */
internal const val ANY_MARKER = "ALL_CALL_TYPES"

// API
/**
 * Configuration class for the call foreground service.
 * @param serviceClass Name of the service to run
 *
 * @see callServiceConfig
 * @see livestreamCallServiceConfig
 * @see livestreamAudioCallServiceConfig
 * @see livestreamGuestCallServiceConfig
 * @see audioCallServiceConfig
 *
 */
public data class CallServiceConfig(
    val runCallServiceInForeground: Boolean = true,
    val audioUsage: Int = AudioAttributes.USAGE_VOICE_COMMUNICATION,
    @Deprecated(
        "This property will be removed soon. Please use CallServiceConfigRegistry",
        ReplaceWith("CallServiceConfigRegistry"),
    )
    val callServicePerType: Map<String, Class<*>> = mapOf(
        Pair(ANY_MARKER, CallService::class.java),
    ),
    val serviceClass: Class<*> = CallService::class.java,
    /**
     * Registers the call with Android Telecom when the device, permission, and client
     * configuration allow it.
     *
     * The platform default is on for Android 17 and newer. [DefaultCallConfigurations.default]
     * and [DefaultCallConfigurations.audioCall] keep that default. Livestream and audio-room
     * presets set this to false. Telecom holds the device in communication audio mode and ends
     * the call when the system places it on hold, which does not fit a broadcast or a room.
     */
    val enableTelecom: Boolean = isAndroid17OrHigher(),
    val moderationConfig: ModerationConfig = ModerationConfig(),
)

/**
 * Returns the default call foreground service configuration.
 * Uses: `FOREGROUND_SERVICE_TYPE_PHONE_CALL`.
 */

@Deprecated(
    "Please use DefaultCallConfigurations.default",
    ReplaceWith("DefaultCallConfigurations.default"),
)
public fun callServiceConfig(): CallServiceConfig {
    return CallServiceConfig(
        runCallServiceInForeground = true,
        callServicePerType = mapOf(
            Pair(ANY_MARKER, CallService::class.java),
        ),
    )
}

/**
 * Returns a foreground service configuration appropriate for livestream hosts.
 * Uses: `FOREGROUND_SERVICE_TYPE_CAMERA` and `FOREGROUND_SERVICE_TYPE_MICROPHONE`.
 */
@Deprecated(
    "Please use DefaultCallConfigurations.livestream",
    ReplaceWith("DefaultCallConfigurations.livestream"),
)
public fun livestreamCallServiceConfig(): CallServiceConfig {
    return CallServiceConfig(
        runCallServiceInForeground = true,
        enableTelecom = false,
        callServicePerType = mapOf(
            Pair(ANY_MARKER, CallService::class.java),
            Pair("livestream", LivestreamCallService::class.java),
        ),
    )
}

/**
 * Returns a foreground service configuration appropriate for audio-only livestream hosts.
 * Uses: `FOREGROUND_SERVICE_TYPE_MICROPHONE`.
 */
@Deprecated(
    "Please use DefaultCallConfigurations.livestreamAudioCall",
    replaceWith = ReplaceWith("DefaultCallConfigurations.livestreamAudioCall"),
)
public fun livestreamAudioCallServiceConfig(): CallServiceConfig {
    return CallServiceConfig(
        runCallServiceInForeground = true,
        enableTelecom = false,
        callServicePerType = mapOf(
            Pair(ANY_MARKER, CallService::class.java),
            Pair("livestream", LivestreamAudioCallService::class.java),
        ),
    )
}

/**
 * Returns a foreground service configuration appropriate for livestream viewers.
 * Uses: `FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK`.
 */
@Deprecated(
    "Please use DefaultCallConfigurations.livestreamGuestCall",
    ReplaceWith("DefaultCallConfigurations.livestreamGuestCall"),
)
public fun livestreamGuestCallServiceConfig(): CallServiceConfig {
    return CallServiceConfig(
        runCallServiceInForeground = true,
        audioUsage = AudioAttributes.USAGE_MEDIA,
        enableTelecom = false,
        callServicePerType = mapOf(
            Pair(ANY_MARKER, CallService::class.java),
            Pair("livestream", LivestreamViewerService::class.java),
        ),
    )
}

/**
 * Returns a foreground service configuration appropriate for audio-only calls.
 * Uses: `FOREGROUND_SERVICE_TYPE_MICROPHONE`.
 */
@Deprecated(
    "Please use DefaultCallConfigurations.audioCall",
    ReplaceWith("DefaultCallConfigurations.audioCall"),
)
public fun audioCallServiceConfig(): CallServiceConfig {
    return CallServiceConfig(
        runCallServiceInForeground = true,
        callServicePerType = mapOf(
            Pair(ANY_MARKER, CallService::class.java),
            Pair("audio_call", AudioCallService::class.java),
        ),
    )
}

// Internal
@Deprecated(
    "Will be removed soon, use CallServiceConfigRegistry.get()",
    ReplaceWith("CallServiceConfigRegistry.get()"),
)
internal fun resolveServiceClass(callId: StreamCallId, config: CallServiceConfig): Class<*> {
    val callType = callId.type
    val resolvedServiceClass = config.callServicePerType[callType]
    return resolvedServiceClass ?: config.callServicePerType[ANY_MARKER] ?: CallService::class.java
}
