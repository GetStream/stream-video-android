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

package io.getstream.video.android.glmemory

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.Button
import androidx.compose.material.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.getstream.video.android.core.GEO
import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.core.StreamVideoBuilder
import io.getstream.video.android.model.StreamCallId
import io.getstream.video.android.model.User
import io.getstream.video.android.ui.common.StreamCallActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * One button that opens the SDK call screen and returns here when the call ends.
 *
 * The client uses StreamVideoBuilder defaults: calls are not kept after leave, and there is no
 * noise-cancellation processor. [ProbeCallActivity] keeps [StreamCallActivityConfiguration] at its
 * default, so the call screen finishes when the call ends.
 */
class HomeActivity : ComponentActivity() {

    private companion object {
        const val USER_ID = "gl-memory-probe"
        const val CALL_ID = "glmemory"
        const val TOKEN_EXPIRY_SECONDS = 7 * 24 * 60 * 60
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            var status by remember { mutableStateOf("Signing in") }
            var ready by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                if (StreamVideo.instanceOrNull() != null) {
                    status = "Ready"
                    ready = true
                    return@LaunchedEffect
                }
                runCatching { signIn() }
                    .onSuccess {
                        status = "Ready"
                        ready = true
                    }
                    .onFailure { error ->
                        status = error.message ?: "Sign-in failed"
                    }
            }
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(text = status, fontSize = 22.sp)
                Button(
                    enabled = ready,
                    onClick = { startCall() },
                    modifier = Modifier.padding(top = 24.dp),
                ) {
                    Text(text = "Join call")
                }
            }
        }
    }

    private fun startCall() {
        startActivity(
            StreamCallActivity.callIntent(
                context = this,
                cid = StreamCallId(type = "default", id = CALL_ID),
                clazz = ProbeCallActivity::class.java,
            ),
        )
    }

    private suspend fun signIn() {
        val json = withContext(Dispatchers.IO) {
            val url = URL(
                "https://pronto.getstream.io/api/auth/create-token" +
                    "?environment=demo&user_id=$USER_ID&exp=$TOKEN_EXPIRY_SECONDS",
            )
            val connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 20_000
                readTimeout = 20_000
            }
            try {
                JSONObject(connection.inputStream.bufferedReader().readText())
            } finally {
                connection.disconnect()
            }
        }
        StreamVideoBuilder(
            context = applicationContext,
            apiKey = json.getString("apiKey"),
            geo = GEO.GlobalEdgeNetwork,
            user = User(id = json.getString("userId"), name = "GL probe"),
            token = json.getString("token"),
        ).build()
    }
}
