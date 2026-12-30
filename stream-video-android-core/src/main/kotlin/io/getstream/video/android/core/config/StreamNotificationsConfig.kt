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

package io.getstream.video.android.core.config

import android.app.Notification
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.notifications.NotificationConfig
import io.getstream.video.android.core.notifications.internal.service.CallServiceConfigRegistry
import io.getstream.video.android.core.notifications.internal.telecom.TelecomConfig
import io.getstream.video.android.core.ringing.RingStatePollingConfig
import io.getstream.video.android.core.sounds.MutedRingingConfig
import io.getstream.video.android.core.sounds.RingingCallVibrationConfig
import io.getstream.video.android.core.sounds.RingingConfig
import io.getstream.video.android.core.sounds.disableVibrationConfig

/**
 * Notification, ringing and call service options for
 * [io.getstream.video.android.core.StreamVideoBuilder].
 *
 * @property notificationConfig The configurations for handling push notification.
 * @property callServiceConfigRegistry The foreground service configuration for each call type: whether
 * the service runs, which service class it uses, its audio usage, Telecom and moderation settings.
 * Null uses the SDK defaults for every call type.
 * @property ringingConfig Sounds played for incoming and outgoing calls. Null plays the sounds bundled
 * with the SDK, see [io.getstream.video.android.core.sounds.defaultResourcesRingingConfig]. Pass
 * [io.getstream.video.android.core.sounds.emptyRingingConfig] for silence.
 * @property mutedRingingConfig Whether those sounds play while the device is muted. Null keeps the
 * default of staying silent.
 * @property vibrationConfig Vibration for incoming calls. Disabled by default.
 * @property telecomConfig Android Telecom integration. Null uses the SDK default: on Android 17 and
 * higher a [TelecomConfig] with the app's package name, and no configuration on lower versions.
 * @property ringStatePolling How an outgoing ring falls back to reading its state when the websocket
 * stops delivering ring events. Null disables the fallback.
 * @property rejectCallWhenBusy Automatically rejects incoming calls when the user is already in another
 * call. When enabled, the SDK suppresses incoming call notifications, and `CallRingEvent` is not
 * propagated if there is an active or ongoing ringing call.
 * @property ringNotification Intended to replace the notification for incoming calls. The SDK does not
 * read this value at the moment, so setting it has no effect. Set
 * [NotificationConfig.notificationHandler] to customize notifications.
 */
public data class StreamNotificationsConfig @JvmOverloads constructor(
    public val notificationConfig: NotificationConfig = NotificationConfig(),
    public val callServiceConfigRegistry: CallServiceConfigRegistry? = null,
    public val ringingConfig: RingingConfig? = null,
    public val mutedRingingConfig: MutedRingingConfig? = null,
    public val vibrationConfig: RingingCallVibrationConfig = disableVibrationConfig(),
    public val telecomConfig: TelecomConfig? = null,
    public val ringStatePolling: RingStatePollingConfig? = RingStatePollingConfig(),
    public val rejectCallWhenBusy: Boolean = false,
    public val ringNotification: ((call: Call) -> Notification?)? = null,
)
