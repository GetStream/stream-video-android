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

package io.getstream.video.android.tutorial.livestream

import android.app.Application
import android.util.Log
import io.getstream.log.Priority
import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.core.StreamVideoBuilder
import io.getstream.video.android.core.config.StreamDiagnosticsConfig
import io.getstream.video.android.core.config.StreamNotificationsConfig
import io.getstream.video.android.core.logging.LoggingLevel
import io.getstream.video.android.core.notifications.NotificationConfig
import io.getstream.video.android.core.notifications.internal.service.CallServiceConfigRegistry
import io.getstream.video.android.core.notifications.internal.service.DefaultCallConfigurations
import io.getstream.video.android.model.User

/**
 * All tutorial credentials in one place.
 *
 * Add `STREAM_API_KEY`, `STREAM_USER_TOKEN` and `STREAM_USER_ID` to the gitignored root
 * `local.properties` to use your own app. All three keys are required for local overrides
 * (`getstream env` only writes `STREAM_API_KEY`); if only a subset is set, a warning is logged
 * and the tutorial falls back to Stream's shared demo app, which accepts development tokens.
 * Never commit a real user token.
 */
object TutorialCredentials {
    private const val TAG = "TutorialCredentials"

    private val localValues = listOf(
        BuildConfig.STREAM_API_KEY,
        BuildConfig.STREAM_USER_TOKEN,
        BuildConfig.STREAM_USER_ID,
    )
    private val useLocal = localValues.all { it.isNotBlank() }

    init {
        if (!useLocal && localValues.any { it.isNotBlank() }) {
            Log.w(
                TAG,
                "Partial Stream credentials found in local.properties (`getstream env` only writes " +
                    "STREAM_API_KEY). Add STREAM_API_KEY, STREAM_USER_TOKEN and STREAM_USER_ID to " +
                    "use your own app; falling back to Stream's shared demo app.",
            )
        }
    }

    val apiKey = if (useLocal) BuildConfig.STREAM_API_KEY else "k436tyde94hj" // demo API key
    val userId = if (useLocal) BuildConfig.STREAM_USER_ID else "Darth_Krayt"
    val userToken = if (useLocal) BuildConfig.STREAM_USER_TOKEN else StreamVideo.devToken(userId)
}

class LiveApp : Application() {

    override fun onCreate() {
        super.onCreate()

        // StreamVideoBuilder allows a single client per process, so build it once here instead of
        // in a composable or an Activity, which are recreated on recomposition and configuration changes.
        if (StreamVideo.instanceOrNull() == null) {
            // step1 - create a user. Roles are assigned on the server, never in the app.
            val user = User(
                id = TutorialCredentials.userId, // any string
                name = "Tutorial", // name and image are used in the UI
            )

            val callServiceConfigRegistry = CallServiceConfigRegistry()
            callServiceConfigRegistry.register(
                DefaultCallConfigurations.getLivestreamCallServiceConfig(),
            )

            // step2 - initialize StreamVideo. For a production app we recommend providing the client through a DI module.
            StreamVideoBuilder(
                context = this,
                apiKey = TutorialCredentials.apiKey,
                user = user,
                token = TutorialCredentials.userToken,
                diagnostics = StreamDiagnosticsConfig(
                    loggingLevel = LoggingLevel(
                        priority = if (BuildConfig.DEBUG) Priority.DEBUG else Priority.ERROR,
                    ),
                ),
                notifications = StreamNotificationsConfig(
                    notificationConfig = NotificationConfig(
                        notificationHandler = LiveStreamNotificationHandler(this),
                    ),
                    callServiceConfigRegistry = callServiceConfigRegistry,
                ),
            ).build()
        }
    }
}
