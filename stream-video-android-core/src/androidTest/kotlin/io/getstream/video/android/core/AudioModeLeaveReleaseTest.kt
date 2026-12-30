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

package io.getstream.video.android.core

import android.Manifest
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.getSystemService
import androidx.test.rule.GrantPermissionRule
import com.google.common.truth.Truth.assertThat
import io.getstream.video.android.core.call.RtcSession
import io.getstream.video.android.core.call.components.CallConnectivityMonitor
import io.getstream.video.android.core.call.components.CallIceConnectionMonitor
import io.getstream.video.android.core.call.components.CallLifecycleManager
import io.getstream.video.android.core.call.components.CallMediaManager
import io.getstream.video.android.core.call.components.CallReconnector
import io.getstream.video.android.core.call.components.CallSessionManager
import io.getstream.video.android.core.call.components.CallStatsReporter
import io.getstream.video.android.core.call.components.ClientCallRegistry
import io.getstream.video.android.core.call.components.MediaManagerFactory
import io.getstream.video.android.core.call.components.SessionMonitor
import io.getstream.video.android.core.notifications.internal.service.CallServiceConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Verifies on a real Android audio stack that [CallLifecycleManager.leave] releases
 * [AudioManager.MODE_IN_COMMUNICATION] immediately when leave starts instead of waiting for
 * [RtcSession.sendCallStats] / [RtcSession.sendLeaveEvent], and that leaving an inactive call
 * does not steal communication audio mode from a newer active call.
 */
class AudioModeLeaveReleaseTest : IntegrationTestBase(connectCoordinatorWS = false) {

    companion object {
        private const val TEST_CALL_TYPE = "audio_leave_release_test"
        private const val STATS_BLOCK_DURATION_MS = 3_000L
        private const val AUDIO_MODE_TIMEOUT_MS = 5_000L
        private const val EARLY_RELEASE_BUDGET_MS = 1_500L
    }

    @get:Rule
    val runtimePermissionRule: GrantPermissionRule =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            GrantPermissionRule.grant(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)
        }

    private lateinit var audioManager: AudioManager

    @Before
    fun setUpAudio() {
        audioManager = checkNotNull(context.getSystemService<AudioManager>())
        clientImpl.callServiceConfigRegistry.register(
            TEST_CALL_TYPE,
            CallServiceConfig(
                runCallServiceInForeground = false,
                audioUsage = AudioAttributes.USAGE_VOICE_COMMUNICATION,
                enableTelecom = false,
            ),
        )
        clientImpl.state.removeActiveCall()
        audioManager.mode = AudioManager.MODE_NORMAL
    }

    @After
    fun tearDownAudio() {
        clientImpl.state.removeActiveCall()
        audioManager.mode = AudioManager.MODE_NORMAL
    }

    @Test
    fun leaveReleasesCommunicationAudioModeBeforeBlockedSendCallStatsCompletes() = runBlocking {
        val statsRequestArrived = CompletableDeferred<Unit>()
        val statsUnblock = CountDownLatch(1)
        val server = ServerSocket(0)
        val serverThread = thread(name = "blocking-stats-server", isDaemon = true) {
            try {
                server.accept().use { socket ->
                    statsRequestArrived.complete(Unit)
                    // Hold the socket open to simulate an offline / stalling sendCallStats() call.
                    statsUnblock.await(STATS_BLOCK_DURATION_MS, TimeUnit.MILLISECONDS)
                    socket.getOutputStream().write(
                        "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            .toByteArray(),
                    )
                    socket.getOutputStream().flush()
                }
            } catch (_: Exception) {
                // Socket closed during teardown.
            }
        }

        val callId = UUID.randomUUID().toString()
        val call = client.call(TEST_CALL_TYPE, callId)
        try {
            // Activate real AudioSwitchController / AudioSwitch so AudioManager enters
            // MODE_IN_COMMUNICATION.
            call.speaker.setSpeakerPhone(true)
            waitForAudioMode(AudioManager.MODE_IN_COMMUNICATION, AUDIO_MODE_TIMEOUT_MS)

            val sessionManager = CallSessionManager()
            val baseUrl = "http://127.0.0.1:${server.localPort}"
            val session = RtcSession(
                client = client,
                powerManager = null,
                call = call,
                sessionManager = sessionManager,
                sessionId = sessionManager.sessionId,
                apiKey = apiKey,
                lifecycle = clientImpl.coordinatorConnectionModule.lifecycle,
                sfuUrl = baseUrl,
                sfuWsUrl = "ws://127.0.0.1:${server.localPort}",
                sfuToken = "test-token",
                sfuName = "test-sfu",
                remoteIceServers = emptyList(),
                sfuAnalytics = call.callAnalytics.sfuAnalytics,
            )
            markSfuJoined(session)
            sessionManager.setActiveSession(session)
            clientImpl.state.setActiveCall(call)

            val lifecycle = buildLifecycleManager(call, callId, sessionManager)

            val leaveStartMs = SystemClock.elapsedRealtime()
            lifecycle.leave("user")

            // Confirm sendCallStats() actually reached the blocked HTTP server.
            withTimeout(AUDIO_MODE_TIMEOUT_MS) { statsRequestArrived.await() }

            // AudioManager must already be back in MODE_NORMAL well before the 3s stats block ends.
            waitForAudioMode(AudioManager.MODE_NORMAL, EARLY_RELEASE_BUDGET_MS)
            val elapsedMs = SystemClock.elapsedRealtime() - leaveStartMs
            assertThat(elapsedMs).isLessThan(STATS_BLOCK_DURATION_MS)
            assertThat(statsUnblock.count).isEqualTo(1L)
        } finally {
            statsUnblock.countDown()
            server.close()
            serverThread.join(1_000L)
            call.cleanup()
        }
    }

    @Test
    fun leavingInactiveCallDoesNotStealCommunicationAudioModeFromActiveCall() = runBlocking {
        val callA = client.call(TEST_CALL_TYPE, UUID.randomUUID().toString())
        val callB = client.call(TEST_CALL_TYPE, UUID.randomUUID().toString())
        try {
            clientImpl.state.setActiveCall(callA)
            callA.speaker.setSpeakerPhone(true)
            waitForAudioMode(AudioManager.MODE_IN_COMMUNICATION, AUDIO_MODE_TIMEOUT_MS)

            // Call B becomes the active call while Call A has not left yet.
            clientImpl.state.setActiveCall(callB)

            // Leaving Call A must not reset AudioManager mode while Call B is active.
            callA.leave()
            delay(500L)
            assertThat(audioManager.mode).isEqualTo(AudioManager.MODE_IN_COMMUNICATION)
        } finally {
            callA.cleanup()
            callB.cleanup()
        }
    }

    @Test
    fun deferredCleanupOfPreviousCallDoesNotStealAudioModeFromNewerActiveCall() = runBlocking {
        val statsRequestArrived = CompletableDeferred<Unit>()
        val statsUnblock = CountDownLatch(1)
        val server = ServerSocket(0)
        val serverThread = thread(name = "blocking-stats-server-2", isDaemon = true) {
            try {
                server.accept().use { socket ->
                    statsRequestArrived.complete(Unit)
                    statsUnblock.await(STATS_BLOCK_DURATION_MS, TimeUnit.MILLISECONDS)
                    socket.getOutputStream().write(
                        "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            .toByteArray(),
                    )
                    socket.getOutputStream().flush()
                }
            } catch (_: Exception) {
                // Socket closed during teardown.
            }
        }

        val callAId = UUID.randomUUID().toString()
        val callA = client.call(TEST_CALL_TYPE, callAId)
        val callB = client.call(TEST_CALL_TYPE, UUID.randomUUID().toString())
        try {
            clientImpl.state.setActiveCall(callA)
            callA.speaker.setSpeakerPhone(true)
            waitForAudioMode(AudioManager.MODE_IN_COMMUNICATION, AUDIO_MODE_TIMEOUT_MS)

            val sessionManagerA = CallSessionManager()
            val baseUrl = "http://127.0.0.1:${server.localPort}"
            val sessionA = RtcSession(
                client = client,
                powerManager = null,
                call = callA,
                sessionManager = sessionManagerA,
                sessionId = sessionManagerA.sessionId,
                apiKey = apiKey,
                lifecycle = clientImpl.coordinatorConnectionModule.lifecycle,
                sfuUrl = baseUrl,
                sfuWsUrl = "ws://127.0.0.1:${server.localPort}",
                sfuToken = "test-token",
                sfuName = "test-sfu",
                remoteIceServers = emptyList(),
                sfuAnalytics = callA.callAnalytics.sfuAnalytics,
            )
            markSfuJoined(sessionA)
            sessionManagerA.setActiveSession(sessionA)

            val lifecycleA = buildLifecycleManager(callA, callAId, sessionManagerA)
            lifecycleA.leave("user")

            // Call A releases MODE_IN_COMMUNICATION immediately while sendCallStats() blocks.
            withTimeout(AUDIO_MODE_TIMEOUT_MS) { statsRequestArrived.await() }
            waitForAudioMode(AudioManager.MODE_NORMAL, EARLY_RELEASE_BUDGET_MS)

            // Call B joins before Call A's deferred cleanup completes.
            clientImpl.state.setActiveCall(callB)
            callB.speaker.setSpeakerPhone(true)
            waitForAudioMode(AudioManager.MODE_IN_COMMUNICATION, AUDIO_MODE_TIMEOUT_MS)

            // Unblock Call A's sendCallStats() so Call A's deferred cleanup finishes now.
            statsUnblock.countDown()
            delay(500L)

            // Call B must still hold MODE_IN_COMMUNICATION.
            assertThat(audioManager.mode).isEqualTo(AudioManager.MODE_IN_COMMUNICATION)

            // When Call B leaves, audio mode returns to MODE_NORMAL.
            callB.leave()
            waitForAudioMode(AudioManager.MODE_NORMAL, EARLY_RELEASE_BUDGET_MS)
        } finally {
            statsUnblock.countDown()
            server.close()
            serverThread.join(1_000L)
            callA.cleanup()
            callB.cleanup()
        }
    }

    private fun buildLifecycleManager(
        call: Call,
        callId: String,
        sessionManager: CallSessionManager,
    ): CallLifecycleManager {
        val callMedia = CallMediaManager(
            type = TEST_CALL_TYPE,
            id = callId,
            clientImpl = clientImpl,
            scope = call.scope,
            state = call.state,
            sessionManager = sessionManager,
            eglBase = { call.eglBase },
            mediaManagerFactory = MediaManagerFactory { _ -> call.mediaManager },
        )
        val iceMonitor = CallIceConnectionMonitor(
            type = TEST_CALL_TYPE,
            id = callId,
            scope = call.scope,
            sessionManager = sessionManager,
        )
        val statsReporter = CallStatsReporter(
            type = TEST_CALL_TYPE,
            id = callId,
            scope = call.scope,
            sessionManager = sessionManager,
            state = call.state,
        )
        val registry = object : ClientCallRegistry {
            override fun markRinging() = Unit
            override fun registerOutgoingRing() = Unit
            override fun markActive() = clientImpl.state.setActiveCall(call)
            override fun markAccepted() = Unit
            override fun detach() {
                clientImpl.state.removeActiveCall(call)
            }
            override fun isSameCall(other: Call): Boolean = other === call
        }
        lateinit var sessionMonitor: SessionMonitor
        lateinit var connectivityMonitor: CallConnectivityMonitor
        val lifecycle = CallLifecycleManager(
            clientImpl = clientImpl,
            sessionManager = sessionManager,
            scopeProvider = call.scopeProvider,
            callRegistry = registry,
            shutDownJobs = {},
            state = call.state,
            callAnalytics = call.callAnalytics,
            statsReporter = statsReporter,
            media = callMedia,
            iceMonitor = iceMonitor,
            sessionMonitor = { sessionMonitor },
            connectivityMonitor = { connectivityMonitor },
            type = TEST_CALL_TYPE,
            id = callId,
        )
        val reconnector = CallReconnector(
            clientImpl = clientImpl,
            sessionManager = sessionManager,
            sessionFactory = { _, _, _, _, _, _, _ -> error("not used") },
            lifecycle = lifecycle,
            apiClient = errorOrUnusedApiClient(call),
            state = call.state,
            callAnalytics = call.callAnalytics,
            sessionMonitor = { sessionMonitor },
            type = TEST_CALL_TYPE,
            id = callId,
        )
        connectivityMonitor = CallConnectivityMonitor(
            type = TEST_CALL_TYPE,
            id = callId,
            clientImpl = clientImpl,
            scope = call.scope,
            state = call.state,
            reconnector = reconnector,
            lifecycle = lifecycle,
            reconnectDeadlineMillis = { 10_000 },
        )
        sessionMonitor = SessionMonitor(
            type = TEST_CALL_TYPE,
            id = callId,
            scope = call.scope,
            state = call.state,
            sessionManager = sessionManager,
            statsReporter = statsReporter,
            iceMonitor = iceMonitor,
            connectivityMonitor = connectivityMonitor,
            callAnalytics = call.callAnalytics,
        )
        return lifecycle
    }

    private fun errorOrUnusedApiClient(call: Call): io.getstream.video.android.core.call.components.CallApiClient {
        val field = Call::class.java.getDeclaredField("apiClient")
        field.isAccessible = true
        return field.get(call) as io.getstream.video.android.core.call.components.CallApiClient
    }

    /**
     * Marks a test-constructed [RtcSession] as having completed SFU join acceptance so
     * [RtcSession.sendCallStats] exercises the outbound HTTP request instead of returning early.
     */
    private fun markSfuJoined(session: RtcSession) {
        val field = RtcSession::class.java.getDeclaredField("hasJoinedSfu")
        field.isAccessible = true
        (field.get(session) as AtomicBoolean).set(true)
    }

    private suspend fun waitForAudioMode(expectedMode: Int, timeoutMs: Long) {
        withTimeout(timeoutMs) {
            while (audioManager.mode != expectedMode) {
                delay(25L)
            }
        }
        assertThat(audioManager.mode).isEqualTo(expectedMode)
    }
}
