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

package io.getstream.video.android.core.call.components

import com.google.common.truth.Truth.assertThat
import io.getstream.android.video.api.generated.models.GetCallResponse
import io.getstream.android.video.api.generated.models.GetOrCreateCallResponse
import io.getstream.android.video.api.generated.models.GoLiveResponse
import io.getstream.android.video.api.generated.models.JoinCallResponse
import io.getstream.android.video.api.generated.models.MemberRequest
import io.getstream.android.video.api.generated.models.RingCallRequest
import io.getstream.android.video.api.generated.models.RingCallResponse
import io.getstream.android.video.api.generated.models.StartHLSBroadcastingResponse
import io.getstream.android.video.api.generated.models.StopLiveResponse
import io.getstream.android.video.api.generated.models.UpdateCallResponse
import io.getstream.result.Result
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.analytics.call.observer.model.JoinAnalyticsModel
import io.getstream.video.android.core.analytics.call.observer.model.JoinReason
import io.getstream.video.android.core.model.RejectReason
import io.getstream.video.android.core.model.SortField
import io.getstream.video.android.core.recording.RecordingType
import io.mockk.MockKMatcherScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/**
 * Unit tests for [CallApiClient], the stateless façade over the coordinator (REST)
 * endpoints. Every method must delegate to [StreamVideoClient] and, where relevant,
 * update [CallState] from the response.
 */
class CallApiClientTest {

    private val testDispatcher = StandardTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    private lateinit var clientImpl: StreamVideoClient
    private lateinit var state: CallState
    private lateinit var callRegistry: ClientCallRegistry
    private lateinit var sessionManager: CallSessionManager
    private lateinit var apiClient: CallApiClient

    @Before
    fun setup() {
        clientImpl = mockk(relaxed = true)
        state = mockk(relaxed = true)
        callRegistry = mockk(relaxed = true)
        sessionManager = CallSessionManager()

        // Response-processing endpoints return Success so the onSuccess/state-update
        // branches are exercised.
        coEvery {
            clientImpl.getCall(any(), any())
        } returns Result.Success(mockk<GetCallResponse>(relaxed = true))
        coEvery {
            clientImpl.getOrCreateCall(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns Result.Success(mockk<GetOrCreateCallResponse>(relaxed = true))
        coEvery {
            clientImpl.getOrCreateCallFullMembers(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns Result.Success(mockk<GetOrCreateCallResponse>(relaxed = true))
        coEvery {
            clientImpl.updateCall(any(), any(), any())
        } returns Result.Success(mockk<UpdateCallResponse>(relaxed = true))
        coEvery {
            clientImpl.goLive(any(), any(), any(), any(), any())
        } returns Result.Success(mockk<GoLiveResponse>(relaxed = true))
        coEvery {
            clientImpl.stopLive(any(), any())
        } returns Result.Success(mockk<StopLiveResponse>(relaxed = true))
        coEvery {
            clientImpl.startBroadcasting(any(), any())
        } returns Result.Success(mockk<StartHLSBroadcastingResponse>(relaxed = true))

        apiClient = CallApiClient(
            type = "default",
            id = "call-id",
            state = state,
            clientImpl = clientImpl,
            scope = testScope,
            callSessionId = { "session-id" },
            callRegistry = callRegistry,
            callAnalytics = mockk(relaxed = true),
            sessionManager = sessionManager,
        )
    }

    @Test
    fun `get delegates and updates state`() = runTest(testDispatcher) {
        val result = apiClient.get()

        assertThat(result).isInstanceOf(Result.Success::class.java)
        coVerify { clientImpl.getCall("default", "call-id") }
        verify { state.updateFromResponse(any<GetCallResponse>()) }
    }

    @Test
    fun `create without members uses getOrCreateCall`() = runTest(testDispatcher) {
        apiClient.create(memberIds = listOf("u1"), ring = false, notify = false)

        coVerify {
            clientImpl.getOrCreateCall(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        verify { state.updateFromResponse(any<GetOrCreateCallResponse>()) }
    }

    @Test
    fun `create with members uses full-members endpoint`() = runTest(testDispatcher) {
        apiClient.create(members = listOf(MemberRequest(userId = "u1")))

        coVerify {
            clientImpl.getOrCreateCallFullMembers(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `create with ring registers an outgoing ringing call`() = runTest(testDispatcher) {
        apiClient.create(ring = true)

        coVerifyOrder {
            callRegistry.markRinging()
            state.updateFromResponse(any<GetOrCreateCallResponse>())
            callRegistry.registerOutgoingRing()
            callRegistry.awaitOutgoingTelecomRegistration()
        }
    }

    @Test
    fun `create without ring does not register or await outgoing Telecom`() = runTest(
        testDispatcher,
    ) {
        apiClient.create(ring = false)

        verify(exactly = 0) { callRegistry.registerOutgoingRing() }
        coVerify(exactly = 0) { callRegistry.awaitOutgoingTelecomRegistration() }
    }

    @Test
    fun `create with ring skips outgoing registration after leave has started`() =
        runTest(testDispatcher) {
            var leaveStarted = false
            apiClient = CallApiClient(
                type = "default",
                id = "call-id",
                state = state,
                clientImpl = clientImpl,
                scope = testScope,
                callSessionId = { "session-id" },
                callRegistry = callRegistry,
                callAnalytics = mockk(relaxed = true),
                sessionManager = sessionManager,
                hasLeaveStarted = { leaveStarted },
            )
            coEvery {
                clientImpl.getOrCreateCall(
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                )
            } coAnswers {
                leaveStarted = true
                Result.Success(mockk<GetOrCreateCallResponse>(relaxed = true))
            }

            apiClient.create(ring = true)

            verify(exactly = 0) { callRegistry.markRinging() }
            verify(exactly = 0) { state.updateFromResponse(any<GetOrCreateCallResponse>()) }
            verify(exactly = 0) { callRegistry.registerOutgoingRing() }
            coVerify(exactly = 0) { callRegistry.awaitOutgoingTelecomRegistration() }
        }

    @Test
    fun `create with ring skips state and registration when leave wins the leave lock`() =
        runTest(testDispatcher) {
            val leaveLock = Any()
            var leaveStarted = false
            val leaveHoldingLock = CountDownLatch(1)
            val createWaitingForLock = CountDownLatch(1)
            apiClient = CallApiClient(
                type = "default",
                id = "call-id",
                state = state,
                clientImpl = clientImpl,
                scope = testScope,
                callSessionId = { "session-id" },
                callRegistry = callRegistry,
                callAnalytics = mockk(relaxed = true),
                sessionManager = sessionManager,
                hasLeaveStarted = { leaveStarted },
                withLeaveLock = { block ->
                    createWaitingForLock.countDown()
                    synchronized(leaveLock, block)
                },
            )
            val leaveThread = thread {
                synchronized(leaveLock) {
                    leaveHoldingLock.countDown()
                    createWaitingForLock.await()
                    leaveStarted = true
                }
            }
            leaveHoldingLock.await()

            apiClient.create(ring = true)
            leaveThread.join()

            verify(exactly = 0) { callRegistry.markRinging() }
            verify(exactly = 0) { state.updateFromResponse(any<GetOrCreateCallResponse>()) }
            verify(exactly = 0) { callRegistry.registerOutgoingRing() }
            coVerify(exactly = 0) { callRegistry.awaitOutgoingTelecomRegistration() }
        }

    @Test
    fun `create with ring skips outgoing registration when updateFromResponse leaves`() =
        runTest(testDispatcher) {
            var leaveStarted = false
            apiClient = CallApiClient(
                type = "default",
                id = "call-id",
                state = state,
                clientImpl = clientImpl,
                scope = testScope,
                callSessionId = { "session-id" },
                callRegistry = callRegistry,
                callAnalytics = mockk(relaxed = true),
                sessionManager = sessionManager,
                hasLeaveStarted = { leaveStarted },
            )
            every { state.updateFromResponse(any<GetOrCreateCallResponse>()) } answers {
                leaveStarted = true
            }

            apiClient.create(ring = true)

            verify(exactly = 1) { callRegistry.markRinging() }
            verify(exactly = 1) { state.updateFromResponse(any<GetOrCreateCallResponse>()) }
            verify(exactly = 0) { callRegistry.registerOutgoingRing() }
            coVerify(exactly = 0) { callRegistry.awaitOutgoingTelecomRegistration() }
        }

    @Test
    fun `create with ring failure does not register or await outgoing Telecom`() =
        runTest(testDispatcher) {
            coEvery {
                clientImpl.getOrCreateCall(
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                )
            } returns Result.Failure(io.getstream.result.Error.GenericError("failed"))

            apiClient.create(ring = true)

            verify(exactly = 0) { callRegistry.registerOutgoingRing() }
            coVerify(exactly = 0) { callRegistry.awaitOutgoingTelecomRegistration() }
        }

    @Test
    fun `update delegates and refreshes state`() = runTest(testDispatcher) {
        apiClient.update(custom = mapOf("k" to "v"))

        coVerify { clientImpl.updateCall(eq("default"), eq("call-id"), any()) }
        verify { state.updateFromResponse(any<UpdateCallResponse>()) }
    }

    @Test
    fun `pin and unpin for everyone delegate`() = runTest(testDispatcher) {
        apiClient.pinForEveryone("s1", "u1")
        apiClient.unpinForEveryone("s1", "u1")

        coVerify { clientImpl.pinForEveryone("default", "call-id", "s1", "u1") }
        coVerify { clientImpl.unpinForEveryone("default", "call-id", "s1", "u1") }
    }

    @Test
    fun `sendReaction delegates`() = runTest(testDispatcher) {
        apiClient.sendReaction(type = "reaction", emoji = ":like:")
        coVerify { clientImpl.sendReaction("default", "call-id", "reaction", ":like:", null) }
    }

    @Test
    fun `queryMembers delegates`() = runTest(testDispatcher) {
        apiClient.queryMembers(
            filter = mapOf("k" to "v"),
            sort = listOf(SortField.Desc("created_at")),
        )
        coVerify {
            clientImpl.queryMembersInternal(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
            )
        }
    }

    @Test
    fun `mute helpers build the correct requests`() = runTest(testDispatcher) {
        apiClient.muteAllUsers()
        apiClient.muteUser("u1")
        apiClient.muteUsers(listOf("u1", "u2"))

        coVerify(exactly = 3) { clientImpl.muteUsers("default", "call-id", any()) }
    }

    @Test
    fun `live helpers delegate and update state`() = runTest(testDispatcher) {
        apiClient.goLive(startRecording = true)
        apiClient.stopLive()

        coVerify { clientImpl.goLive("default", "call-id", any(), any(), any()) }
        coVerify { clientImpl.stopLive("default", "call-id") }
        verify { state.updateFromResponse(any<GoLiveResponse>()) }
        verify { state.updateFromResponse(any<StopLiveResponse>()) }
    }

    @Test
    fun `hls helpers delegate`() = runTest(testDispatcher) {
        apiClient.startHLS()
        apiClient.stopHLS()

        coVerify { clientImpl.startBroadcasting("default", "call-id") }
        coVerify { clientImpl.stopBroadcasting("default", "call-id") }
    }

    @Test
    fun `startHLS returns Unit and still applies the response to the state`() =
        runTest(testDispatcher) {
            val response = mockk<StartHLSBroadcastingResponse>(relaxed = true)
            coEvery { clientImpl.startBroadcasting("default", "call-id") } returns
                Result.Success(response)

            val result = apiClient.startHLS()

            assertThat(result).isEqualTo(Result.Success(Unit))
            verify { state.updateFromResponse(response) }
        }

    @Test
    fun `event and permission helpers delegate`() = runTest(testDispatcher) {
        apiClient.sendCustomEvent(mapOf("k" to "v"))
        apiClient.requestPermissions("send-audio", "send-video")

        coVerify { clientImpl.sendCustomEvent("default", "call-id", any()) }
        coVerify {
            clientImpl.requestPermissions(
                "default",
                "call-id",
                listOf("send-audio", "send-video"),
            )
        }
    }

    @Test
    fun `recording helpers delegate`() = runTest(testDispatcher) {
        apiClient.startRecording(RecordingType.Composite)
        apiClient.stopRecording(RecordingType.Composite)
        apiClient.listRecordings("s1")

        coVerify {
            clientImpl.startRecording("default", "call-id", recordingType = RecordingType.Composite)
        }
        coVerify { clientImpl.stopRecording("default", "call-id", RecordingType.Composite) }
        coVerify { clientImpl.listRecordings("default", "call-id", "s1") }
    }

    @Test
    fun `moderation helpers delegate`() = runTest(testDispatcher) {
        apiClient.blockUser("u1")
        apiClient.kickUser("u2", block = true)
        apiClient.removeMembers(listOf("u3"))
        apiClient.updateMembers(listOf(MemberRequest(userId = "u4")))

        coVerify { clientImpl.blockUser("default", "call-id", "u1") }
        coVerify { clientImpl.kickUser("default", "call-id", "u2", true) }
        coVerify(exactly = 2) { clientImpl.updateMembers("default", "call-id", any()) }
    }

    @Test
    fun `permission grant and revoke delegate`() = runTest(testDispatcher) {
        apiClient.grantPermissions("u1", listOf("send-audio"))
        apiClient.revokePermissions("u1", listOf("send-audio"))

        coVerify(exactly = 2) { clientImpl.updateUserPermissions("default", "call-id", any()) }
    }

    @Test
    fun `ringing helpers delegate`() = runTest(testDispatcher) {
        apiClient.ring()
        apiClient.notify()
        apiClient.accept()
        apiClient.reject(RejectReason.Cancel)

        coVerify { clientImpl.ring("default", "call-id") }
        coVerify { clientImpl.notify("default", "call-id") }
        coVerify { clientImpl.accept("default", "call-id") }
        coVerify { clientImpl.reject("default", "call-id", RejectReason.Cancel) }
    }

    @Test
    fun `ring with an explicit request delegates`() = runTest(testDispatcher) {
        val request = RingCallRequest(video = true)
        apiClient.ring(request)
        coVerify { clientImpl.ring("default", "call-id", request) }
    }

    @Test
    fun `create with members and ring registers an outgoing ringing call`() = runTest(
        testDispatcher,
    ) {
        apiClient.create(members = listOf(MemberRequest(userId = "u1")), ring = true)

        coVerify {
            clientImpl.getOrCreateCallFullMembers(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        verify { callRegistry.registerOutgoingRing() }
    }

    @Test
    fun `accept marks the call accepted on this device`() = runTest(testDispatcher) {
        apiClient.accept()
        verify { state.acceptedOnThisDevice = true }
        verify { callRegistry.markAccepted() }
    }

    @Test
    fun `accept skips state and network after leave has started`() = runTest(testDispatcher) {
        var leaveStarted = true
        apiClient = CallApiClient(
            type = "default",
            id = "call-id",
            state = state,
            clientImpl = clientImpl,
            scope = testScope,
            callSessionId = { "session-id" },
            callRegistry = callRegistry,
            callAnalytics = mockk(relaxed = true),
            sessionManager = sessionManager,
            hasLeaveStarted = { leaveStarted },
        )

        val result = apiClient.accept()

        assertThat(result).isInstanceOf(Result.Failure::class.java)
        verify(exactly = 0) { state.acceptedOnThisDevice = true }
        verify(exactly = 0) { callRegistry.markAccepted() }
        coVerify(exactly = 0) { clientImpl.accept(any(), any(), any()) }
    }

    @Test
    fun `transcription and closed-caption helpers delegate`() = runTest(testDispatcher) {
        apiClient.startTranscription()
        apiClient.stopTranscription()
        apiClient.listTranscription()
        apiClient.startClosedCaptions()
        apiClient.stopClosedCaptions()

        coVerify { clientImpl.startTranscription("default", "call-id") }
        coVerify { clientImpl.stopTranscription("default", "call-id") }
        coVerify { clientImpl.listTranscription("default", "call-id") }
        coVerify { clientImpl.startClosedCaptions("default", "call-id") }
        coVerify { clientImpl.stopClosedCaptions("default", "call-id") }
    }

    @Test
    fun `collectUserFeedback delegates on the call scope`() = runTest(testDispatcher) {
        apiClient.collectUserFeedback(rating = 5, reason = "great")
        advanceUntilIdle()

        coVerify {
            clientImpl.collectFeedback(
                callType = "default",
                id = "call-id",
                sessionId = "session-id",
                rating = 5,
                reason = "great",
                custom = null,
            )
        }
    }

    @Test
    fun `joinRequest delegates to the coordinator client`() = runTest(testDispatcher) {
        coEvery {
            clientImpl.joinCall(
                any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(),
                any(),
            )
        } returns Result.Failure(io.getstream.result.Error.GenericError("boom"))

        val result = apiClient.joinRequest(
            location = "test-location",
            joinAnalyticsModel = JoinAnalyticsModel(0, JoinReason.FirstAttempt),
        )

        assertThat(result).isInstanceOf(Result.Failure::class.java)
        coVerify {
            clientImpl.joinCall(
                any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(),
                any(),
            )
        }
    }

    @Test
    fun `joinRequest reports e2ee from the manager when the caller omits it`() = runTest(
        testDispatcher,
    ) {
        // Rejoin / migrate omit e2ee. The flag still has to come from the attached manager
        // — otherwise an encrypted call is rejected with "the join must request e2ee".
        val encryptedClient = CallApiClient(
            type = "default",
            id = "call-id",
            state = state,
            clientImpl = clientImpl,
            scope = testScope,
            callSessionId = { "session-id" },
            callRegistry = callRegistry,
            callAnalytics = mockk(relaxed = true),
            sessionManager = sessionManager,
            e2eeRequested = { true },
        )
        coEvery {
            clientImpl.joinCall(
                any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(),
                any(),
            )
        } returns Result.Failure(io.getstream.result.Error.GenericError("boom"))

        encryptedClient.joinRequest(
            location = "test-location",
            joinAnalyticsModel = JoinAnalyticsModel(0, JoinReason.FirstAttempt),
        )

        coVerify {
            clientImpl.joinCall(
                type = any(),
                id = any(),
                create = any(),
                members = any(),
                custom = any(),
                settingsOverride = any(),
                startsAt = any(),
                team = any(),
                ring = any(),
                notify = any(),
                location = any(),
                migratingFrom = any(),
                migratingFromList = any(),
                hintHighScaleLivestreamPublisher = any(),
                e2ee = true,
                playbackCapabilities = any(),
                unifiedSessionId = any(),
            )
        }
    }

    @Test
    fun `joinRequest forwards playback capabilities only when the caller passes them`() = runTest(
        testDispatcher,
    ) {
        coEvery {
            clientImpl.joinCall(
                any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(),
                any(),
            )
        } returns Result.Failure(io.getstream.result.Error.GenericError("boom"))

        apiClient.joinRequest(
            location = "test-location",
            joinAnalyticsModel = JoinAnalyticsModel(0, JoinReason.FirstAttempt),
            playbackCapabilities = listOf("hls"),
        )
        apiClient.joinRequest(
            location = "test-location",
            migratingFrom = "sfu-1",
            joinAnalyticsModel = JoinAnalyticsModel(1, JoinReason.Migrate),
        )

        coVerify(exactly = 1) { joinCallWithCapabilities(listOf("hls")) }
        coVerify(exactly = 1) { joinCallWithCapabilities(null) }
    }

    private suspend fun MockKMatcherScope.joinCallWithCapabilities(capabilities: List<String>?) =
        clientImpl.joinCall(
            type = any(),
            id = any(),
            create = any(),
            members = any(),
            custom = any(),
            settingsOverride = any(),
            startsAt = any(),
            team = any(),
            ring = any(),
            notify = any(),
            location = any(),
            migratingFrom = any(),
            migratingFromList = any(),
            hintHighScaleLivestreamPublisher = any(),
            e2ee = any(),
            playbackCapabilities = capabilities,
            unifiedSessionId = any(),
        )

    @Test
    fun `joinRequest sends the call's unified session id`() = runTest(testDispatcher) {
        coEvery {
            clientImpl.joinCall(
                any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(),
                any(),
            )
        } returns Result.Failure(io.getstream.result.Error.GenericError("boom"))

        apiClient.joinRequest(
            location = "test-location",
            joinAnalyticsModel = JoinAnalyticsModel(0, JoinReason.FirstAttempt),
        )

        coVerify {
            clientImpl.joinCall(
                type = any(),
                id = any(),
                create = any(),
                members = any(),
                custom = any(),
                settingsOverride = any(),
                startsAt = any(),
                team = any(),
                ring = any(),
                notify = any(),
                location = any(),
                migratingFrom = any(),
                migratingFromList = any(),
                hintHighScaleLivestreamPublisher = any(),
                e2ee = any(),
                playbackCapabilities = any(),
                unifiedSessionId = sessionManager.unifiedSessionId,
            )
        }
    }

    // region ring id

    @Test
    fun `accept and reject send the known ring id`() = runTest(testDispatcher) {
        every { state.ringId() } returns "ring-1"

        apiClient.accept()
        apiClient.reject(RejectReason.Decline)

        coVerify { clientImpl.accept("default", "call-id", "ring-1") }
        coVerify { clientImpl.reject("default", "call-id", RejectReason.Decline, "ring-1") }
    }

    @Test
    fun `accept and reject send no ring id when none is known`() = runTest(testDispatcher) {
        every { state.ringId() } returns null

        apiClient.accept()
        apiClient.reject(RejectReason.Decline)

        coVerify { clientImpl.accept("default", "call-id", null) }
        coVerify { clientImpl.reject("default", "call-id", RejectReason.Decline, null) }
    }

    @Test
    fun `joinRequest sends the known ring id and none when unknown`() = runTest(testDispatcher) {
        coEvery {
            clientImpl.joinCall(
                any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        } returns Result.Failure(io.getstream.result.Error.GenericError("boom"))

        every { state.ringId() } returns "ring-1"
        apiClient.joinRequest(
            location = "test-location",
            joinAnalyticsModel = JoinAnalyticsModel(0, JoinReason.FirstAttempt),
        )
        every { state.ringId() } returns null
        apiClient.joinRequest(
            location = "test-location",
            joinAnalyticsModel = JoinAnalyticsModel(0, JoinReason.FirstAttempt),
        )

        coVerify(exactly = 1) { joinCallWithRingId("ring-1") }
        coVerify(exactly = 1) { joinCallWithRingId(null) }
    }

    @Test
    fun `joinRequest keeps the ring id from the join response`() = runTest(testDispatcher) {
        val response = mockk<JoinCallResponse>(relaxed = true) {
            every { ringId } returns "ring-1"
        }
        coEvery {
            clientImpl.joinCall(
                any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        } returns Result.Success(response)

        apiClient.joinRequest(
            location = "test-location",
            ring = true,
            joinAnalyticsModel = JoinAnalyticsModel(0, JoinReason.FirstAttempt),
        )

        verify { state.updateFromResponse(response) }
    }

    @Test
    fun `create keeps the ring id from the response`() = runTest(testDispatcher) {
        val response = mockk<GetOrCreateCallResponse>(relaxed = true) {
            every { ringId } returns "ring-1"
        }
        coEvery {
            clientImpl.getOrCreateCall(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns Result.Success(response)

        apiClient.create(ring = true)

        verify { state.updateFromResponse(response) }
    }

    @Test
    fun `ring keeps the ring id from the response`() = runTest(testDispatcher) {
        val request = RingCallRequest(video = true)
        val response = RingCallResponse(duration = "1ms", ringId = "ring-1")
        coEvery {
            clientImpl.ring("default", "call-id", request)
        } returns Result.Success(response)

        apiClient.ring(request)

        verify { state.updateFromResponse(response) }
    }

    private suspend fun MockKMatcherScope.joinCallWithRingId(ringId: String?) =
        clientImpl.joinCall(
            type = any(),
            id = any(),
            create = any(),
            members = any(),
            custom = any(),
            settingsOverride = any(),
            startsAt = any(),
            team = any(),
            ring = any(),
            notify = any(),
            location = any(),
            migratingFrom = any(),
            migratingFromList = any(),
            hintHighScaleLivestreamPublisher = any(),
            e2ee = any(),
            playbackCapabilities = any(),
            unifiedSessionId = any(),
            ringId = ringId,
        )

    // endregion
}
