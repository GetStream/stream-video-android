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

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.getstream.video.android.compose.permission.LaunchCallPermissions
import io.getstream.video.android.compose.theme.VideoTheme
import io.getstream.video.android.compose.ui.components.call.renderer.FloatingParticipantVideo
import io.getstream.video.android.compose.ui.components.call.renderer.MirrorMode
import io.getstream.video.android.compose.ui.components.call.renderer.ParticipantVideo
import io.getstream.video.android.core.RealtimeConnection
import io.getstream.video.android.core.StreamVideo

/**
 * This tutorial demonstrates how to implement a video call screen by using low-level APIs, such as
 * [ParticipantVideo] and [FloatingParticipantVideo]. You can build your own call screen with theses
 * components.
 *
 * You will be able to build your call screen following the steps below.
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        // step1 & step2 - the user and the StreamVideo client are created once in [VideoApp].
        val client = StreamVideo.instance()

        setContent {
            // step3 - request permissions and join a call, which type is `default`.
            val call = remember { client.call(type = "default", id = TutorialCredentials.CALL_ID) }
            var joinError by remember { mutableStateOf<String?>(null) }
            LaunchCallPermissions(call = call) {
                call.join(create = true).onError { joinError = it.message }
            }
            BackHandler {
                call.leave()
                finish()
            }

            // step4 - apply VideoTheme
            VideoTheme {
                // step5 - define required properties
                val remoteParticipants by call.state.remoteParticipants.collectAsStateWithLifecycle()
                val remoteParticipant = remoteParticipants.firstOrNull()
                val me by call.state.me.collectAsStateWithLifecycle()
                val connection by call.state.connection.collectAsStateWithLifecycle()
                var parentSize: IntSize by remember { mutableStateOf(IntSize(0, 0)) }

                // step6 - render text that displays the connection status
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxSize()
                        .background(VideoTheme.colors.borderCoreDefault)
                        // keeps the content clear of the system bars and display cutouts
                        .safeDrawingPadding()
                        .onSizeChanged { parentSize = it },
                ) {
                    val error = joinError
                    if (error != null) {
                        Text(
                            modifier = Modifier.padding(30.dp),
                            text = "Couldn't join the call: $error",
                            fontSize = 20.sp,
                            color = VideoTheme.colors.textPrimary,
                            textAlign = TextAlign.Center,
                        )
                    } else if (remoteParticipant != null) {
                        ParticipantVideo(
                            modifier = Modifier.fillMaxSize(),
                            call = call,
                            participant = remoteParticipant,
                            mirrorMode = MirrorMode.AUTO,
                        )
                    } else {
                        if (connection != RealtimeConnection.Connected) {
                            Text(
                                text = "waiting for a remote participant...",
                                fontSize = 30.sp,
                                color = VideoTheme.colors.textPrimary,
                            )
                        } else {
                            Text(
                                modifier = Modifier.padding(30.dp),
                                text = "Join call ${call.id} in your browser to see the video here",
                                fontSize = 30.sp,
                                color = VideoTheme.colors.textPrimary,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }

                    // floating video UI for the local video participant
                    me?.let { localVideo ->
                        FloatingParticipantVideo(
                            modifier = Modifier.align(Alignment.TopEnd),
                            call = call,
                            participant = localVideo,
                            parentBounds = parentSize,
                        )
                    }
                }
            }
        }
    }
}
