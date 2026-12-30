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

package io.getstream.video.android.tutorial.video

import android.app.Application
import android.util.Log
import io.getstream.log.Priority
import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.core.StreamVideoBuilder
import io.getstream.video.android.core.config.StreamDiagnosticsConfig
import io.getstream.video.android.core.logging.LoggingLevel
import io.getstream.video.android.model.User

/**
 * All tutorial credentials in one place.
 *
 * Add `STREAM_API_KEY`, `STREAM_USER_TOKEN` and `STREAM_USER_ID` to the gitignored root
 * `local.properties`, or replace the placeholders below following the instructions at
 * https://getstream.io/video/docs/android/playground/demo-credentials/.
 * All three keys are required for local overrides (`getstream env` only writes `STREAM_API_KEY`);
 * if only a subset is set, a warning is logged and placeholder values are used.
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
                    "use local overrides; falling back to placeholder values.",
            )
        }
    }

    val apiKey = if (useLocal) BuildConfig.STREAM_API_KEY else "REPLACE_WITH_API_KEY"
    val userToken = if (useLocal) BuildConfig.STREAM_USER_TOKEN else "REPLACE_WITH_TOKEN"
    val userId = if (useLocal) BuildConfig.STREAM_USER_ID else "REPLACE_WITH_USER_ID"
    const val CALL_ID = "REPLACE_WITH_CALL_ID"
}

class VideoApp : Application() {

    override fun onCreate() {
        super.onCreate()

        // StreamVideoBuilder allows a single client per process, so build it once here instead of
        // in an Activity, which is recreated on configuration changes.
        if (StreamVideo.instanceOrNull() == null) {
            // step1 - create a user.
            val user = User(
                id = TutorialCredentials.userId, // any string
                name = "Tutorial", // name and image are used in the UI
                image = "https://bit.ly/2TIt8NR",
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
            ).build()
        }
    }
}
