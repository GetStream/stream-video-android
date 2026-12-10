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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.getstream.video.android.compose.permission.LaunchCallPermissions
import io.getstream.video.android.compose.theme.VideoTheme
import io.getstream.video.android.compose.ui.components.call.activecall.CallContent
import io.getstream.video.android.compose.ui.components.call.controls.actions.DefaultOnCallActionHandler
import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.core.call.state.LeaveCall
import io.getstream.video.android.core.pip.PictureInPictureConfiguration

/**
 * This tutorial demonstrates how to implement a video call screen with supporting PIP mode
 * by using higher-level APIs, such as [CallContent].
 *
 * You can customize [CallContent] and build your own call screen to your taste.
 *
 * You will be able to build your call screen following the steps below.
 */
class MainActivity3 : ComponentActivity() {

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

            // step4 - apply VideoTheme
            VideoTheme {
                // CallContent doesn't apply its modifier to the whole screen, so the parent Box
                // keeps the call UI clear of the system bars and display cutouts.
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxSize()
                        .background(VideoTheme.colors.backgroundCoreApp)
                        .safeDrawingPadding(),
                ) {
                    val error = joinError
                    if (error != null) {
                        Text(
                            modifier = Modifier.padding(30.dp),
                            text = "Couldn't join the call: $error",
                            color = VideoTheme.colors.textPrimary,
                            textAlign = TextAlign.Center,
                        )
                    } else {
                        // step5 - render videos
                        CallContent(
                            modifier = Modifier.fillMaxSize(),
                            call = call,
                            pictureInPictureConfiguration = PictureInPictureConfiguration(
                                enable = true,
                            ),
                            onBackPressed = {
                                call.leave()
                                finish()
                            },
                            onCallAction = { callAction ->
                                // The default handler ignores LeaveCall, so leave the call here and
                                // let it handle camera, microphone, speaker and flip actions.
                                if (callAction is LeaveCall) {
                                    call.leave()
                                    finish()
                                } else {
                                    DefaultOnCallActionHandler.onCallAction(call, callAction)
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}
