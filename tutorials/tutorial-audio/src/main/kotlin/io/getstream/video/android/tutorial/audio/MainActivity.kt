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

package io.getstream.video.android.tutorial.audio

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.getstream.video.android.compose.permission.LaunchMicrophonePermissions
import io.getstream.video.android.compose.theme.VideoTheme
import io.getstream.video.android.compose.ui.components.audio.AudioRoomContent
import io.getstream.video.android.core.RealtimeConnection
import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.core.pip.PictureInPictureConfiguration
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        // step1 & step2 - the user and the StreamVideo client are created once in [AudioApp].
        val client = StreamVideo.instance()

        setContent {
            // step3 - join a call, which type is `audio_room`.
            val call = remember { client.call("audio_room", TutorialCredentials.CALL_ID) }
            val scope = rememberCoroutineScope()
            var joinError by remember { mutableStateOf<String?>(null) }
            LaunchMicrophonePermissions(call = call) {
                scope.launch {
                    call.join(create = true).onError { joinError = it.message }
                }
            }

            // step4 - apply VideoTheme
            VideoTheme {
                val connect by call.state.connection.collectAsStateWithLifecycle()

                // keeps the content clear of the system bars and display cutouts
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(VideoTheme.colors.backgroundCoreApp)
                        .safeDrawingPadding(),
                ) {
                    val error = joinError
                    // step5 - render AudioRoom
                    if (error != null) {
                        Text(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(30.dp),
                            text = "Couldn't join the audio room: $error",
                            color = VideoTheme.colors.textPrimary,
                            textAlign = TextAlign.Center,
                        )
                    } else if (connect == RealtimeConnection.Connected) {
                        AudioRoomContent(
                            modifier = Modifier.padding(32.dp),
                            call = call,
                            title = "Audio Room Number 05",
                            // keeps the microphone on when the user leaves the app
                            pictureInPictureConfiguration = PictureInPictureConfiguration(
                                enable = true,
                            ),
                            onLeaveRoom = {
                                call.leave()
                                finish()
                            },
                            onBackPressed = {
                                call.leave()
                                finish()
                            },
                        )
                    } else {
                        CircularProgressIndicator(
                            modifier = Modifier.align(Alignment.Center),
                            color = VideoTheme.colors.accentPrimary,
                        )
                    }
                }
            }
        }
    }
}
