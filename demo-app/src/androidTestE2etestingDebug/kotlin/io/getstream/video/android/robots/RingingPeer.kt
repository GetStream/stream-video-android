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

package io.getstream.video.android.robots

import io.getstream.video.android.util.config.AppConfig
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A remote ringing peer driven through the Stream Video REST API.
 *
 * Ringing only needs the coordinator: ring, accept, reject and end are plain REST calls, so the
 * remote side of a ringing test needs no second device, browser, or video buddy. Tokens come from
 * the token service the demo app logs in with, for the environment the app under test uses, so
 * the peer and the device user always belong to the same app.
 *
 * The peer never joins the SFU. A call accepted by the peer counts as accepted for the ringing
 * state machine, but the device user is the only participant in the media session.
 */
public class RingingPeer private constructor(
    public val userId: String,
    private val apiKey: String,
    private val token: String,
) {

    public companion object {
        public const val CALL_TYPE: String = "default"
        public const val REJECT_REASON_DECLINE: String = "decline"
        public const val REJECT_REASON_CANCEL: String = "cancel"

        /** Poll interval for conditions that read the backend, which rate limits per user. */
        public const val BACKEND_POLL_INTERVAL_MS: Long = 2_000L

        private const val TOKEN_URL = "https://pronto.getstream.io/api/auth/create-token"
        private const val API_URL = "https://video.stream-io-api.com/video"
        private const val WS_URL = "wss://video.stream-io-api.com/video/connect"
        private const val TOKEN_EXPIRY_SECONDS = 3600
        private const val CONNECT_TIMEOUT_SECONDS = 20L
        private val jsonMediaType = "application/json".toMediaType()
        private val http: OkHttpClient = OkHttpClient.Builder()
            .callTimeout(30, TimeUnit.SECONDS)
            .build()

        /**
         * Creates a backend user with a unique id. The coordinator only creates a user on its
         * first socket connection, so the peer connects once before it is returned.
         */
        public fun create(prefix: String = "e2e_peer"): RingingPeer {
            val suffix = UUID.randomUUID().toString().replace("-", "").take(10)
            return forUser("${prefix}_$suffix").also { it.connectOnce() }
        }

        /** Acts as an existing user, for example the user logged in on the device. */
        public fun forUser(userId: String): RingingPeer {
            val environment = AppConfig.currentEnvironment.value?.env ?: "demo"
            val url = "$TOKEN_URL?environment=$environment&user_id=$userId&exp=$TOKEN_EXPIRY_SECONDS"
            val auth = execute(Request.Builder().url(url).get().build())
            return RingingPeer(
                userId = auth.getString("userId"),
                apiKey = auth.getString("apiKey"),
                token = auth.getString("token"),
            )
        }

        private fun execute(request: Request): JSONObject {
            http.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                check(response.isSuccessful) {
                    "${request.method} ${request.url.encodedPath} failed with ${response.code}: $body"
                }
                return if (body.isBlank()) JSONObject() else JSONObject(body)
            }
        }
    }

    /**
     * Creates the call if needed and, with [ring], rings every member except this peer.
     *
     * @param memberIds the other members; this peer is always added, and is the creator when
     * the call does not exist yet.
     * @param ringTimeoutMs overrides the ring timeouts of the call (auto cancel, incoming and
     * missed), so timeout tests do not wait for the app defaults.
     */
    public fun getOrCreateCall(
        callId: String,
        memberIds: List<String>,
        ring: Boolean,
        ringTimeoutMs: Long? = null,
    ): JSONObject {
        val members = JSONArray()
        (listOf(userId) + memberIds).distinct().forEach {
            members.put(JSONObject().put("user_id", it))
        }
        val data = JSONObject().put("members", members)
        if (ringTimeoutMs != null) {
            val ringSettings = JSONObject()
                .put("auto_cancel_timeout_ms", ringTimeoutMs)
                .put("incoming_call_timeout_ms", ringTimeoutMs)
                .put("missed_call_timeout_ms", ringTimeoutMs)
            data.put("settings_override", JSONObject().put("ring", ringSettings))
        }
        return post("call/$CALL_TYPE/$callId", JSONObject().put("ring", ring).put("data", data))
    }

    /** Rings [memberIds] from this peer, creating the call first if needed. */
    public fun ring(
        callId: String,
        memberIds: List<String>,
        ringTimeoutMs: Long? = null,
    ): JSONObject =
        getOrCreateCall(callId, memberIds, ring = true, ringTimeoutMs = ringTimeoutMs)

    public fun accept(callId: String): JSONObject = post("call/$CALL_TYPE/$callId/accept")

    public fun reject(callId: String, reason: String = REJECT_REASON_DECLINE): JSONObject =
        post("call/$CALL_TYPE/$callId/reject", JSONObject().put("reason", reason))

    /** Cancels a ring this peer started. A caller cancels its ring by rejecting its own call. */
    public fun cancel(callId: String): JSONObject = reject(callId, REJECT_REASON_CANCEL)

    /** Ends the call for everyone. */
    public fun endCall(callId: String): JSONObject = post("call/$CALL_TYPE/$callId/mark_ended")

    /** Ends the call and ignores failures, so a test cannot leak a ring into the next one. */
    public fun endCallQuietly(callId: String) {
        runCatching { endCall(callId) }
    }

    public fun getCall(callId: String): JSONObject = get(
        "call/$CALL_TYPE/$callId",
    ).getJSONObject("call")

    public fun rejectedBy(callId: String): Set<String> = sessionKeys(callId, "rejected_by")

    public fun acceptedBy(callId: String): Set<String> = sessionKeys(callId, "accepted_by")

    /** Users currently in the media session of the call. */
    public fun participants(callId: String): Set<String> {
        val participants = getCall(callId).optJSONObject("session")?.optJSONArray("participants")
            ?: return emptySet()
        return (0 until participants.length())
            .map { participants.getJSONObject(it).getJSONObject("user").getString("id") }
            .toSet()
    }

    /**
     * Whether the current session has ended. The backend ends a session a while after its last
     * participant leaves, and from then on reports the call without a session.
     */
    public fun isSessionEnded(callId: String): Boolean {
        val session = getCall(callId).optJSONObject("session") ?: return true
        return !session.isNull("ended_at")
    }

    public fun currentSessionId(callId: String): String = getCall(
        callId,
    ).optString("current_session_id")

    private fun sessionKeys(callId: String, field: String): Set<String> {
        val map = getCall(callId).optJSONObject("session")?.optJSONObject(field) ?: return emptySet()
        return map.keys().asSequence().toSet()
    }

    private fun get(path: String): JSONObject = execute(request(path).get().build())

    private fun post(path: String, body: JSONObject = JSONObject()): JSONObject =
        execute(request(path).post(body.toString().toRequestBody(jsonMediaType)).build())

    private fun request(path: String): Request.Builder = Request.Builder()
        .url("$API_URL/$path?api_key=$apiKey")
        .header("Authorization", token)
        .header("stream-auth-type", "jwt")

    private fun connectOnce() {
        val connected = CountDownLatch(1)
        var outcome = "timed out"
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val userDetails = JSONObject().put("id", userId).put("name", userId)
                webSocket.send(
                    JSONObject().put("token", token).put("user_details", userDetails).toString(),
                )
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val type = JSONObject(text).optString("type")
                if (type == "connection.ok" || type == "connection.error") {
                    outcome = type
                    connected.countDown()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                outcome = "failed: ${t.message}"
                connected.countDown()
            }
        }
        val socket = http.newWebSocket(
            Request.Builder()
                .url(
                    "$WS_URL?api_key=$apiKey&stream-auth-type=jwt&X-Stream-Client=stream-video-android-e2e",
                )
                .build(),
            listener,
        )
        try {
            connected.await(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } finally {
            socket.close(1000, null)
        }
        check(outcome == "connection.ok") { "Could not create the peer user $userId: $outcome" }
    }
}
