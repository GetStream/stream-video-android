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

import android.graphics.SurfaceTexture
import android.view.Surface
import com.google.common.truth.Truth.assertThat
import io.getstream.video.android.core.api.SignalServerService
import io.getstream.video.android.core.call.RtcSession
import io.getstream.video.android.core.call.connection.Subscriber
import io.getstream.video.android.core.call.hls.HlsPlayer
import io.getstream.video.android.core.internal.module.SfuConnectionModule
import io.getstream.video.android.core.model.AudioTrack
import io.getstream.video.android.core.model.MediaTrack
import io.getstream.video.android.core.model.PreferredVideoResolution
import io.getstream.video.android.core.trace.Tracer
import io.getstream.webrtc.android.ui.VideoTextureViewRenderer
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Test
import org.webrtc.EglBase
import org.webrtc.MediaStream
import stream.video.sfu.models.TrackType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import org.webrtc.AudioTrack as RtcAudioTrack

/**
 * Unit tests for [CallRenderer], which binds tracks to renderers and forwards
 * visibility / track-dimension and incoming media-quality updates to the session.
 */
class CallRendererTest {

    private val sessionManager = CallSessionManager()

    private fun renderer(
        hasLeaveStarted: () -> Boolean = { false },
        withLeaveLock: (() -> Unit) -> Unit = { it() },
        retainEglBaseForRenderer: (() -> Boolean) -> EglBase? = { register ->
            register()
            fakeEglBase()
        },
        releaseEglBaseUser: () -> Unit = {},
    ) = CallRenderer(
        type = "default",
        id = "call-id",
        scope = mockk(relaxed = true),
        sessionManager = sessionManager,
        callAnalytics = mockk(relaxed = true),
        retainEglBaseForRenderer = retainEglBaseForRenderer,
        callSessionId = { "call-id" },
        hasLeaveStarted = hasLeaveStarted,
        withLeaveLock = withLeaveLock,
        releaseEglBaseUser = releaseEglBaseUser,
    )

    @Test
    fun `setVisibility updates track dimensions with default dimension`() {
        val session = mockk<RtcSession>(relaxed = true)
        sessionManager.setActiveSession(session)

        renderer().setVisibility("s1", TrackType.TRACK_TYPE_VIDEO, visible = true)

        verify {
            session.updateTrackDimensions(
                "s1",
                TrackType.TRACK_TYPE_VIDEO,
                true,
                any(),
                "s1",
            )
        }
    }

    @Test
    fun `setVisibility with explicit size forwards the requested dimension`() {
        val session = mockk<RtcSession>(relaxed = true)
        sessionManager.setActiveSession(session)

        renderer().setVisibility(
            sessionId = "s1",
            trackType = TrackType.TRACK_TYPE_VIDEO,
            visible = true,
            width = 640,
            height = 480,
        )

        verify {
            session.updateTrackDimensions("s1", TrackType.TRACK_TYPE_VIDEO, true, any(), "s1")
        }
    }

    @Test
    fun `setVisibility is a no-op when there is no session`() {
        sessionManager.setActiveSession(null)
        // Should not throw.
        renderer().setVisibility("s1", TrackType.TRACK_TYPE_VIDEO, visible = false)
    }

    @Test
    fun `setPreferredIncomingVideoResolution forwards overrides`() {
        val session = mockk<RtcSession>(relaxed = true)
        sessionManager.setActiveSession(session)

        renderer().setPreferredIncomingVideoResolution(
            PreferredVideoResolution(width = 1280, height = 720),
            sessionIds = listOf("s1"),
        )

        verify {
            session.trackOverridesHandler.updateOverrides(
                sessionIds = listOf("s1"),
                dimensions = any(),
            )
        }
    }

    @Test
    fun `setPreferredIncomingVideoResolution clears overrides when resolution is null`() {
        val session = mockk<RtcSession>(relaxed = true)
        sessionManager.setActiveSession(session)

        renderer().setPreferredIncomingVideoResolution(null)

        verify {
            session.trackOverridesHandler.updateOverrides(
                sessionIds = null,
                dimensions = null,
            )
        }
    }

    @Test
    fun `setIncomingVideoEnabled forwards visibility overrides`() {
        val session = mockk<RtcSession>(relaxed = true)
        sessionManager.setActiveSession(session)

        renderer().setIncomingVideoEnabled(enabled = false, sessionIds = listOf("s1"))

        verify { session.trackOverridesHandler.updateOverrides(listOf("s1"), visible = false) }
    }

    @Test
    fun `setIncomingAudioEnabled returns early when there is no subscriber`() {
        val session = mockk<RtcSession>(relaxed = true)
        every { session.subscriber } returns MutableStateFlow(null)
        sessionManager.setActiveSession(session)

        // No tracks available -> should return without throwing.
        renderer().setIncomingAudioEnabled(enabled = true)
    }

    @Test
    fun `setIncomingAudioEnabled toggles audio for all participants`() {
        val audioTrack = mockk<AudioTrack>(relaxed = true)
        sessionManager.setActiveSession(sessionWithAudioTrack(audioTrack))

        renderer().setIncomingAudioEnabled(enabled = false)

        verify { audioTrack.enableAudio(false) }
    }

    @Test
    fun `setIncomingAudioEnabled toggles audio for the requested sessions`() {
        val audioTrack = mockk<AudioTrack>(relaxed = true)
        sessionManager.setActiveSession(sessionWithAudioTrack(audioTrack))

        renderer().setIncomingAudioEnabled(enabled = true, sessionIds = listOf("s1"))

        verify { audioTrack.enableAudio(true) }
    }

    @Test
    fun `setIncomingAudioEnabled mutes the hls player when there is no sfu session`() {
        val player = mockk<HlsPlayer>(relaxed = true)
        sessionManager.hlsPlayer.value = player

        renderer().setIncomingAudioEnabled(enabled = false)

        verify { player.setAudioEnabled(false) }
        assertThat(sessionManager.hlsAudioEnabled).isFalse()
    }

    @Test
    fun `setIncomingAudioEnabled stores the setting before an hls player exists`() {
        renderer().setIncomingAudioEnabled(enabled = false)

        assertThat(sessionManager.hlsAudioEnabled).isFalse()
    }

    @Test
    fun `setIncomingAudioEnabled for specific sessions leaves the hls player alone`() {
        val player = mockk<HlsPlayer>(relaxed = true)
        sessionManager.hlsPlayer.value = player

        renderer().setIncomingAudioEnabled(enabled = false, sessionIds = listOf("s1"))

        verify(exactly = 0) { player.setAudioEnabled(any()) }
        assertThat(sessionManager.hlsAudioEnabled).isTrue()
    }

    @Test
    fun `setHlsPlaybackPaused pauses and resumes the hls player`() {
        val player = mockk<HlsPlayer>(relaxed = true)
        sessionManager.hlsPlayer.value = player

        renderer().setHlsPlaybackPaused(true)
        assertThat(sessionManager.hlsPaused.value).isTrue()
        renderer().setHlsPlaybackPaused(false)

        verifyOrder {
            player.setPaused(true)
            player.setPaused(false)
        }
        assertThat(sessionManager.hlsPaused.value).isFalse()
    }

    @Test
    fun `setHlsPlaybackPaused stores the setting before an hls player exists`() {
        renderer().setHlsPlaybackPaused(true)

        assertThat(sessionManager.hlsPaused.value).isTrue()
    }

    @Test
    fun `setHlsPlaybackPaused after leave does not carry into the next join`() {
        renderer().setHlsPlaybackPaused(true)
        sessionManager.hlsPaused.value = false

        assertThat(renderer(hasLeaveStarted = { true }).setHlsPlaybackPaused(true)).isFalse()

        assertThat(sessionManager.hlsPaused.value).isFalse()
    }

    @Test
    fun `a pause that overlaps the leave reset cannot land after it`() {
        val entered = CountDownLatch(1)
        val reset = CountDownLatch(1)
        var left = false
        val pausing = renderer(
            hasLeaveStarted = { left },
            withLeaveLock = { block ->
                entered.countDown()
                reset.await()
                block()
            },
        )

        val writer = thread { pausing.setHlsPlaybackPaused(true) }
        entered.await()
        left = true
        sessionManager.hlsPaused.value = false
        reset.countDown()
        writer.join()

        assertThat(sessionManager.hlsPaused.value).isFalse()
    }

    @Test
    fun `setIncomingAudioEnabled toggles both audio and screen share audio tracks`() {
        val micAudioTrack = mockk<AudioTrack>(relaxed = true)
        val screenShareAudioTrack = mockk<AudioTrack>(relaxed = true)
        val innerTracks = ConcurrentHashMap<TrackType, MediaTrack>().apply {
            put(TrackType.TRACK_TYPE_AUDIO, micAudioTrack)
            put(TrackType.TRACK_TYPE_SCREEN_SHARE_AUDIO, screenShareAudioTrack)
        }
        val tracks = ConcurrentHashMap<String, ConcurrentHashMap<TrackType, MediaTrack>>().apply {
            put("s1", innerTracks)
        }
        val subscriber = mockk<Subscriber>(relaxed = true) {
            every { this@mockk.tracks } returns tracks
        }
        sessionManager.setActiveSession(
            mockk<RtcSession>(relaxed = true).also {
                every { it.subscriber } returns MutableStateFlow(subscriber)
            },
        )

        renderer().setIncomingAudioEnabled(enabled = false)

        verify { micAudioTrack.enableAudio(false) }
        verify { screenShareAudioTrack.enableAudio(false) }
    }

    @Test
    fun `setIncomingAudioEnabled persists across newly attached tracks and unmutes all when re-enabled`() {
        val subscriber = realSubscriber(mapOf("p1" to "s1", "p2" to "s2", "p3" to "s3"))
        sessionManager.setActiveSession(sessionWithSubscriber(subscriber))

        val s1Track = mockk<RtcAudioTrack>(relaxed = true) { every { id() } returns "a1" }
        subscriber.onNewStream(audioStream("p1:1", s1Track))
        verify(exactly = 1) { s1Track.setEnabled(true) }

        renderer().setIncomingAudioEnabled(enabled = false)
        verify(exactly = 1) { s1Track.setEnabled(false) }

        val s2Track = mockk<RtcAudioTrack>(relaxed = true) { every { id() } returns "a2" }
        subscriber.onNewStream(audioStream("p2:1", s2Track))
        verify(exactly = 1) { s2Track.setEnabled(false) }
        verify(exactly = 0) { s2Track.setEnabled(true) }

        renderer().setIncomingAudioEnabled(enabled = true)
        verifyOrder {
            s1Track.setEnabled(true)
            s1Track.setEnabled(false)
            s1Track.setEnabled(true)
        }
        verifyOrder {
            s2Track.setEnabled(false)
            s2Track.setEnabled(true)
        }

        val s3Track = mockk<RtcAudioTrack>(relaxed = true) { every { id() } returns "a3" }
        subscriber.onNewStream(audioStream("p3:1", s3Track))
        verify(exactly = 1) { s3Track.setEnabled(true) }
        verify(exactly = 0) { s3Track.setEnabled(false) }
    }

    @Test
    fun `per-session mute applies to future tracks for that session while leaving other sessions enabled`() {
        val subscriber = realSubscriber(mapOf("p1" to "s1", "p2" to "s2"))
        sessionManager.setActiveSession(sessionWithSubscriber(subscriber))

        renderer().setIncomingAudioEnabled(enabled = false, sessionIds = listOf("s1"))

        val s1Track = mockk<RtcAudioTrack>(relaxed = true) { every { id() } returns "a1" }
        val s2Track = mockk<RtcAudioTrack>(relaxed = true) { every { id() } returns "a2" }
        subscriber.onNewStream(audioStream("p1:1", s1Track))
        subscriber.onNewStream(audioStream("p2:1", s2Track))

        verify(exactly = 1) { s1Track.setEnabled(false) }
        verify(exactly = 0) { s1Track.setEnabled(true) }
        verify(exactly = 1) { s2Track.setEnabled(true) }
        verify(exactly = 0) { s2Track.setEnabled(false) }
    }

    @Test
    fun `call-wide unmute overrides prior per-session mute for existing and future tracks`() {
        val subscriber = realSubscriber(mapOf("p1" to "s1"))
        sessionManager.setActiveSession(sessionWithSubscriber(subscriber))

        renderer().setIncomingAudioEnabled(enabled = false, sessionIds = listOf("s1"))
        val initialTrack = mockk<RtcAudioTrack>(relaxed = true) { every { id() } returns "a1" }
        subscriber.onNewStream(audioStream("p1:1", initialTrack))
        verify(exactly = 1) { initialTrack.setEnabled(false) }
        verify(exactly = 0) { initialTrack.setEnabled(true) }

        renderer().setIncomingAudioEnabled(enabled = true)
        verify(exactly = 1) { initialTrack.setEnabled(true) }

        val replacedTrack = mockk<RtcAudioTrack>(relaxed = true) { every { id() } returns "a2" }
        subscriber.onNewStream(audioStream("p1:1", replacedTrack))
        verify(exactly = 1) { replacedTrack.setEnabled(true) }
        verify(exactly = 0) { replacedTrack.setEnabled(false) }
    }

    @Test
    fun `incoming audio mute survives rejoin with a new subscriber sharing CallSessionManager`() {
        val firstSubscriber = realSubscriber(mapOf("p1" to "s1"))
        sessionManager.setActiveSession(sessionWithSubscriber(firstSubscriber))

        renderer().setIncomingAudioEnabled(enabled = false)

        // Simulate rejoin / SFU migration replacing the session and subscriber.
        val rejoinedSubscriber = realSubscriber(mapOf("p1" to "s1"))
        sessionManager.setActiveSession(sessionWithSubscriber(rejoinedSubscriber))

        val newTrack = mockk<RtcAudioTrack>(relaxed = true) { every { id() } returns "a-rejoined" }
        rejoinedSubscriber.onAddTrack(null, arrayOf(audioStream("p1:1", newTrack)))
        rejoinedSubscriber.onNewStream(audioStream("p1:1", newTrack))

        verify(atLeast = 1) { newTrack.setEnabled(false) }
        verify(exactly = 0) { newTrack.setEnabled(true) }
    }

    @Test
    fun `setIncomingAudioEnabled mutes streams already queued in pendingStreams`() {
        val subscriber = realSubscriber(lookupPrefixes = emptyMap())
        sessionManager.setActiveSession(sessionWithSubscriber(subscriber))

        val pendingTrack =
            mockk<RtcAudioTrack>(relaxed = true) { every { id() } returns "a-pending" }
        subscriber.onNewStream(audioStream("p1:1", pendingTrack))

        renderer().setIncomingAudioEnabled(enabled = false)

        verify(atLeast = 1) { pendingTrack.setEnabled(false) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun realSubscriber(lookupPrefixes: Map<String, String>): Subscriber =
        Subscriber(
            sessionId = "local-session",
            sfuClient = mockk<SignalServerService>(relaxed = true),
            coroutineScope = TestScope(UnconfinedTestDispatcher()),
            tracer = Tracer("subscriber").also { it.setEnabled(false) },
            rejoin = {},
            fastReconnect = {},
            onIceCandidateRequest = null,
            sfuConnectionModule = mockk<SfuConnectionModule>(relaxed = true),
            incomingAudioPreference = sessionManager.incomingAudioPreference,
        ).also {
            if (lookupPrefixes.isNotEmpty()) {
                it.setTrackLookupPrefixes(lookupPrefixes)
            }
        }

    private fun sessionWithSubscriber(subscriber: Subscriber): RtcSession =
        mockk<RtcSession>(relaxed = true).also {
            every { it.subscriber } returns MutableStateFlow(subscriber)
        }

    @Suppress("UNCHECKED_CAST")
    private fun audioStream(id: String, track: RtcAudioTrack): MediaStream =
        object : MediaStream(1L) {
            override fun getId(): String = id
        }.also { stream ->
            val audioTracksField = MediaStream::class.java.getDeclaredField("audioTracks")
            audioTracksField.isAccessible = true
            (audioTracksField.get(stream) as MutableList<RtcAudioTrack>).add(track)
        }

    @Test
    fun `initRenderer skips when leave has started without retaining EGL`() {
        val videoRenderer = mockk<VideoTextureViewRenderer>(relaxed = true)
        var retainCalled = false
        val callRenderer = renderer(
            hasLeaveStarted = { true },
            retainEglBaseForRenderer = {
                retainCalled = true
                fakeEglBase()
            },
        )

        callRenderer.initRenderer(videoRenderer, "s1", TrackType.TRACK_TYPE_VIDEO)

        assertThat(retainCalled).isFalse()
        verify(exactly = 0) { videoRenderer.setReleaseCallbackIfAbsent(any()) }
        verify(exactly = 0) { videoRenderer.init(any(), any()) }
    }

    @Test
    fun `initRenderer skips when shared EGL context is already released`() {
        val videoRenderer = mockk<VideoTextureViewRenderer>(relaxed = true)
        val callRenderer = renderer(retainEglBaseForRenderer = { null })

        callRenderer.initRenderer(videoRenderer, "s1", TrackType.TRACK_TYPE_VIDEO)

        verify(exactly = 0) { videoRenderer.init(any(), any()) }
    }

    @Test
    fun `initRenderer retains EGL and initializes renderer with shared context`() {
        val videoRenderer = mockk<VideoTextureViewRenderer>(relaxed = true)
        every { videoRenderer.setReleaseCallbackIfAbsent(any()) } returns true
        val eglContext = mockk<EglBase.Context>(relaxed = true)
        val eglBase = fakeEglBase(eglContext)
        var registered = false
        val callRenderer = renderer(
            retainEglBaseForRenderer = { register ->
                registered = register()
                eglBase
            },
        )

        callRenderer.initRenderer(videoRenderer, "s1", TrackType.TRACK_TYPE_VIDEO)

        assertThat(registered).isTrue()
        verify(exactly = 1) { videoRenderer.setReleaseCallbackIfAbsent(any()) }
        verify(exactly = 1) { videoRenderer.init(eglContext, any()) }
    }

    private fun fakeEglBase(context: EglBase.Context = mockk(relaxed = true)): EglBase =
        object : EglBase {
            override fun createSurface(surface: Surface) = Unit
            override fun createSurface(surfaceTexture: SurfaceTexture) = Unit
            override fun createDummyPbufferSurface() = Unit
            override fun createPbufferSurface(width: Int, height: Int) = Unit
            override fun getEglBaseContext(): EglBase.Context = context
            override fun hasSurface(): Boolean = false
            override fun surfaceWidth(): Int = 0
            override fun surfaceHeight(): Int = 0
            override fun releaseSurface() = Unit
            override fun release() = Unit
            override fun makeCurrent() = Unit
            override fun detachCurrent() = Unit
            override fun swapBuffers() = Unit
            override fun swapBuffers(presentationTimeStampNs: Long) = Unit
        }

    private fun sessionWithAudioTrack(audioTrack: AudioTrack): RtcSession {
        val innerTracks = ConcurrentHashMap<TrackType, MediaTrack>().apply {
            put(TrackType.TRACK_TYPE_AUDIO, audioTrack)
        }
        val tracks = ConcurrentHashMap<String, ConcurrentHashMap<TrackType, MediaTrack>>().apply {
            put("s1", innerTracks)
        }
        val subscriber = mockk<Subscriber>(relaxed = true)
        every { subscriber.tracks } returns tracks
        return mockk<RtcSession>(relaxed = true).also {
            every { it.subscriber } returns MutableStateFlow(subscriber)
        }
    }
}
