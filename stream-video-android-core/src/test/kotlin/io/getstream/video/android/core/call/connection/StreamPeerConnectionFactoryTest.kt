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

package io.getstream.video.android.core.call.connection

import android.content.Context
import android.media.MediaRecorder
import io.getstream.video.android.core.MediaManagerImpl
import io.getstream.video.android.core.ParticipantState
import io.getstream.video.android.core.api.SignalServerService
import io.mockk.MockKAnnotations
import io.mockk.every
import io.mockk.impl.annotations.RelaxedMockK
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertFalse
import junit.framework.TestCase.assertNotNull
import junit.framework.TestCase.assertTrue
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.webrtc.EglBase
import org.webrtc.ManagedAudioProcessingFactory
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnection.Observer
import org.webrtc.PeerConnectionFactory
import org.webrtc.audio.JavaAudioDeviceModule
import stream.video.sfu.models.AudioBitrateProfile
import stream.video.sfu.models.PublishOption

class StreamPeerConnectionFactoryTest {

    private val testDispatcher = StandardTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    @RelaxedMockK
    lateinit var mockContext: Context

    @RelaxedMockK
    lateinit var mockParticipantState: ParticipantState

    @RelaxedMockK
    lateinit var mockMediaManager: MediaManagerImpl

    @RelaxedMockK
    lateinit var mockSignalServerService: SignalServerService

    private lateinit var factory: StreamPeerConnectionFactory
    private lateinit var mockPeerConnection: PeerConnection
    private lateinit var mockInternalFactory: PeerConnectionFactory

    @Before
    fun setUp() {
        MockKAnnotations.init(this, relaxUnitFun = true)

        // Create a spied factory with a provider that returns a mock EglBase
        // Using a provider means EglBase.create() won't be called during construction
        // The mock will only be created when the provider is invoked (lazy evaluation)
        val mockEglBaseProvider: () -> EglBase = {
            // This will be called lazily when eglBase is accessed
            // Since we're using relaxed mocks, MockK should be able to create it
            // even if Android classes aren't available, as long as we don't call methods
            // that require those classes
            mockk(relaxed = true)
        }

        factory = spyk(StreamPeerConnectionFactory(mockContext, sharedEglBaseProvider = mockEglBaseProvider))
        // Mock the internal WebRTC PeerConnectionFactory
        mockInternalFactory = mockk(relaxed = true)

        // Mock a PeerConnection to return from makePeerConnectionInternal
        mockPeerConnection = mockk(relaxed = true)
        // We'll override the internal creation method so it returns our mock
        every {
            factory.makePeerConnectionInternal(any<PeerConnection.RTCConfiguration>(), any())
        } returns mockPeerConnection
    }

    @After
    fun tearDown() {
        // No special teardown required in this minimal example
    }

    @Test
    fun `makePublisher returns a properly initialized Publisher`() {
        val fakePublishOptions = listOf(
            PublishOption(
                id = 1,
                track_type = stream.video.sfu.models.TrackType.TRACK_TYPE_VIDEO,
                bitrate = 500_000,
                fps = 30,
                max_spatial_layers = 1,
                max_temporal_layers = 1,
                codec = null,
                video_dimension = null,
            ),
        )

        val fakeConfig = PeerConnection.RTCConfiguration(emptyList())
        val fakeConstraints = MediaConstraints()

        // We're testing makePublisher, so we pass in all required arguments
        val publisher = factory.makePublisher(
            mediaManager = mockMediaManager,
            publishOptions = fakePublishOptions,
            coroutineScope = testScope,
            configuration = fakeConfig,
            mediaConstraints = fakeConstraints,
            onStreamAdded = null,
            onNegotiationNeeded = { _, _ -> },
            onIceCandidate = null,
            maxPublishingBitrate = 1_200_000,
            sfuClient = mockSignalServerService,
            sessionId = "fake-session-id",
            tracer = mockk(relaxed = true),
            rejoin = {},
        )

        assertNotNull("Publisher should not be null", publisher)
        assertTrue("Publisher should be instance of Publisher", publisher is Publisher)
        // The peerConnection inside publisher should be the one we mocked
        assertEquals(
            "Publisher.connection should match the mocked PeerConnection",
            mockPeerConnection,
            publisher.connection,
        )

        // Verify that makePeerConnectionInternal was called with the config and 'observer' = publisher
        verify {
            factory.makePeerConnectionInternal(fakeConfig, publisher as PeerConnection.Observer)
        }
    }

    @Test
    fun `makePeerConnection creates a StreamPeerConnection and initializes it`() {
        val mockObserverPc = mockk<PeerConnection>(relaxed = true)
        every {
            mockInternalFactory.createPeerConnection(any<PeerConnection.RTCConfiguration>(), any<Observer>())
        } returns mockObserverPc

        val config = PeerConnection.RTCConfiguration(emptyList())
        val result = factory.makePeerConnection(
            configuration = config,
            type = io.getstream.video.android.core.model.StreamPeerType.SUBSCRIBER,
            mediaConstraints = MediaConstraints(),
            onStreamAdded = null,
            onNegotiationNeeded = null,
            onIceCandidateRequest = null,
            debugText = "test",
            maxPublishingBitrate = 999_999,
        )

        assertNotNull("Result should not be null", result)
        assertTrue("Should be a StreamPeerConnection", result is StreamPeerConnection)
    }

    @Test
    fun `isAudioProcessingEnabled returns false if audioProcessing null`() {
        // By default we haven't set audioProcessing. So it should be null => false
        val result = factory.isAudioProcessingEnabled()
        assertFalse("Should be false if audioProcessing is null", result)
    }

    @Test
    fun `isAudioProcessingEnabled returns true if audioProcessing is set and enabled`() {
        // We'll inject a ManagedAudioProcessingFactory mock
        val mockAudioProc = mockk<ManagedAudioProcessingFactory>(relaxed = true)
        every { mockAudioProc.isEnabled } returns true

        // Reflection hack to set audioProcessing
        StreamPeerConnectionFactory::class.java
            .getDeclaredField("audioProcessing")
            .apply {
                isAccessible = true
                set(factory, mockAudioProc)
            }

        val result = factory.isAudioProcessingEnabled()
        assertTrue("Should be true if isEnabled is true", result)
    }

    // 8) Test setAudioProcessingEnabled
    @Test
    fun `setAudioProcessingEnabled does nothing if audioProcessing is null`() {
        factory.setAudioProcessingEnabled(true)
        // no crash => pass
    }

    @Test
    fun `setAudioProcessingEnabled updates audioProcessing isEnabled`() {
        val mockAudioProc = mockk<ManagedAudioProcessingFactory>(relaxed = true)
        every { mockAudioProc.isEnabled } returns false

        StreamPeerConnectionFactory::class.java
            .getDeclaredField("audioProcessing")
            .apply {
                isAccessible = true
                set(factory, mockAudioProc)
            }

        factory.setAudioProcessingEnabled(true)
        verify { mockAudioProc.isEnabled = true }

        factory.setAudioProcessingEnabled(false)
        verify { mockAudioProc.isEnabled = false }
    }

    // 9) Test toggleAudioProcessing
    @Test
    fun `toggleAudioProcessing returns false if audioProcessing null`() {
        val result = factory.toggleAudioProcessing()
        assertFalse("Returns false if audioProcessing is null", result)
    }

    @Test
    fun `toggleAudioProcessing inverts the isEnabled field`() {
        val mockAudioProc = mockk<ManagedAudioProcessingFactory>(relaxed = true)
        every { mockAudioProc.isEnabled } returnsMany listOf(false, true, false)

        StreamPeerConnectionFactory::class.java
            .getDeclaredField("audioProcessing")
            .apply {
                isAccessible = true
                set(factory, mockAudioProc)
            }

        val first = factory.toggleAudioProcessing()
        assertTrue("Should now be enabled", first)
        verify { mockAudioProc.isEnabled = true }
    }

    // 10) Audio processing is only reported / mutated when the processor is actually attached

    private fun factoryWithProfile(
        profile: AudioBitrateProfile,
        audioProcessing: ManagedAudioProcessingFactory?,
    ): StreamPeerConnectionFactory = StreamPeerConnectionFactory(
        context = mockContext,
        audioProcessing = audioProcessing,
        audioBitrateProfileProvider = { profile },
        sharedEglBaseProvider = { mockk(relaxed = true) },
    )

    @Test
    fun `isAudioProcessingEnabled is false under MUSIC_HIGH_QUALITY even when the module is on`() {
        val mockAudioProc = mockk<ManagedAudioProcessingFactory>(relaxed = true)
        every { mockAudioProc.isEnabled } returns true

        val musicFactory = factoryWithProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
            mockAudioProc,
        )

        assertFalse(
            "Processor is never attached under MUSIC_HIGH_QUALITY, so nothing is processing",
            musicFactory.isAudioProcessingEnabled(),
        )
    }

    @Test
    fun `setAudioProcessingEnabled leaves the shared module alone under MUSIC_HIGH_QUALITY`() {
        val mockAudioProc = mockk<ManagedAudioProcessingFactory>(relaxed = true)
        val musicFactory = factoryWithProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
            mockAudioProc,
        )

        musicFactory.setAudioProcessingEnabled(true)

        verify(exactly = 0) { mockAudioProc.isEnabled = any() }
    }

    @Test
    fun `toggleAudioProcessing is a no-op under MUSIC_HIGH_QUALITY`() {
        val mockAudioProc = mockk<ManagedAudioProcessingFactory>(relaxed = true)
        val musicFactory = factoryWithProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
            mockAudioProc,
        )

        assertFalse("Nothing to toggle when unattached", musicFactory.toggleAudioProcessing())
        verify(exactly = 0) { mockAudioProc.isEnabled = any() }
    }

    // 11) The shared processor is only considered held once a native factory really owns it

    @Test
    fun `hasAudioProcessingAttached is false until a native factory has been built`() {
        val mockAudioProc = mockk<ManagedAudioProcessingFactory>(relaxed = true)
        val callFactory = factoryWithProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
            mockAudioProc,
        )

        // The profile says the processor *would* be attached, but nothing has been built yet, so
        // releasing this factory could not take the shared processor down with it.
        assertFalse(
            "Nothing owns the processor before the native factory exists",
            callFactory.hasAudioProcessingAttached(),
        )
    }

    @Test
    fun `dispose leaves the shared module alone when no native factory was built`() {
        val mockAudioProc = mockk<ManagedAudioProcessingFactory>(relaxed = true)
        val callFactory = factoryWithProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
            mockAudioProc,
        )

        // Must not build a factory just to release it: doing so would attach the shared
        // processor and then tear it down for every later call.
        callFactory.dispose()

        verify(exactly = 0) { mockAudioProc.createNative(any()) }
        verify(exactly = 0) { mockAudioProc.isEnabled = any() }
    }

    @Test
    fun `once the factory is built the attached flag decides what is reported`() {
        val mockAudioProc = mockk<ManagedAudioProcessingFactory>(relaxed = true)
        every { mockAudioProc.isEnabled } returns true
        val callFactory = factoryWithProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
            mockAudioProc,
        )

        // Before the factory is built the profile is the only evidence available. Once it is
        // built, what it was actually wired with is what counts — the profile can have changed
        // since, and a rebuilt factory may have left the processor off.
        setPrivate(callFactory, "factoryCreated", true)
        setPrivate(callFactory, "audioProcessingAttached", false)
        assertFalse(
            "Nothing attached, so nothing is processing",
            callFactory.isAudioProcessingEnabled(),
        )
        assertFalse("Nothing to lose by releasing it", callFactory.hasAudioProcessingAttached())

        setPrivate(callFactory, "audioProcessingAttached", true)
        assertTrue("Attached and enabled", callFactory.isAudioProcessingEnabled())
        assertTrue(
            "Releasing it would take the shared processor down",
            callFactory.hasAudioProcessingAttached(),
        )
    }

    // Platform (hardware) noise suppressor — a live-capture control, unlike the builder flag

    private fun voiceFactory() = factoryWithProfile(
        AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
        null,
    )

    @Test
    fun `the noise suppressor cannot be changed before an audio device module exists`() {
        // Nothing is capturing, so the platform effect does not exist to be changed yet.
        assertFalse(voiceFactory().setHardwareNoiseSuppressorEnabled(false))
    }

    @Test
    fun `setHardwareNoiseSuppressorEnabled reports what the audio device module did`() {
        val adm = mockk<JavaAudioDeviceModule>(relaxed = true)
        every { adm.setNoiseSuppressorEnabled(false) } returns true
        val callFactory = voiceFactory()
        setPrivate(callFactory, "adm", adm)

        assertTrue(callFactory.setHardwareNoiseSuppressorEnabled(false))
        verify { adm.setNoiseSuppressorEnabled(false) }
    }

    @Test
    fun `a device that ignores the noise suppressor is reported as unchanged`() {
        val adm = mockk<JavaAudioDeviceModule>(relaxed = true)
        every { adm.setNoiseSuppressorEnabled(any()) } returns false
        val callFactory = voiceFactory()
        setPrivate(callFactory, "adm", adm)

        assertFalse(
            "Not every device has a platform noise suppressor to turn off",
            callFactory.setHardwareNoiseSuppressorEnabled(false),
        )
    }

    @Test
    fun `the requested noise suppressor state is re-applied when capture restarts`() {
        val adm = mockk<JavaAudioDeviceModule>(relaxed = true)
        every { adm.setNoiseSuppressorEnabled(any()) } returns true
        val callFactory = voiceFactory()
        setPrivate(callFactory, "adm", adm)

        callFactory.setHardwareNoiseSuppressorEnabled(false)
        // A new recording session drops the platform effect and rebuilds it from the *builder*
        // flag, so without re-applying, the request silently reverts on the next reconnect.
        callFactory.reapplyHardwareNoiseSuppressor()

        verify(exactly = 2) { adm.setNoiseSuppressorEnabled(false) }
    }

    @Test
    fun `the acoustic echo canceller cannot be changed before an audio device module exists`() {
        assertFalse(voiceFactory().setHardwareAcousticEchoCancelerEnabled(false))
    }

    @Test
    fun `setHardwareAcousticEchoCancelerEnabled reports what the audio device module did`() {
        val adm = mockk<JavaAudioDeviceModule>(relaxed = true)
        every { adm.setAcousticEchoCancelerEnabled(false) } returns true
        val callFactory = voiceFactory()
        setPrivate(callFactory, "adm", adm)

        assertTrue(callFactory.setHardwareAcousticEchoCancelerEnabled(false))
        verify { adm.setAcousticEchoCancelerEnabled(false) }
    }

    @Test
    fun `the requested acoustic echo canceller state is re-applied when capture restarts`() {
        val adm = mockk<JavaAudioDeviceModule>(relaxed = true)
        every { adm.setAcousticEchoCancelerEnabled(any()) } returns true
        val callFactory = voiceFactory()
        setPrivate(callFactory, "adm", adm)

        callFactory.setHardwareAcousticEchoCancelerEnabled(false)
        callFactory.reapplyHardwareAcousticEchoCanceler()

        verify(exactly = 2) { adm.setAcousticEchoCancelerEnabled(false) }
    }

    @Test
    fun `a device that ignores the acoustic echo canceller is reported as unchanged`() {
        val adm = mockk<JavaAudioDeviceModule>(relaxed = true)
        every { adm.setAcousticEchoCancelerEnabled(any()) } returns false
        val callFactory = voiceFactory()
        setPrivate(callFactory, "adm", adm)

        assertFalse(callFactory.setHardwareAcousticEchoCancelerEnabled(false))
    }

    @Test
    fun `nothing is re-applied when the acoustic echo canceller was never changed`() {
        val adm = mockk<JavaAudioDeviceModule>(relaxed = true)
        val callFactory = voiceFactory()
        setPrivate(callFactory, "adm", adm)

        callFactory.reapplyHardwareAcousticEchoCanceler()

        verify(exactly = 0) { adm.setAcousticEchoCancelerEnabled(any()) }
    }

    @Test
    fun `setCaptureAudioSource reports what the audio device module did`() {
        val adm = mockk<JavaAudioDeviceModule>(relaxed = true)
        every { adm.audioSource } returns MediaRecorder.AudioSource.MIC
        val callFactory = voiceFactory()
        setPrivate(callFactory, "adm", adm)

        assertTrue(callFactory.setCaptureAudioSource(MediaRecorder.AudioSource.MIC))
        verify { adm.setAudioSource(MediaRecorder.AudioSource.MIC) }
    }

    @Test
    fun `setCaptureAudioSource reports false when the module restores the previous source`() {
        val adm = mockk<JavaAudioDeviceModule>(relaxed = true)
        every { adm.audioSource } returns MediaRecorder.AudioSource.VOICE_COMMUNICATION
        val callFactory = voiceFactory()
        setPrivate(callFactory, "adm", adm)

        assertFalse(callFactory.setCaptureAudioSource(MediaRecorder.AudioSource.MIC))
    }

    @Test
    fun `the capture source cannot be changed before an audio device module exists`() {
        assertFalse(voiceFactory().setCaptureAudioSource(MediaRecorder.AudioSource.MIC))
    }

    @Test
    fun `nothing is re-applied when the noise suppressor was never changed`() {
        val adm = mockk<JavaAudioDeviceModule>(relaxed = true)
        val callFactory = voiceFactory()
        setPrivate(callFactory, "adm", adm)

        callFactory.reapplyHardwareNoiseSuppressor()

        // No preference was expressed, so the builder default has to stand untouched.
        verify(exactly = 0) { adm.setNoiseSuppressorEnabled(any()) }
    }

    @Test
    fun `dispose frees the native factory without destroying the shared audio processor`() {
        val mockAudioProc = mockk<ManagedAudioProcessingFactory>(relaxed = true)
        val nativeFactory = mockk<org.webrtc.PeerConnectionFactory>(relaxed = true)
        val adm = mockk<JavaAudioDeviceModule>(relaxed = true)
        val callFactory = factoryWithProfile(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
            mockAudioProc,
        )
        setPrivate(callFactory, "factoryLazy", lazyOf(nativeFactory))
        setPrivate(callFactory, "factoryCreated", true)
        setPrivate(callFactory, "audioProcessingAttached", true)
        setPrivate(callFactory, "adm", adm)

        callFactory.dispose()

        verify(exactly = 1) { nativeFactory.dispose() }
        verify(exactly = 1) { adm.release() }
        verify(exactly = 0) { mockAudioProc.destroyNative() }
    }

    private fun setPrivate(target: StreamPeerConnectionFactory, name: String, value: Any) {
        StreamPeerConnectionFactory::class.java.getDeclaredField(name).apply {
            isAccessible = true
            set(target, value)
        }
    }
}
