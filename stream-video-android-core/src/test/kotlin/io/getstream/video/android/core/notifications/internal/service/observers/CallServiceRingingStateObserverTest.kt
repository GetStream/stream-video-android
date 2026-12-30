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

package io.getstream.video.android.core.notifications.internal.service.observers

import android.content.Context
import android.media.AudioManager
import io.getstream.android.video.api.generated.models.CallSessionResponse
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.IncomingRingtoneOwner
import io.getstream.video.android.core.RingingState
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.model.RejectReason
import io.getstream.video.android.core.sounds.CallSoundAndVibrationPlayer
import io.getstream.video.android.core.sounds.MutedRingingConfig
import io.getstream.video.android.core.sounds.RingingCallVibrationConfig
import io.getstream.video.android.core.sounds.RingingConfig
import io.getstream.video.android.model.User
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class CallServiceRingingStateObserverTest {

    private val dispatcher = StandardTestDispatcher()
    private val testScope = TestScope(dispatcher)

    private lateinit var call: Call
    private lateinit var callState: CallState
    private lateinit var soundPlayer: CallSoundAndVibrationPlayer
    private lateinit var streamVideo: StreamVideoClient
    private lateinit var observer: CallServiceRingingStateObserver

    private val ringingStateFlow =
        MutableStateFlow<RingingState>(RingingState.Idle)
    private val incomingRingtoneOwnerFlow =
        MutableStateFlow<IncomingRingtoneOwner>(IncomingRingtoneOwner.Legacy)

    private val endedAtFlow = MutableStateFlow<Instant?>(null)
    private val sessionFlow = MutableStateFlow<CallSessionResponse?>(null)
    private val acceptedByFlow = MutableStateFlow<Set<String>>(emptySet())
    private val rejectedByFlow = MutableStateFlow<Set<String>>(emptySet())
    private val createdByFlow = MutableStateFlow<User?>(User(id = "caller"))

    private val onStopServiceInvoked = mutableListOf<Unit>()

    private val testContext: Context = mockk()
    private val audioManager: AudioManager = mockk()

    @Before
    fun setup() {
        Dispatchers.setMain(dispatcher)

        callState = mockk {
            every { this@mockk.ringingState } returns ringingStateFlow
            every { this@mockk.incomingRingtoneOwner } returns incomingRingtoneOwnerFlow
            every { this@mockk.endedAt } returns endedAtFlow
            every { this@mockk.session } returns sessionFlow
            every { this@mockk.acceptedBy } returns acceptedByFlow
            every { this@mockk.rejectedBy } returns rejectedByFlow
            every { this@mockk.createdBy } returns createdByFlow
            every { this@mockk.acceptedOnThisDevice } returns false
        }

        call = mockk {
            every { this@mockk.scope } returns testScope
            every { this@mockk.state } returns callState
            coEvery { this@mockk.reject(any(), any()) } returns mockk(relaxed = true)
        }

        soundPlayer = mockk(relaxed = true)

        every { testContext.getSystemService(Context.AUDIO_SERVICE) } returns audioManager
        every { audioManager.ringerMode } returns AudioManager.RINGER_MODE_NORMAL

        val vibrationConfig = mockk<RingingCallVibrationConfig> {
            every { this@mockk.enabled } returns true
            every { this@mockk.vibratePattern } returns longArrayOf(0, 100)
        }

        val ringingConfig = mockk<RingingConfig> {
            every { this@mockk.incomingCallSoundUri } returns mockk()
            every { this@mockk.outgoingCallSoundUri } returns mockk()
        }

        val mutedConfig = mockk<MutedRingingConfig> {
            every { this@mockk.playIncomingSoundIfMuted } returns true
            every { this@mockk.playOutgoingSoundIfMuted } returns true
        }

        streamVideo = mockk {
            every { this@mockk.context } returns testContext
            every { this@mockk.userId } returns "me"
            every { this@mockk.vibrationConfig } returns vibrationConfig
            every { this@mockk.ringingConfig } returns ringingConfig
            every { this@mockk.mutedRingingConfig } returns mutedConfig
        }

        observer = CallServiceRingingStateObserver(
            call = call,
            soundPlayer = soundPlayer,
            streamVideo = streamVideo,
            scope = testScope,
        )
    }

    @Test
    fun `legacy incoming call not accepted plays sound and vibrates`() = runTest {
        observer.observe { onStopServiceInvoked.add(Unit) }

        ringingStateFlow.value = RingingState.Incoming(acceptedByMe = false)
        advanceUntilIdle()

        verify(exactly = 1) {
            soundPlayer.vibrate(any())
            soundPlayer.playCallSound(any(), true)
        }
    }

    @Test
    fun `notification owned incoming call does not play service ringtone`() = runTest {
        incomingRingtoneOwnerFlow.value = IncomingRingtoneOwner.Notification

        observer.observe { }

        ringingStateFlow.value = RingingState.Incoming(acceptedByMe = false)
        advanceUntilIdle()

        verify(exactly = 0) {
            soundPlayer.vibrate(any())
            soundPlayer.playCallSound(any(), any())
        }
    }

    @Test
    fun `legacy incoming call accepted stops sound`() = runTest {
        observer.observe { }

        ringingStateFlow.value = RingingState.Incoming(acceptedByMe = true)
        advanceUntilIdle()

        verify(exactly = 1) { soundPlayer.stopCallSound() }
    }

    @Test
    fun `outgoing not accepted plays outgoing sound`() = runTest {
        observer.observe { }
        advanceUntilIdle()

        ringingStateFlow.value = RingingState.Outgoing(acceptedByCallee = false)
        advanceUntilIdle()

        verify {
            soundPlayer.playCallSound(any(), true)
        }
    }

    @Test
    fun `outgoing accepted stops sound`() = runTest {
        observer.observe { }
        advanceUntilIdle()

        ringingStateFlow.value = RingingState.Outgoing(acceptedByCallee = true)
        advanceUntilIdle()

        verify { soundPlayer.stopCallSound() }
    }

    @Test
    fun `repeated identical outgoing states do not restart the outgoing sound`() = runTest {
        observer.observe { }
        advanceUntilIdle()

        // Every call state recomputation resolves to the same outgoing state. Restarting the
        // ringtone on each one makes the caller hear it from the beginning over and over.
        repeat(3) {
            ringingStateFlow.value = RingingState.Outgoing(acceptedByCallee = false)
            advanceUntilIdle()
        }

        verify(exactly = 1) { soundPlayer.playCallSound(any(), true) }
    }

    @Test
    fun `outgoing acceptance still handled after repeated identical states`() = runTest {
        observer.observe { }
        advanceUntilIdle()

        repeat(3) {
            ringingStateFlow.value = RingingState.Outgoing(acceptedByCallee = false)
            advanceUntilIdle()
        }
        verify(exactly = 1) { soundPlayer.playCallSound(any(), true) }

        // The initial Idle emission already stopped the sound, so drop the recorded calls before
        // asserting that the acceptance itself is what stops it.
        clearMocks(soundPlayer, answers = false)

        ringingStateFlow.value = RingingState.Outgoing(acceptedByCallee = true)
        advanceUntilIdle()

        verify { soundPlayer.stopCallSound() }
        verify(exactly = 0) { soundPlayer.playCallSound(any(), any()) }
    }

    @Test
    fun `active call stops sound`() = runTest {
        observer.observe { }
        advanceUntilIdle()

        ringingStateFlow.value = RingingState.Active
        advanceUntilIdle()

        verify { soundPlayer.stopCallSound() }
    }

    @Test
    fun `rejected by all rejects call and stops service`() = runTest {
        every { streamVideo.scope } returns testScope
        observer.observe { onStopServiceInvoked.add(Unit) }
        advanceUntilIdle()

        ringingStateFlow.value = RingingState.RejectedByAll
        advanceUntilIdle()

        coVerify {
            call.reject(
                source = "RingingState.RejectedByAll",
                reason = RejectReason.Decline,
            )
        }

        verify { soundPlayer.stopCallSound() }
        assertEquals(1, onStopServiceInvoked.size)
    }

    @Test
    fun `rejected by all of an ended incoming call stops service without rejecting`() = runTest {
        every { streamVideo.scope } returns testScope
        endedAtFlow.value = Instant.parse("2026-01-01T00:00:00Z")
        observer.observe { onStopServiceInvoked.add(Unit) }
        advanceUntilIdle()

        ringingStateFlow.value = RingingState.RejectedByAll
        advanceUntilIdle()

        coVerify(exactly = 0) { call.reject(any(), any()) }
        verify { soundPlayer.stopCallSound() }
        assertEquals(1, onStopServiceInvoked.size)
    }

    @Test
    fun `rejected by all after the user rejected elsewhere does not reject again`() = runTest {
        every { streamVideo.scope } returns testScope
        rejectedByFlow.value = setOf("me")
        observer.observe { onStopServiceInvoked.add(Unit) }
        advanceUntilIdle()

        ringingStateFlow.value = RingingState.RejectedByAll
        advanceUntilIdle()

        coVerify(exactly = 0) { call.reject(any(), any()) }
        assertEquals(1, onStopServiceInvoked.size)
    }

    @Test
    fun `rejected by all after the creator rejected does not send decline`() = runTest {
        every { streamVideo.scope } returns testScope
        rejectedByFlow.value = setOf("caller")
        observer.observe { onStopServiceInvoked.add(Unit) }
        advanceUntilIdle()

        ringingStateFlow.value = RingingState.RejectedByAll
        advanceUntilIdle()

        coVerify(exactly = 0) { call.reject(any(), any()) }
        verify { soundPlayer.stopCallSound() }
        assertEquals(1, onStopServiceInvoked.size)
    }

    @Test
    fun `rejected by all after the user already missed does not send decline`() = runTest {
        every { streamVideo.scope } returns testScope
        sessionFlow.value = CallSessionResponse(
            anonymousParticipantCount = 0,
            id = "session-1",
            missedBy = mapOf("me" to Instant.parse("2026-01-01T00:00:00Z")),
        )
        observer.observe { onStopServiceInvoked.add(Unit) }
        advanceUntilIdle()

        ringingStateFlow.value = RingingState.RejectedByAll
        advanceUntilIdle()

        coVerify(exactly = 0) { call.reject(any(), any()) }
        assertEquals(1, onStopServiceInvoked.size)
    }

    @Test
    fun `rejected by all of an ended outgoing call still rejects`() = runTest {
        every { streamVideo.scope } returns testScope
        createdByFlow.value = User(id = "me")
        endedAtFlow.value = Instant.parse("2026-01-01T00:00:00Z")
        observer.observe { onStopServiceInvoked.add(Unit) }
        advanceUntilIdle()

        ringingStateFlow.value = RingingState.RejectedByAll
        advanceUntilIdle()

        coVerify(exactly = 1) {
            call.reject(
                source = "RingingState.RejectedByAll",
                reason = RejectReason.Decline,
            )
        }
    }

    @Test
    fun `timeout no answer stops sound`() = runTest {
        observer.observe { }
        advanceUntilIdle()

        ringingStateFlow.value = RingingState.TimeoutNoAnswer
        advanceUntilIdle()
        advanceTimeBy(100L)
        verify { soundPlayer.stopCallSound() }
    }

    @Test
    fun `incoming does not vibrate when vibration disabled`() = runTest {
        every { streamVideo.vibrationConfig.enabled } returns false

        observer.observe { }
        advanceUntilIdle()

        ringingStateFlow.value = RingingState.Incoming(acceptedByMe = false)
        advanceUntilIdle()
        advanceTimeBy(100L)
        verify(exactly = 0) { soundPlayer.vibrate(any()) }
    }

    @Test
    fun `observe launches collector on the passed scope rather than call scope`() = runTest {
        val callScope = CoroutineScope(dispatcher + SupervisorJob())
        val serviceScope = CoroutineScope(dispatcher + SupervisorJob())
        every { call.scope } returns callScope

        val scopedObserver = CallServiceRingingStateObserver(
            call = call,
            soundPlayer = soundPlayer,
            streamVideo = streamVideo,
            scope = serviceScope,
        )
        scopedObserver.observe { onStopServiceInvoked.add(Unit) }
        advanceUntilIdle()
        clearMocks(soundPlayer, answers = false)

        serviceScope.cancel()
        advanceUntilIdle()

        ringingStateFlow.value = RingingState.Incoming(acceptedByMe = false)
        advanceUntilIdle()

        verify(exactly = 0) {
            soundPlayer.vibrate(any())
            soundPlayer.playCallSound(any(), any())
        }

        callScope.cancel()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }
}
