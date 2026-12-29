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

package io.getstream.video.android.tutorial.ringing

import android.app.Application
import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import io.getstream.android.push.firebase.FirebasePushDeviceGenerator
import io.getstream.video.android.core.GEO
import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.core.StreamVideoBuilder
import io.getstream.video.android.core.notifications.NotificationConfig
import io.getstream.video.android.model.User
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class RingingApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // Initialize firebase first.
        // Ensure that you have the correct service account credentials updated in the Stream Dashboard.
        FirebaseApp.initializeApp(this)
    }

    companion object {

        private const val TOKEN_URL = "https://pronto.getstream.io/api/auth/create-token"

        var currentUser: TutorialUser? = null

        val caller get() = currentUser ?: error("#caller; user not logged in")

        val callees get() = currentUser?.let { loggedInUser ->
            TutorialUser.builtIn.filter { it.id != loggedInUser.id }
        } ?: error("#callees; user not logged in")

        suspend fun login(context: Context, user: TutorialUser) {
            if (!StreamVideo.isInstalled) {
                val (apiKey, token) = fetchCredentials(user.id)
                // Initialize StreamVideo. For a production app we recommend adding
                // the client to your Application class or di module.
                StreamVideoBuilder(
                    context = context.applicationContext,
                    apiKey = apiKey,
                    geo = GEO.GlobalEdgeNetwork,
                    user = user.delegate,
                    token = token,
                    notificationConfig = NotificationConfig(
                        // Make the notification low priority if the app is in foreground, so its not visible as a popup, since we want to handle
                        // the incoming call in full screen when app is running.
                        hideRingingNotificationInForeground = true,
                        // Make sure that the provider name is equal to the "Name" of the configuration in Stream Dashboard.
                        pushDeviceGenerators = listOf(
                            FirebasePushDeviceGenerator(
                                context = context,
                                providerName = "firebase",
                            ),
                        ),
                        notificationHandler = CustomNotificationHandler(
                            context.applicationContext as Application,
                        ),
                    ),
                ).build()
                currentUser = user
            }
        }

        // Credentials come from Stream's demo token generator; use your own backend in production.
        private suspend fun fetchCredentials(userId: String): Pair<String, String> =
            withContext(Dispatchers.IO) {
                val url = URL("$TOKEN_URL?environment=demo&user_id=$userId")
                val connection = url.openConnection() as HttpURLConnection
                try {
                    val body = connection.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(body)
                    json.getString("apiKey") to json.getString("token")
                } finally {
                    connection.disconnect()
                }
            }

        suspend fun logout() {
            if (StreamVideo.isInstalled) {
                with(StreamVideo.instance()) {
                    // Delete the device the SDK registered, so this user gets no more calls on this phone.
                    val device = try {
                        getDevice().firstOrNull()
                    } catch (e: IOException) {
                        Log.e("RingingApp", "Failed to read the push device", e)
                        null
                    }
                    device?.let { deleteDevice(it) }
                    logOut()
                }

                StreamVideo.removeClient()
                currentUser = null
            }
        }
    }
}

data class TutorialUser(
    val delegate: User,
    val checked: Boolean = false,
) {
    val id: String get() = delegate.id
    val name: String? get() = delegate.name
    val image: String? get() = delegate.image

    companion object {
        val builtIn = listOf(
            TutorialUser(
                User(
                    id = "android-tutorial-1",
                    name = "User 1",
                ),
            ),
            TutorialUser(
                User(
                    id = "android-tutorial-2",
                    name = "User 2",
                ),
            ),
            TutorialUser(
                User(
                    id = "android-tutorial-3",
                    name = "User 3",
                ),
            ),
        )
    }
}
