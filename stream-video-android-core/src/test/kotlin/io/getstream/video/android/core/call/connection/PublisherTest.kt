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

import io.getstream.result.Result
import io.getstream.video.android.core.MediaManagerImpl
import io.getstream.video.android.core.ParticipantState
import io.getstream.video.android.core.api.SignalServerService
import io.getstream.video.android.core.call.connection.transceivers.TransceiverCache
import io.getstream.video.android.core.call.connection.transceivers.TransceiverId
import io.getstream.video.android.core.model.StreamPeerType
import io.mockk.MockKAnnotations
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.coVerifySequence
import io.mockk.every
import io.mockk.impl.annotations.RelaxedMockK
import io.mockk.just
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.runs
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.webrtc.AudioTrack
import org.webrtc.CameraEnumerationAndroid
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpParameters
import org.webrtc.RtpParameters.HeaderExtension
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import stream.video.sfu.event.VideoLayerSetting
import stream.video.sfu.event.VideoSender
import stream.video.sfu.models.AudioBitrate
import stream.video.sfu.models.AudioBitrateProfile
import stream.video.sfu.models.Codec
import stream.video.sfu.models.DegradationPreference
import stream.video.sfu.models.Error
import stream.video.sfu.models.ErrorCode
import stream.video.sfu.models.PublishOption
import stream.video.sfu.models.TrackInfo
import stream.video.sfu.models.TrackType
import stream.video.sfu.models.VideoDimension
import stream.video.sfu.signal.SetPublisherResponse
import java.lang.reflect.Constructor
import kotlin.test.assertTrue

class PublisherTest {

    //region Mocked dependencies

    @RelaxedMockK
    lateinit var mockParticipantState: ParticipantState

    @RelaxedMockK
    lateinit var mockMediaManager: MediaManagerImpl

    @RelaxedMockK
    lateinit var mockPeerConnectionFactory: StreamPeerConnectionFactory

    @RelaxedMockK
    lateinit var mockSignalServerService: SignalServerService

    @RelaxedMockK
    lateinit var mockPeerConnection: PeerConnection

    // We'll spy the Publisher so we can override or verify calls to parent methods.
    private lateinit var publisher: Publisher
    private val coroutineContext = UnconfinedTestDispatcher()
    private val testScope = TestScope(coroutineContext)
    private var rejoinInvocations = 0

    //region Example PublishOptions
    private val videoPublishOption = PublishOption(
        id = 1,
        track_type = TrackType.TRACK_TYPE_VIDEO,
        bitrate = 1_000_000,
        fps = 30,
        max_spatial_layers = 1,
        max_temporal_layers = 1,
        codec = null,
        video_dimension = VideoDimension(1280, 720),
    )

    private val audioPublishOption = PublishOption(
        id = 0,
        track_type = TrackType.TRACK_TYPE_AUDIO,
        bitrate = 128_000,
        fps = 0,
        max_spatial_layers = 1,
        max_temporal_layers = 1,
        codec = null,
        video_dimension = null,
    )
    //endregion

    //region Stubs & Mocks

    private val fakeSdpOffer = SessionDescription(SessionDescription.Type.OFFER, "fake-offer")
    private val fakeSdpAnswer = SessionDescription(SessionDescription.Type.ANSWER, "fake-answer")
    private val mockSdpOfferResult = Result.Success(fakeSdpOffer)
    private val mockTransceiverCache = spyk(TransceiverCache())

    //endregion

    @Before
    fun setUp() {
        MockKAnnotations.init(this, relaxUnitFun = true)
        rejoinInvocations = 0

        // Mock the mediaManager and peerConnectionFactory so they return mock Audio/Video tracks.
        every { mockPeerConnectionFactory.makeAudioTrack(any(), any()) } answers {
            mockk<AudioTrack>(relaxed = true) {
                every { id() } returns secondArg<String>()
                every { kind() } returns "audio"
                every { enabled() } returns true
            }
        }
        every { mockPeerConnectionFactory.makeVideoTrack(any(), any()) } answers {
            mockk<VideoTrack>(relaxed = true) {
                every { id() } returns secondArg<String>()
                every { kind() } returns "video"
                every { enabled() } returns true
            }
        }

        // Stub out the PeerConnection, e.g. do nothing on close().
        every { mockPeerConnection.close() } just runs

        // Mock mediaManager.microphone.audioBitrateProfile.value to avoid extra mock interactions
        // that interfere with coVerifySequence verification
        every { mockMediaManager.microphone.audioBitrateProfile.value } returns
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED

        // Construct a "real" Publisher but spy it, so we can mock or verify inherited calls.
        publisher = spyk(
            Publisher(
                mediaManager = mockMediaManager,
                peerConnectionFactory = mockPeerConnectionFactory,
                publishOptions = listOf(videoPublishOption, audioPublishOption),
                coroutineScope = testScope,
                type = StreamPeerType.PUBLISHER,
                mediaConstraints = MediaConstraints(),
                onStreamAdded = null,
                onNegotiationNeeded = { _, _ -> },
                onIceCandidate = null,
                maxBitRate = 1_500_000,
                sfuClient = mockSignalServerService,
                sessionId = "session-id",
                rejoin = { rejoinInvocations++ },
                tracer = mockk(relaxed = true),
                fastReconnect = {},
                transceiverCache = mockTransceiverCache,
            ),
        ) {
            every { connection } returns mockPeerConnection
        }

        // Mock the parent's createOffer so it returns a known Result<SessionDescription>.
        every { publisher["createOffer"](any<MediaConstraints>()) } returns mockSdpOfferResult

        // Also mock setLocalDescription & setRemoteDescription in the parent class
        justRun { publisher["setLocalDescription"](any<SessionDescription>()) }
        justRun { publisher["setRemoteDescription"](any<SessionDescription>()) }

        // Mock the SFU server's setPublisher call to return a "successful" answer
        coEvery { mockSignalServerService.setPublisher(any()) } returns SetPublisherResponse(
            sdp = fakeSdpAnswer.description,
            error = null,
        )
    }

    //region Tests
    @Test
    fun `publishStream adds a new track if there is none`() = runTest {
        // Mock a transceiver for the video option
        val mockTransceiver = mockk<RtpTransceiver>(relaxed = true)
        val mockSender = mockk<RtpSender>(relaxed = true)
        every { mockTransceiver.sender } returns mockSender
        every { mockTransceiverCache.get(videoPublishOption) } returns mockTransceiver
        every { mockSender.track() } returns null

        val resultTrack = publisher.publishStream("", TrackType.TRACK_TYPE_VIDEO)

        coVerify {
            // Verify new track is set to the sender
            mockSender.setTrack(any(), true)
        }

        // Verify track is returned by the publishStream
        assertNotNull(resultTrack)
    }

    @Test
    fun `publishStream with no matching option logs an error and does nothing`() = runTest {
        // There's no matching PublishOption for SCREEN_SHARE in the list
        publisher.publishStream("", TrackType.TRACK_TYPE_SCREEN_SHARE)

        verify(exactly = 0) { publisher.addTransceiver(any(), any(), any(), any()) }
    }

    @Test
    fun `publishStream for a valid video track calls addTransceiver`() = runTest {
        publisher.publishStream("", TrackType.TRACK_TYPE_VIDEO)

        // Should call addTransceiver at least once for the video option
        verify(atLeast = 1) {
            publisher.addTransceiver(any(), any(), any(), videoPublishOption)
        }
    }

    @Test
    fun `unpublishStream stops and disposes matching transceiver`() = runTest {
        // We'll manually publish an AUDIO transceiver
        publisher.publishStream(
            "",
            trackType = TrackType.TRACK_TYPE_AUDIO,
        )

        // Now unpublish it:
        publisher.unpublishStream(TrackType.TRACK_TYPE_AUDIO)

        // The peerConnection's transceiver should have been created, then stopped & disposed
        // We'll check that we actually "stop" a transceiver on unpublish
        // Since addTransceiver is a private call, we can verify the logs or final state
        // or use your real logic to ensure it's removed from the cache, etc.

        // Just to confirm logic, check we are no longer "publishing" that type
        assertFalse(publisher.isPublishing(TrackType.TRACK_TYPE_AUDIO))
    }

    @Test
    fun `extractMid returns transceiver MID if present, else uses index`() = runTest {
        val mockTransceiver = mockk<RtpTransceiver>(relaxed = true)
        every { mockTransceiver.mid } returns "my-mid"
        val result = publisher.extractMid(mockTransceiver, 5, "fake-sdp")
        assertEquals("my-mid", result)

        // If mid is null, it should fallback to the index
        every { mockTransceiver.mid } returns null
        val fallback = publisher.extractMid(mockTransceiver, 5, "fake-sdp")
        assertEquals("5", fallback)
    }

    @Test
    fun `onRenegotiationNeeded calls negotiate after delay`() = runTest(coroutineContext) {
        // When
        publisher.onRenegotiationNeeded()
        advanceTimeBy(600)

        // Then
        coVerify { publisher.negotiate(any()) }
    }

    @Test
    fun `negotiate skips setPublisher when no tracks are announced`() = runTest(coroutineContext) {
        every { publisher.getAnnouncedTracks(any(), any()) } returns emptyList()

        publisher.negotiate()

        coVerify(exactly = 0) { mockSignalServerService.setPublisher(any()) }
    }

    @Test
    fun `getAnnouncedTracks includes video layers and unmuted when track is enabled but not LIVE`() {
        val mockVideoTrack = mockk<VideoTrack>(relaxed = true) {
            every { id() } returns "video-1"
            every { kind() } returns "video"
            every { isDisposed } returns false
            every { state() } returns MediaStreamTrack.State.ENDED
            every { enabled() } returns true
        }
        val mockSender = mockk<RtpSender>(relaxed = true) {
            every { track() } returns mockVideoTrack
        }
        val mockTransceiver = mockk<RtpTransceiver>(relaxed = true) {
            every { sender } returns mockSender
            every { mid } returns "0"
        }
        every { mockTransceiverCache.items() } returns listOf(
            TransceiverId(videoPublishOption, mockTransceiver),
        )
        every { mockTransceiverCache.indexOf(videoPublishOption) } returns 0
        every { mockTransceiverCache.getLayers(videoPublishOption) } returns null

        val announced = publisher.getAnnouncedTracks(null, null)

        assertEquals(1, announced.size)
        // Not LIVE yet is the capturer still starting, not a mute. Announcing muted=true here
        // sticks on the SFU after the earlier updateMuteStates(unmuted).
        assertFalse(announced[0].muted)
        assertTrue(announced[0].layers.isNotEmpty())
    }

    @Test
    fun `getAnnouncedTracks announces a disabled track as muted even when it is LIVE`() {
        val mockVideoTrack = mockk<VideoTrack>(relaxed = true) {
            every { id() } returns "video-1"
            every { kind() } returns "video"
            every { isDisposed } returns false
            every { state() } returns MediaStreamTrack.State.LIVE
            every { enabled() } returns false
        }
        val mockSender = mockk<RtpSender>(relaxed = true) {
            every { track() } returns mockVideoTrack
        }
        val mockTransceiver = mockk<RtpTransceiver>(relaxed = true) {
            every { sender } returns mockSender
            every { mid } returns "0"
        }
        every { mockTransceiverCache.items() } returns listOf(
            TransceiverId(videoPublishOption, mockTransceiver),
        )
        every { mockTransceiverCache.indexOf(videoPublishOption) } returns 0
        every { mockTransceiverCache.getLayers(videoPublishOption) } returns null

        val announced = publisher.getAnnouncedTracks(null, null)

        assertEquals(1, announced.size)
        assertTrue(announced[0].muted)
    }

    @Test
    fun `SetPublisher validation failure rejoins`() = runTest(coroutineContext) {
        every { publisher.getAnnouncedTracks(any(), any()) } returns listOf(
            TrackInfo(
                track_id = "video-1",
                track_type = TrackType.TRACK_TYPE_VIDEO,
                mid = "0",
                muted = false,
                layers = listOf(
                    stream.video.sfu.models.VideoLayer(
                        rid = "f",
                        video_dimension = VideoDimension(1280, 720),
                        bitrate = 1_000_000,
                        fps = 30,
                    ),
                ),
                publish_option_id = videoPublishOption.id,
            ),
        )
        coEvery { publisher.setLocalDescription(any()) } returns Result.Success(Unit)
        coEvery { publisher.setRemoteDescription(any()) } returns Result.Success(Unit)
        coEvery { mockSignalServerService.setPublisher(any()) } returns SetPublisherResponse(
            sdp = "",
            error = Error(
                code = ErrorCode.ERROR_CODE_REQUEST_VALIDATION_FAILED,
                message = "Invalid SetPublisher request",
                should_retry = false,
            ),
        )

        publisher.negotiate(source = "test")

        coVerify(exactly = 1) { mockSignalServerService.setPublisher(any()) }
        coVerify(exactly = 0) { publisher.setRemoteDescription(any()) }
        assertEquals(1, rejoinInvocations)
    }

    @Test
    fun `iceRestart SetPublisher error clears isIceRestarting so later negotiate runs`() = runTest(
        coroutineContext,
    ) {
        every { publisher.getAnnouncedTracks(any(), any()) } returns listOf(
            TrackInfo(
                track_id = "video-1",
                track_type = TrackType.TRACK_TYPE_VIDEO,
                mid = "0",
                muted = false,
                layers = listOf(
                    stream.video.sfu.models.VideoLayer(
                        rid = "f",
                        video_dimension = VideoDimension(1280, 720),
                        bitrate = 1_000_000,
                        fps = 30,
                    ),
                ),
                publish_option_id = videoPublishOption.id,
            ),
        )
        coEvery { publisher.setLocalDescription(any()) } returns Result.Success(Unit)
        coEvery { publisher.setRemoteDescription(any()) } returns Result.Success(Unit)
        coEvery { mockSignalServerService.setPublisher(any()) } returnsMany listOf(
            SetPublisherResponse(
                sdp = "",
                error = Error(
                    code = ErrorCode.ERROR_CODE_PARTICIPANT_NOT_FOUND,
                    message = "participant not found",
                    should_retry = false,
                ),
            ),
            SetPublisherResponse(
                sdp = fakeSdpAnswer.description,
                error = null,
            ),
        )

        publisher.negotiate(source = "ice-restart", iceRestart = true)
        assertEquals(0, rejoinInvocations)

        // Without finally clearing isIceRestarting, this second call would no-op.
        publisher.negotiate(source = "after-ice-restart-error")

        coVerify(exactly = 2) { mockSignalServerService.setPublisher(any()) }
    }

    @Test
    fun `close with stopTracks = true stops publishing and closes connection`() = runTest {
        val mockVideoTrack = mockk<VideoTrack>(relaxed = true) {
            every { kind() } returns "video"
        }
        val mockTransceiver = mockk<RtpTransceiver>(relaxed = true)
        every { mockPeerConnection.addTransceiver(mockVideoTrack, any()) } returns mockTransceiver
        every { mockTransceiverCache.items() } returns listOf(
            TransceiverId(videoPublishOption, mockTransceiver),
        )

        // Publish
        publisher.publishStream("", TrackType.TRACK_TYPE_VIDEO)

        publisher.close(stopTracks = true)
        verify { mockPeerConnection.close() }
        assertFalse(publisher.isPublishing(TrackType.TRACK_TYPE_VIDEO))
    }

    @Test
    fun `currentOptions returns the publishOptions from transceiverCache`() = runTest {
        // 1) Verify that initially, currentOptions is empty (assuming we haven't published any track).
        assertTrue(
            publisher.currentOptions().isEmpty(),
            "Expected currentOptions() to be empty before any track is published.",
        )

        // 2) Mock a video track & transceiver so that a transceiver is created when we publish.
        val mockVideoTrack = mockk<VideoTrack>(relaxed = true) {
            every { kind() } returns "video"
        }
        val mockTransceiver = mockk<RtpTransceiver>(relaxed = true)
        // Ensure that when we publish the video track, the Publisher calls addTransceiver(...) on the PeerConnection,
        // and we return `mockTransceiver`.
        every {
            mockPeerConnection.addTransceiver(
                mockVideoTrack,
                any<RtpTransceiver.RtpTransceiverInit>(),
            )
        } returns mockTransceiver

        // 3) Publish the video track
        publisher.publishStream("", TrackType.TRACK_TYPE_VIDEO)

        // 4) Now check currentOptions()
        val options = publisher.currentOptions()
        // If you only have the one video PublishOption in the list, then we expect exactly one item in currentOptions.
        // If you have both audio & video options in `publisher.publishOptions`,
        // and you only published video, it might still only list the video option in the transceiver cache.
        assertEquals(
            "After publishing video, expected exactly one PublishOption in currentOptions().",
            1,
            options.size,
        )

        // 5) Ensure the returned option matches the expected one (videoPublishOption, for instance).
        // If your publisher has multiple PublishOptions, make sure you check for the correct one:
        val publishedOption = options.first()
        assertEquals(
            "Expected the track_type in currentOptions() to be VIDEO.",
            TrackType.TRACK_TYPE_VIDEO,
            publishedOption.track_type,
        )
    }

    @Test
    fun `syncPublishOptions adds missing transceivers and removes extra ones`() = runTest {
        // First: mock a video track & transceiver
        val mockVideoTrack = mockk<VideoTrack>(relaxed = true) {
            every { kind() } returns "video"
        }
        val mockAudioTrack = mockk<AudioTrack>(relaxed = true) {
            every { kind() } returns "audio"
        }

        val mockAudioTransceiver = mockk<RtpTransceiver>(relaxed = true) {
            every {
                this@mockk.sender.track()
            } returns mockAudioTrack
        }
        val mockTransceiver = mockk<RtpTransceiver>(relaxed = true) {
            every { this@mockk.sender.track() } returns mockVideoTrack
        }
        every { mockPeerConnection.addTransceiver(mockVideoTrack, any()) } returns mockTransceiver
        every {
            mockPeerConnection.addTransceiver(
                mockAudioTrack,
                any(),
            )
        } returns mockAudioTransceiver

        // Publish the video track
        publisher.publishStream("", TrackType.TRACK_TYPE_VIDEO)
        // Publish the audio track
        publisher.publishStream("", TrackType.TRACK_TYPE_AUDIO)
        coVerifySequence {
            // Video
            mockPeerConnection.addTransceiver(any<VideoTrack>(), any())
            // Audio
            mockPeerConnection.addTransceiver(any<AudioTrack>(), any())
        }

        val initialOptions = publisher.currentOptions()
        assertEquals(2, initialOptions.size)

        val newPublishOptions = initialOptions + videoPublishOption.copy(id = 99)

        assertEquals(3, newPublishOptions.size)
        publisher.syncPublishOptions(
            captureFormat = CameraEnumerationAndroid.CaptureFormat(
                1280,
                720,
                24,
                30,
            ),
            newPublishOptions,
        )

        coVerify {
            publisher.addTransceiver(any(), any(), any(), videoPublishOption)
        }

        val newPublishOptions2 = newPublishOptions - videoPublishOption
        publisher.syncPublishOptions(
            captureFormat = CameraEnumerationAndroid.CaptureFormat(
                1280,
                720,
                24,
                30,
            ),
            newPublishOptions2,
        )
        assertEquals(2, newPublishOptions2.size)
        coVerifyOrder {
            mockTransceiverCache.remove(videoPublishOption)
        }
    }

    /**
     * Bug #1: the cleanup loop in [Publisher.syncPublishOptions] used to compare the cache against
     * itself, so every transceiver was stopped/disposed on each ChangePublishOptions event. This
     * asserts that transceivers whose options are still requested are left untouched.
     */
    @Test
    fun `syncPublishOptions keeps transceivers whose options are still requested`() =
        runTest(coroutineContext) {
            val liveVideoTrack = mockk<VideoTrack>(relaxed = true) {
                every { kind() } returns "video"
                every { enabled() } returns true
                every { isDisposed } returns false
            }
            val liveAudioTrack = mockk<AudioTrack>(relaxed = true) {
                every { kind() } returns "audio"
                every { enabled() } returns true
                every { isDisposed } returns false
            }
            val videoTransceiver = mockk<RtpTransceiver>(relaxed = true) {
                every { sender.track() } returns liveVideoTrack
            }
            val audioTransceiver = mockk<RtpTransceiver>(relaxed = true) {
                every { sender.track() } returns liveAudioTrack
            }
            every {
                mockPeerConnection.addTransceiver(any<MediaStreamTrack>(), any())
            } returns videoTransceiver andThen audioTransceiver

            publisher.publishStreamInternal("stream-1", TrackType.TRACK_TYPE_VIDEO)
            publisher.publishStreamInternal("stream-1", TrackType.TRACK_TYPE_AUDIO)
            assertEquals(2, mockTransceiverCache.items().size)

            // Re-send the SAME options that are already active (both still requested).
            publisher.syncPublishOptions(
                captureFormat = CameraEnumerationAndroid.CaptureFormat(1280, 720, 24, 30),
                publishOptions = listOf(videoPublishOption, audioPublishOption),
            )

            // Nothing should have been torn down or removed.
            verify(exactly = 0) { videoTransceiver.stop() }
            verify(exactly = 0) { videoTransceiver.dispose() }
            verify(exactly = 0) { audioTransceiver.stop() }
            verify(exactly = 0) { audioTransceiver.dispose() }
            verify(exactly = 0) { mockTransceiverCache.remove(videoPublishOption) }
            verify(exactly = 0) { mockTransceiverCache.remove(audioPublishOption) }
            assertEquals(2, mockTransceiverCache.items().size)
        }

    @Test
    fun `syncPublishOptions adds a new option when the track is enabled but not LIVE`() {
        val endedTrack = mockk<VideoTrack>(relaxed = true) {
            every { kind() } returns "video"
            every { state() } returns MediaStreamTrack.State.ENDED
            every { enabled() } returns true
            every { isDisposed } returns false
        }
        val existingTransceiver = mockk<RtpTransceiver>(relaxed = true) {
            every { sender.track() } returns endedTrack
        }
        mockTransceiverCache.add(videoPublishOption, existingTransceiver)
        every {
            mockPeerConnection.addTransceiver(any<MediaStreamTrack>(), any())
        } returns mockk(relaxed = true)

        val newOption = videoPublishOption.copy(id = 99)
        publisher.syncPublishOptions(null, listOf(videoPublishOption, newOption))

        verify(exactly = 1) { publisher.addTransceiver(any(), any(), any(), newOption) }
        verify(exactly = 0) { publisher.addTransceiver(any(), any(), any(), videoPublishOption) }
    }

    @Test
    fun `syncPublishOptions does not add a transceiver when the published track is disabled`() {
        val mutedTrack = mockk<VideoTrack>(relaxed = true) {
            every { kind() } returns "video"
            every { enabled() } returns false
            every { isDisposed } returns false
        }
        val existingTransceiver = mockk<RtpTransceiver>(relaxed = true) {
            every { sender.track() } returns mutedTrack
        }
        mockTransceiverCache.add(videoPublishOption, existingTransceiver)

        val newOption = videoPublishOption.copy(id = 99)
        publisher.syncPublishOptions(null, listOf(videoPublishOption, newOption))

        verify(exactly = 0) { publisher.addTransceiver(any(), any(), any(), any()) }
    }

    /**
     * Bug #2: when the sender can't be reused, [Publisher.publishStreamInternal] falls back to a new
     * transceiver. It used to drop the old one from the cache without stopping it, leaving a live
     * sendonly m-line that SetPublisher.tracks never announces -> SFU force-rejoins. This asserts the
     * old transceiver is now stopped (but not disposed on the live PC), and exactly one transceiver
     * remains announced.
     */
    @Test
    fun `publishStreamInternal fallback stops the orphaned transceiver`() =
        runTest(coroutineContext) {
            val senderA = mockk<RtpSender>(relaxed = true)
            val senderB = mockk<RtpSender>(relaxed = true)
            val transceiverA = mockk<RtpTransceiver>(relaxed = true) {
                every { sender } returns senderA
            }
            val transceiverB = mockk<RtpTransceiver>(relaxed = true) {
                every { sender } returns senderB
            }
            every {
                mockPeerConnection.addTransceiver(any<MediaStreamTrack>(), any())
            } returns transceiverA andThen transceiverB

            // First publish creates & caches transceiver A.
            publisher.publishStreamInternal("stream-1", TrackType.TRACK_TYPE_VIDEO)
            assertEquals(1, mockTransceiverCache.items().size)

            // Arrange the failure that drops us into the fallback: A's track is disposed and setTrack throws.
            val disposedTrack = mockk<VideoTrack>(relaxed = true) {
                every { isDisposed } returns true
                every { kind() } returns "video"
            }
            every { senderA.track() } returns disposedTrack
            every { senderA.setTrack(any(), any()) } throws RuntimeException("sender failure")

            // B is healthy so it stays announced.
            every { senderB.track() } returns mockk<VideoTrack>(relaxed = true) {
                every { isDisposed } returns false
                every { kind() } returns "video"
                every { id() } returns "track-B"
            }

            publisher.publishStreamInternal("stream-1", TrackType.TRACK_TYPE_VIDEO)

            // Old transceiver A is stopped (the fix) so its m-line goes inactive; it is NOT disposed
            // because the PeerConnection is live and owns it (disposing mid-session crashes native WebRTC).
            verify(exactly = 1) { transceiverA.stop() }
            verify(exactly = 0) { transceiverA.dispose() }
            // Exactly one live transceiver remains, and it's B.
            assertEquals(1, mockTransceiverCache.items().size)
            assertEquals(transceiverB, mockTransceiverCache.get(videoPublishOption))
        }

    /**
     * Bug #3: [Publisher.addTransceiver] caches by [track_type, publish_option_id], so adding a second
     * transceiver for the same tuple used to silently overwrite the cache entry and strand the old
     * transceiver on the PeerConnection (an orphaned m-line). This asserts the guard stops any
     * pre-existing transceiver before adding the new one (without disposing it on the live PC).
     */
    @Test
    fun `addTransceiver stops existing transceiver for the same publish option before adding`() =
        runTest(coroutineContext) {
            val liveTrack = mockk<VideoTrack>(relaxed = true) {
                every { kind() } returns "video"
                every { enabled() } returns true
                every { isDisposed } returns false
            }
            val existingTransceiver = mockk<RtpTransceiver>(relaxed = true) {
                every { sender.track() } returns liveTrack
            }
            mockTransceiverCache.add(videoPublishOption, existingTransceiver)

            val newTransceiver = mockk<RtpTransceiver>(relaxed = true)
            every {
                mockPeerConnection.addTransceiver(any<MediaStreamTrack>(), any())
            } returns newTransceiver

            val newTrack = mockk<VideoTrack>(relaxed = true) {
                every { kind() } returns "video"
                every { id() } returns "new-track"
            }
            publisher.addTransceiver(
                streamIdList = listOf("stream-1"),
                captureFormat = CameraEnumerationAndroid.CaptureFormat(1280, 720, 24, 30),
                track = newTrack,
                publishOption = videoPublishOption,
            )

            // The stale transceiver is stopped (m-line goes inactive) and replaced by the new one.
            // It is NOT disposed on the live PeerConnection — that would be a native use-after-free.
            verify(exactly = 1) { existingTransceiver.stop() }
            verify(exactly = 0) { existingTransceiver.dispose() }
            assertEquals(newTransceiver, mockTransceiverCache.get(videoPublishOption))
        }

    @Test
    fun `getTrackType returns the correct track type if found`() = runTest {
        // 1) Mock a video track with a specific ID
        val mockVideoTrack = mockk<VideoTrack>(relaxed = true) {
            every { kind() } returns "video"
            every { id() } returns "my-video-track-id" // Important for the test
        }

        // 2) Mock the transceiver that will be added to the cache
        val mockTransceiver = mockk<RtpTransceiver>(relaxed = true)
        every {
            mockPeerConnection.addTransceiver(
                mockVideoTrack,
                any<RtpTransceiver.RtpTransceiverInit>(),
            )
        } returns mockTransceiver
        every {
            mockTransceiverCache.items()
        } returns listOf(TransceiverId(videoPublishOption, mockTransceiver))
        every { mockTransceiver.sender.track() } returns mockVideoTrack

        // 3) Publish the track
        publisher.publishStream("", TrackType.TRACK_TYPE_VIDEO)

        // 4) Now check that getTrackType returns VIDEO for "my-video-track-id"
        val foundType = publisher.getTrackType("my-video-track-id")
        assertEquals(
            "Expected getTrackType to return VIDEO for the known track ID.",
            TrackType.TRACK_TYPE_VIDEO,
            foundType,
        )

        // 5) Verify that a non-existent ID returns null
        val unknownType = publisher.getTrackType("non-existent-track-id")
        assertNull(
            "Expected getTrackType to return null for an unknown track ID.",
            unknownType,
        )
    }

    @Test
    fun `changePublishQuality updates transceiver parameters`() = runTest {
        val videoTrack = mockk<VideoTrack>(relaxed = true) {
            every { kind() } returns "video"
            every { id() } returns "video-id"
        }
        val parameters = mockk<RtpParameters>(relaxed = true)
        val encodings = listOf(
            RtpParameters.Encoding(
                "r0",
                true,
                1.0,
            ),
            RtpParameters.Encoding(
                "r1",
                true,
                2.0,
            ),
        )
        val mockTransceiver = mockk<RtpTransceiver>(relaxed = true)
        val mockSender = mockk<RtpSender>(relaxed = true)
        every { mockTransceiver.sender } returns mockSender
        every { mockTransceiverCache.get(videoPublishOption) } returns mockTransceiver
        every { mockPeerConnection.addTransceiver(videoTrack, any()) } returns mockTransceiver

        publisher.publishStream("", TrackType.TRACK_TYPE_VIDEO)

        val newSender = VideoSender(
            track_type = TrackType.TRACK_TYPE_VIDEO,
            codec = Codec(96, "VP9"),
            publish_option_id = videoPublishOption.id,
            layers = listOf(
                VideoLayerSetting(
                    name = "r0",
                    active = true,
                    max_framerate = 30,
                    scale_resolution_down_by = 1.0f,
                    max_bitrate = 600_000,
                    scalability_mode = "L3T3",
                ),
                VideoLayerSetting(
                    name = "r1",
                    active = true,
                    max_framerate = 15,
                    scale_resolution_down_by = 2.0f,
                    max_bitrate = 300_000,
                    scalability_mode = "L3T2",
                ),
            ),
        )

        publisher.changePublishQuality(newSender)

        coVerify {
            mockTransceiverCache.get(videoPublishOption)
        }
        // Note: Difficult to mock parameters with mockk
    }

    @Test
    fun `getAnnouncedTracks returns track info for each live transceiver`() = runTest {
        val videoTrack = mockk<VideoTrack>(relaxed = true) {
            every { kind() } returns "video"
            every { id() } returns "video-id-123"
        }
        val audioTrack = mockk<AudioTrack>(relaxed = true) {
            every { kind() } returns "audio"
            every { id() } returns "audio-id-456"
        }
        val videoTransceiver = mockk<RtpTransceiver>(relaxed = true)
        val audioTransceiver = mockk<RtpTransceiver>(relaxed = true)
        every { mockPeerConnection.addTransceiver(videoTrack, any()) } returns videoTransceiver
        every { mockPeerConnection.addTransceiver(audioTrack, any()) } returns audioTransceiver
        every { mockTransceiverCache.items() } returns listOf(
            TransceiverId(videoPublishOption, videoTransceiver),
            TransceiverId(audioPublishOption, audioTransceiver),
        )

        publisher.publishStream("", TrackType.TRACK_TYPE_VIDEO)
        publisher.publishStream("", TrackType.TRACK_TYPE_AUDIO)

        val announced = publisher.getAnnouncedTracks(null)
        assertEquals("Expected two announced tracks", 2, announced.size)
    }

    @Test
    fun `publishStream re-enables a disabled track`() = testScope.runTest {
        val mockVideoTrack = mockk<VideoTrack>(relaxed = true) {
            every { kind() } returns "video"
            every { enabled() } returns false
        }
        val mockTransceiver = mockk<RtpTransceiver>(relaxed = true)
        every { mockTransceiverCache.items() } returns listOf(
            TransceiverId(videoPublishOption, mockTransceiver),
        )
        every { mockTransceiver.sender } returns mockk(relaxed = true) {
            every { track() } returns mockVideoTrack
        }
        every { mockTransceiverCache.get(videoPublishOption) } returns mockTransceiver
        val track = publisher.publishStreamInternal("", TrackType.TRACK_TYPE_VIDEO)

        // Ensure track was enabled
        coVerify { mockVideoTrack.setEnabled(true) }
        // Ensure no transceiver was added if transceiver exists for publish option
        coVerify(exactly = 0) { publisher.addTransceiver(any(), any(), any(), videoPublishOption) }
    }

    @Test
    fun `replaceAudioTrack moves the audio sender over without taking ownership`() = runTest {
        val mockSender = mockk<RtpSender>(relaxed = true)
        every { mockSender.setTrack(any(), any()) } returns true
        val mockTransceiver = mockk<RtpTransceiver>(relaxed = true) {
            every { sender } returns mockSender
        }
        every {
            mockTransceiverCache.getByTrackType(TrackType.TRACK_TYPE_AUDIO)
        } returns listOf(mockTransceiver)
        val newTrack = mockk<MediaStreamTrack>(relaxed = true)

        assertTrue(publisher.replaceAudioTrack(newTrack))

        // takeOwnership must be false: MediaManagerImpl owns and disposes the audio track, and a
        // sender that also owned it would dispose the replaced track behind our back.
        coVerify { mockSender.setTrack(newTrack, false) }
        coVerify(exactly = 0) { mockSender.setTrack(any(), true) }
    }

    @Test
    fun `replaceAudioTrack reports false when no audio is being published`() = runTest {
        every {
            mockTransceiverCache.getByTrackType(TrackType.TRACK_TYPE_AUDIO)
        } returns emptyList()

        assertFalse(publisher.replaceAudioTrack(mockk(relaxed = true)))
    }

    /** A sender whose parameters carry one encoding, which is the audio case. */
    private fun audioSenderWith(
        parameters: RtpParameters,
        accepts: Boolean,
    ): RtpSender = mockk(relaxed = true) {
        every { this@mockk.parameters } returns parameters
        every { setParameters(any()) } returns accepts
    }

    /**
     * `RtpParameters.encodings` is a public field, so it cannot be stubbed — the real object is
     * built through the same reflection helper the publish-quality tests use.
     */
    private fun singleEncodingParameters(): RtpParameters =
        buildRtpParams(rid = null, active = true, maxBitrate = 64_000)

    private fun publishingAudioThrough(sender: RtpSender) {
        val transceiver = mockk<RtpTransceiver>(relaxed = true) {
            every { this@mockk.sender } returns sender
        }
        every {
            mockTransceiverCache.getByTrackType(TrackType.TRACK_TYPE_AUDIO)
        } returns listOf(transceiver)
    }

    @Test
    fun `setAudioMaxBitrate applies the ceiling to every encoding`() = runTest {
        val params = singleEncodingParameters()
        val sender = audioSenderWith(params, accepts = true)
        publishingAudioThrough(sender)

        assertTrue(publisher.setAudioMaxBitrate(128_000))

        assertEquals(128_000, params.encodings.single().maxBitrateBps)
        coVerify { sender.setParameters(params) }
    }

    @Test
    fun `setAudioMaxBitrate reports false when WebRTC rejects the parameters`() = runTest {
        val sender = audioSenderWith(singleEncodingParameters(), accepts = false)
        publishingAudioThrough(sender)

        // Reporting success here would tell AudioProfileResult the bitrate stage applied while the
        // encoder is still on the old ceiling — the half-applied switch the result type exists to
        // surface.
        assertFalse(publisher.setAudioMaxBitrate(128_000))
    }

    @Test
    fun `setAudioMaxBitrate reports false when no audio is being published`() = runTest {
        every {
            mockTransceiverCache.getByTrackType(TrackType.TRACK_TYPE_AUDIO)
        } returns emptyList()

        assertFalse(publisher.setAudioMaxBitrate(128_000))
    }

    @Test
    fun `hasLiveAudioSender is false when no audio is being published`() = runTest {
        every {
            mockTransceiverCache.getByTrackType(TrackType.TRACK_TYPE_AUDIO)
        } returns emptyList()

        assertFalse(publisher.hasLiveAudioSender())
    }

    @Test
    fun `hasLiveAudioSender is true when an audio sender exists`() = runTest {
        publishingAudioThrough(audioSenderWith(singleEncodingParameters(), accepts = true))

        assertTrue(publisher.hasLiveAudioSender())
    }

    @Test
    fun `audioMaxBitrate reads the ceiling off the live sender`() = runTest {
        publishingAudioThrough(
            audioSenderWith(
                buildRtpParams(rid = null, active = true, maxBitrate = 128_000),
                accepts = true,
            ),
        )

        assertEquals(128_000, publisher.audioMaxBitrate())
    }

    @Test
    fun `audioMaxBitrate is null when nothing is publishing audio`() = runTest {
        every {
            mockTransceiverCache.getByTrackType(TrackType.TRACK_TYPE_AUDIO)
        } returns emptyList()

        assertNull(publisher.audioMaxBitrate())
    }

    @Test
    fun `negotiatedAudioBitrate reports what the SFU asked for at join`() = runTest {
        // The value to restore when a mid-call switch to music is undone, rather than a guess.
        assertEquals(128_000, publisher.negotiatedAudioBitrate())
    }

    @Test
    fun `negotiatedAudioBitrate is null when the publisher carries no audio option`() = runTest {
        val videoOnly = buildPublisher(listOf(videoPublishOption))

        assertNull(videoOnly.negotiatedAudioBitrate())
    }

    @Test
    fun `audioBitrateFor returns the bitrate the SFU offers for the profile`() = runTest {
        val withProfiles = buildPublisher(
            listOf(
                audioPublishOption.copy(
                    audio_bitrate_profiles = listOf(
                        AudioBitrate(
                            profile = AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
                            bitrate = 64_000,
                        ),
                        AudioBitrate(
                            profile = AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
                            bitrate = 128_000,
                        ),
                    ),
                ),
            ),
        )

        assertEquals(
            128_000,
            withProfiles.audioBitrateFor(
                AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
            ),
        )
    }

    @Test
    fun `audioBitrateFor is null when the server named none for the profile`() = runTest {
        // A zero is the proto default for a field the server left out, not an offer of no
        // bitrate — treating it as one would ask the encoder for nothing.
        val zeroed = buildPublisher(
            listOf(
                audioPublishOption.copy(
                    audio_bitrate_profiles = listOf(
                        AudioBitrate(
                            profile = AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY,
                            bitrate = 0,
                        ),
                    ),
                ),
            ),
        )

        assertNull(
            zeroed.audioBitrateFor(AudioBitrateProfile.AUDIO_BITRATE_PROFILE_MUSIC_HIGH_QUALITY),
        )
        assertNull(
            zeroed.audioBitrateFor(
                AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
            ),
        )
    }
    //endregion

    // change publish quality region
    @Test
    fun `changePublishQuality does nothing if sender is null`() = runTest {
        // Given
        every { mockTransceiverCache.get(any()) } returns null
        val videoSender = VideoSender(
            track_type = TrackType.TRACK_TYPE_VIDEO,
            codec = Codec(96, "VP8"),
            layers = listOf(),
        )

        // When
        publisher.changePublishQuality(videoSender)

        // Then
        coVerify(exactly = 0) { publisher.updateEncodings(any(), any(), any()) }
    }

    @Test
    fun `changePublishQuality does not do an update if encodings is empty`() = runTest {
        // Given
        val mockRtpSender = mockk<RtpSender>(relaxed = true)
        val mockParams = buildEmptyEncodingParameters(
            rid = "",
            active = true,
            maxFramerate = 30,
            maxBitrate = 300_000,
            scaleResolutionDownBy = 1.0,
            scalabilityMode = "L3T2",
        )
        every { mockRtpSender.parameters } returns mockParams
        val mockTransceiver = mockk<TransceiverId>(relaxed = true)
        every { mockTransceiver.transceiver.sender } returns mockRtpSender
        every { mockTransceiverCache.get(any()) } returns mockTransceiver.transceiver
        val videoSender = VideoSender(
            track_type = TrackType.TRACK_TYPE_VIDEO,
            codec = Codec(96, "VP8"),
            layers = listOf(),
        )

        // When
        publisher.changePublishQuality(videoSender)

        // Then
        coVerify(exactly = 0) { publisher.updateEncodings(any(), any(), any()) }
    }

    @Test
    fun `changePublishQuality same settings no change and does not set parameters`() = runTest {
        // Given
        val mockRtpSender = mockk<RtpSender>(relaxed = true)
        val singleEnc = buildRtpParams(
            rid = "f",
            active = true,
            maxFramerate = 30,
            scaleResolutionDownBy = 1.0,
            scalabilityMode = "L3T2",
            codec = vp9Codec(),
            maxBitrate = 300_000,
        )
        every { mockRtpSender.parameters } returns singleEnc
        val mockTransceiver = mockk<TransceiverId>(relaxed = true)
        every { mockTransceiver.transceiver.sender } returns mockRtpSender
        every { mockTransceiverCache.get(any()) } returns mockTransceiver.transceiver
        val matchingLayer = VideoLayerSetting(
            name = "f",
            active = true,
            max_framerate = 30,
            scale_resolution_down_by = 1.0f,
            max_bitrate = 300_000,
            scalability_mode = "L3T2",
        )
        val videoSender = VideoSender(
            track_type = TrackType.TRACK_TYPE_VIDEO,
            codec = Codec(98, "VP9", clock_rate = 9000, fmtp = ""),
            layers = listOf(matchingLayer),
        )

        // When
        publisher.changePublishQuality(videoSender)

        // Then
        coVerify(exactly = 0) { mockRtpSender.setParameters(any()) }
    }

    @Test
    fun `changePublishQuality single encoding picks first layer if rid missing`() = runTest {
        // Given
        val mockRtpSender = mockk<RtpSender>(relaxed = true)
        val singleEnc = buildRtpParams(
            rid = "",
            active = true,
            maxBitrate = 300_000,
        )
        every { mockRtpSender.parameters } returns singleEnc
        val mockTransceiver = mockk<TransceiverId>(relaxed = true)
        every { mockTransceiver.transceiver.sender } returns mockRtpSender
        every { mockTransceiverCache.get(any()) } returns mockTransceiver.transceiver
        val layer = VideoLayerSetting(
            name = "someRid",
            active = true,
            max_framerate = 15,
            scale_resolution_down_by = 2.0f,
            max_bitrate = 300_000,
            scalability_mode = "L3T2",
        )
        val videoSender = VideoSender(
            track_type = TrackType.TRACK_TYPE_VIDEO,
            codec = Codec(100, "VP9"),
            layers = listOf(layer),
        )

        // When
        every { mockRtpSender.setParameters(any()) } returns true
        publisher.changePublishQuality(videoSender)

        // Then
        verify {
            mockRtpSender.setParameters(
                match {
                    it.encodings[0].active &&
                        it.encodings[0].maxBitrateBps == 300_000 &&
                        it.encodings[0].maxFramerate == 15 &&
                        it.encodings[0].scaleResolutionDownBy == 2.0 &&
                        it.encodings[0].scalabilityMode == "L3T2"
                },
            )
        }
    }

    @Test
    fun `changePublishQuality usesSvcCodec updates only first encoding`() = runTest {
        // Given
        val mockRtpSender = mockk<RtpSender>(relaxed = true)
        val params = buildRtpParams(
            rid = "",
            active = true,
            maxFramerate = 30,
            scaleResolutionDownBy = 1.0,
            scalabilityMode = "L3T2",
            maxBitrate = 300_000,
        )
        every { mockRtpSender.parameters } returns params
        val mockTransceiver = mockk<TransceiverId>(relaxed = true)
        every { mockTransceiver.transceiver.sender } returns mockRtpSender
        every { mockTransceiverCache.get(any()) } returns mockTransceiver.transceiver
        val videoSender = VideoSender(
            track_type = TrackType.TRACK_TYPE_VIDEO,
            codec = Codec(100, "VP9"),
            layers = listOf(
                VideoLayerSetting(
                    name = "A",
                    active = true,
                    max_framerate = 24,
                    scale_resolution_down_by = 1.0f,
                    max_bitrate = 150_000,
                    scalability_mode = "L3T3",
                ),
            ),
        )

        // When
        every { mockRtpSender.setParameters(any()) } returns true
        publisher.changePublishQuality(videoSender)

        // Then
        verify {
            mockRtpSender.setParameters(
                match {
                    it.encodings[0].active &&
                        it.encodings[0].maxBitrateBps == 150_000 &&
                        it.encodings[0].maxFramerate == 24 &&
                        it.encodings[0].scalabilityMode == "L3T3"
                },
            )
        }
    }

    @Test
    fun `changePublishQuality applies degradationPreference from VideoSender`() = runTest {
        // Given
        val mockRtpSender = mockk<RtpSender>(relaxed = true)
        val params = buildRtpParams(
            rid = "f",
            active = true,
            maxFramerate = 30,
            scaleResolutionDownBy = 1.0,
            scalabilityMode = "L3T2",
            codec = vp9Codec(),
            maxBitrate = 300_000,
        )
        // Existing preference differs from the one requested by the SFU.
        params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
        every { mockRtpSender.parameters } returns params
        val mockTransceiver = mockk<TransceiverId>(relaxed = true)
        every { mockTransceiver.transceiver.sender } returns mockRtpSender
        every { mockTransceiverCache.get(any()) } returns mockTransceiver.transceiver
        val matchingLayer = VideoLayerSetting(
            name = "f",
            active = true,
            max_framerate = 30,
            scale_resolution_down_by = 1.0f,
            max_bitrate = 300_000,
            scalability_mode = "L3T2",
        )
        val videoSender = VideoSender(
            track_type = TrackType.TRACK_TYPE_VIDEO,
            codec = Codec(98, "VP9", clock_rate = 9000, fmtp = ""),
            layers = listOf(matchingLayer),
            degradation_preference = DegradationPreference.DEGRADATION_PREFERENCE_BALANCED,
        )

        every { mockRtpSender.setParameters(any()) } returns true

        // When
        publisher.changePublishQuality(videoSender)

        // Then – encoding parameters did not change but degradation preference did,
        // so we expect setParameters to be called with the new preference.
        verify {
            mockRtpSender.setParameters(
                match {
                    it.degradationPreference == RtpParameters.DegradationPreference.BALANCED
                },
            )
        }
    }

    @Test
    fun `changePublishQuality keeps existing degradationPreference when SFU sends UNSPECIFIED`() =
        runTest {
            // Given
            val mockRtpSender = mockk<RtpSender>(relaxed = true)
            val singleEnc = buildRtpParams(
                rid = "f",
                active = true,
                maxFramerate = 30,
                scaleResolutionDownBy = 1.0,
                scalabilityMode = "L3T2",
                codec = vp9Codec(),
                maxBitrate = 300_000,
            )
            singleEnc.degradationPreference =
                RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            every { mockRtpSender.parameters } returns singleEnc
            val mockTransceiver = mockk<TransceiverId>(relaxed = true)
            every { mockTransceiver.transceiver.sender } returns mockRtpSender
            every { mockTransceiverCache.get(any()) } returns mockTransceiver.transceiver
            val matchingLayer = VideoLayerSetting(
                name = "f",
                active = true,
                max_framerate = 30,
                scale_resolution_down_by = 1.0f,
                max_bitrate = 300_000,
                scalability_mode = "L3T2",
            )
            val videoSender = VideoSender(
                track_type = TrackType.TRACK_TYPE_VIDEO,
                codec = Codec(98, "VP9", clock_rate = 9000, fmtp = ""),
                layers = listOf(matchingLayer),
                degradation_preference =
                DegradationPreference.DEGRADATION_PREFERENCE_UNSPECIFIED,
            )

            // When
            publisher.changePublishQuality(videoSender)

            // Then – nothing actually changes, so setParameters must not be called.
            verify(exactly = 0) { mockRtpSender.setParameters(any()) }
        }

    @Test
    fun `changePublishQuality does not call setParameters when SFU preference equals current and layers unchanged`() =
        runTest {
            // Given
            val mockRtpSender = mockk<RtpSender>(relaxed = true)
            val singleEnc = buildRtpParams(
                rid = "f",
                active = true,
                maxFramerate = 30,
                scaleResolutionDownBy = 1.0,
                scalabilityMode = "L3T2",
                codec = vp9Codec(),
                maxBitrate = 300_000,
            )
            // Sender already has BALANCED, and that's exactly what the SFU is asking for.
            singleEnc.degradationPreference = RtpParameters.DegradationPreference.BALANCED
            every { mockRtpSender.parameters } returns singleEnc
            val mockTransceiver = mockk<TransceiverId>(relaxed = true)
            every { mockTransceiver.transceiver.sender } returns mockRtpSender
            every { mockTransceiverCache.get(any()) } returns mockTransceiver.transceiver
            val matchingLayer = VideoLayerSetting(
                name = "f",
                active = true,
                max_framerate = 30,
                scale_resolution_down_by = 1.0f,
                max_bitrate = 300_000,
                scalability_mode = "L3T2",
            )
            val videoSender = VideoSender(
                track_type = TrackType.TRACK_TYPE_VIDEO,
                codec = Codec(98, "VP9", clock_rate = 9000, fmtp = ""),
                layers = listOf(matchingLayer),
                degradation_preference = DegradationPreference.DEGRADATION_PREFERENCE_BALANCED,
            )

            // When
            publisher.changePublishQuality(videoSender)

            // Then – preference already matches and layers are unchanged, so no write.
            verify(exactly = 0) { mockRtpSender.setParameters(any()) }
        }

    @Test
    fun `changePublishQuality still applies layer changes even when SFU preference equals current`() =
        runTest {
            // Given – preference matches, but a layer setting is different so we still update.
            val mockRtpSender = mockk<RtpSender>(relaxed = true)
            val singleEnc = buildRtpParams(
                rid = "f",
                active = true,
                maxFramerate = 30,
                scaleResolutionDownBy = 1.0,
                scalabilityMode = "L3T2",
                codec = vp9Codec(),
                maxBitrate = 300_000,
            )
            singleEnc.degradationPreference =
                RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            every { mockRtpSender.parameters } returns singleEnc
            val mockTransceiver = mockk<TransceiverId>(relaxed = true)
            every { mockTransceiver.transceiver.sender } returns mockRtpSender
            every { mockTransceiverCache.get(any()) } returns mockTransceiver.transceiver
            // Different bitrate vs. the current encoding → triggers a layer change.
            val changedLayer = VideoLayerSetting(
                name = "f",
                active = true,
                max_framerate = 30,
                scale_resolution_down_by = 1.0f,
                max_bitrate = 600_000,
                scalability_mode = "L3T2",
            )
            val videoSender = VideoSender(
                track_type = TrackType.TRACK_TYPE_VIDEO,
                codec = Codec(98, "VP9", clock_rate = 9000, fmtp = ""),
                layers = listOf(changedLayer),
                degradation_preference =
                DegradationPreference.DEGRADATION_PREFERENCE_MAINTAIN_RESOLUTION,
            )

            every { mockRtpSender.setParameters(any()) } returns true

            // When
            publisher.changePublishQuality(videoSender)

            // Then – setParameters is called for the layer change, and the (already matching)
            // preference is preserved on the written params.
            verify {
                mockRtpSender.setParameters(
                    match {
                        it.encodings[0].maxBitrateBps == 600_000 &&
                            it.degradationPreference ==
                            RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                    },
                )
            }
        }

    @Test
    fun `changePublishQuality deactivates H264 simulcast rids the SFU left out`() = runTest {
        assertOnlyRequestedRidStaysActive(codecName = "H264")
    }

    @Test
    fun `changePublishQuality deactivates VP8 simulcast rids the SFU left out`() = runTest {
        assertOnlyRequestedRidStaysActive(codecName = "VP8")
    }

    @Test
    fun `changePublishQuality applies to the only video sender when the publish option id misses`() =
        runTest {
            val params = simulcastParameters(codecName = "H264")
            val sender = senderReturning(params)
            val transceiver = mockk<RtpTransceiver>(relaxed = true) {
                every { this@mockk.sender } returns sender
            }
            every { mockTransceiverCache.get(any()) } returns null
            every {
                mockTransceiverCache.getByTrackType(TrackType.TRACK_TYPE_VIDEO)
            } returns listOf(transceiver)

            publisher.changePublishQuality(sfuVideoSender(codecName = "H264", publishOptionId = 99))

            assertEquals(false, params.encodings.first { it.rid == "h" }.active)
            assertEquals(false, params.encodings.first { it.rid == "q" }.active)
            verify { sender.setParameters(params) }
        }

    @Test
    fun `changePublishQuality does nothing when the id misses and two video senders exist`() =
        runTest {
            val first = mockk<RtpSender>(relaxed = true)
            val second = mockk<RtpSender>(relaxed = true)
            every { mockTransceiverCache.get(any()) } returns null
            every {
                mockTransceiverCache.getByTrackType(TrackType.TRACK_TYPE_VIDEO)
            } returns listOf(first, second).map { rtpSender ->
                mockk<RtpTransceiver>(relaxed = true) {
                    every { sender } returns rtpSender
                }
            }

            publisher.changePublishQuality(sfuVideoSender(codecName = "H264", publishOptionId = 99))

            verify(exactly = 0) { first.setParameters(any()) }
            verify(exactly = 0) { second.setParameters(any()) }
        }

    /**
     * The SFU's 1:1 request names one rid, payload type 0 and an empty fmtp, while the sender's
     * codec list can still start with VP9. Unrequested rids go inactive, and the empty
     * scalability mode is not written onto the encoding.
     */
    private suspend fun assertOnlyRequestedRidStaysActive(codecName: String) {
        val params = simulcastParameters(codecName = codecName)
        val sender = senderReturning(params)
        val transceiver = mockk<RtpTransceiver>(relaxed = true) {
            every { this@mockk.sender } returns sender
        }
        every { mockTransceiverCache.get(any()) } returns transceiver

        publisher.changePublishQuality(sfuVideoSender(codecName = codecName, publishOptionId = 4))

        val byRid = params.encodings.associateBy { it.rid }
        assertEquals(true, byRid.getValue("f").active)
        assertEquals(false, byRid.getValue("h").active)
        assertEquals(false, byRid.getValue("q").active)
        assertNull(byRid.getValue("f").scalabilityMode)
        verify { sender.setParameters(params) }
    }

    private fun sfuVideoSender(codecName: String, publishOptionId: Int) = VideoSender(
        track_type = TrackType.TRACK_TYPE_VIDEO,
        codec = Codec(payload_type = 0, name = codecName, fmtp = ""),
        publish_option_id = publishOptionId,
        layers = listOf(
            VideoLayerSetting(
                name = "f",
                active = true,
                max_bitrate = 1_500_000,
                scale_resolution_down_by = 1.0f,
                max_framerate = 15,
                scalability_mode = "",
            ),
        ),
    )

    private fun senderReturning(params: RtpParameters): RtpSender = mockk(relaxed = true) {
        every { parameters } returns params
        every { setParameters(any()) } returns true
        every { track() } returns mockk(relaxed = true) {
            every { isDisposed } returns false
        }
    }

    /** Three simulcast encodings. The codec list starts with VP9, which is not the codec in use. */
    private fun simulcastParameters(codecName: String): RtpParameters {
        val encodings = listOf("f", "h", "q").map { rid ->
            RtpParameters.Encoding(rid, true, 1.0).apply {
                maxBitrateBps = 1_500_000
                maxFramerate = 15
                scaleResolutionDownBy = when (rid) {
                    "h" -> 2.0
                    "q" -> 4.0
                    else -> 1.0
                }
            }
        }
        return rtpParameters(
            encodings = encodings,
            codecs = mutableListOf(vp9Codec(), codecNamed(codecName)),
        )
    }

    private fun codecNamed(name: String): RtpParameters.Codec = createCodecViaReflection(
        payloadType = 0,
        name = name,
        parameters = emptyMap(),
    )

    private fun rtpParameters(
        encodings: List<RtpParameters.Encoding>,
        codecs: MutableList<RtpParameters.Codec>,
    ): RtpParameters {
        val constructor = RtpParameters::class.java.getDeclaredConstructor(
            String::class.java,
            RtpParameters.DegradationPreference::class.java,
            RtpParameters.Rtcp::class.java,
            MutableList::class.java,
            MutableList::class.java,
            MutableList::class.java,
        )
        constructor.isAccessible = true
        return constructor.newInstance(
            "fake-transaction-id",
            null,
            null,
            emptyList<HeaderExtension>(),
            encodings.toMutableList(),
            codecs,
        ) as RtpParameters
    }

    @Test
    fun `applyDegradationPreference sets value from PublishOption when present`() = runTest {
        // Given
        val mockRtpSender = mockk<RtpSender>(relaxed = true)
        val params = buildRtpParams(
            rid = "f",
            active = true,
            maxFramerate = 30,
            scaleResolutionDownBy = 1.0,
            maxBitrate = 300_000,
        )
        every { mockRtpSender.parameters } returns params
        val mockTransceiver = mockk<RtpTransceiver>(relaxed = true)
        every { mockTransceiver.sender } returns mockRtpSender

        // When
        publisher.applyDegradationPreference(
            transceiver = mockTransceiver,
            publishOption = videoPublishOption.copy(
                degradation_preference =
                DegradationPreference.DEGRADATION_PREFERENCE_MAINTAIN_RESOLUTION,
            ),
        )

        // Then
        verify {
            mockRtpSender.parameters = match {
                it.degradationPreference ==
                    RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            }
        }
    }

    @Test
    fun `applyDegradationPreference is a no-op when PublishOption preference equals current`() =
        runTest {
            // Given – sender already has the same preference that the SFU is asking for.
            val mockRtpSender = mockk<RtpSender>(relaxed = true)
            val params = buildRtpParams(
                rid = "f",
                active = true,
                maxFramerate = 30,
                scaleResolutionDownBy = 1.0,
                maxBitrate = 300_000,
            )
            params.degradationPreference =
                RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            every { mockRtpSender.parameters } returns params
            val mockTransceiver = mockk<RtpTransceiver>(relaxed = true)
            every { mockTransceiver.sender } returns mockRtpSender

            // When
            publisher.applyDegradationPreference(
                transceiver = mockTransceiver,
                publishOption = videoPublishOption.copy(
                    degradation_preference =
                    DegradationPreference.DEGRADATION_PREFERENCE_MAINTAIN_RESOLUTION,
                ),
            )

            // Then – no need to write parameters back.
            verify(exactly = 0) { mockRtpSender.parameters = any() }
        }

    @Test
    fun `applyDegradationPreference is a no-op when PublishOption preference is UNSPECIFIED`() =
        runTest {
            // Given
            val mockRtpSender = mockk<RtpSender>(relaxed = true)
            val mockTransceiver = mockk<RtpTransceiver>(relaxed = true)
            every { mockTransceiver.sender } returns mockRtpSender

            // When (videoPublishOption defaults to UNSPECIFIED)
            publisher.applyDegradationPreference(
                transceiver = mockTransceiver,
                publishOption = videoPublishOption,
            )

            // Then – we never touch the sender parameters.
            verify(exactly = 0) { mockRtpSender.parameters = any() }
        }
    //endregion

    //region-mid
    @Test
    fun `has existing transceiverMid`() = runTest {
        val tx = mockk<RtpTransceiver> { every { mid } returns "already-mid" }
        val result = publisher.extractMid(tx, 5, "some-sdp")
        assertEquals("Should return transceiver.mid", "already-mid", result)
    }

    @Test
    fun `no mid, index valid`() = runTest {
        val tx = mockk<RtpTransceiver> { every { mid } returns null }
        val result = publisher.extractMid(tx, 2, "fake-sdp")
        assertEquals("Should return '2'", "2", result)
    }

    @Test
    fun `no mid, negative index, sdp null`() = runTest {
        val tx = mockk<RtpTransceiver> { every { mid } returns null }
        val result = publisher.extractMid(tx, -1, null)
        assertEquals("Should return empty string", "", result)
    }

    @Test
    fun `track is null`() = runTest {
        val sender = mockk<RtpSender> { every { track() } returns null }
        val tx = mockk<RtpTransceiver> {
            every { this@mockk.mid } returns null
            every { this@mockk.sender } returns sender
        }
        val result = publisher.extractMid(tx, -1, "fake-sdp")
        assertEquals("Should return empty if track is null", "", result)
    }

    @Test
    fun `no matching media`() = runTest {
        // We'll parse real SDP, but only has 'audio' m-line, no 'video' or matching MSID
        val sdp = """
            v=0
            o=- 1111111111 1 IN IP4 127.0.0.1
            s=-
            t=0 0
            m=audio 9 UDP/TLS/RTP/SAVPF 111
            a=mid:audio-mid
            a=msid:some-audio-id
        """.trimIndent()

        val track = mockk<MediaStreamTrack> {
            every { this@mockk.kind() } returns "video"
            every { this@mockk.id() } returns "unmatched-id"
        }
        val sender = mockk<RtpSender> { every { track() } returns track }
        val tx = mockk<RtpTransceiver> {
            every { this@mockk.mid } returns null
            every { this@mockk.sender } returns sender
        }

        val result = publisher.extractMid(tx, -1, sdp)
        assertEquals("Should return empty if no media matches track", "", result)
    }
    //endregion

    // region utils
    /** A publisher carrying [publishOptions], for the accessors that read them. */
    private fun buildPublisher(publishOptions: List<PublishOption>): Publisher = Publisher(
        mediaManager = mockMediaManager,
        peerConnectionFactory = mockPeerConnectionFactory,
        publishOptions = publishOptions,
        coroutineScope = testScope,
        type = StreamPeerType.PUBLISHER,
        mediaConstraints = MediaConstraints(),
        onStreamAdded = null,
        onNegotiationNeeded = { _, _ -> },
        onIceCandidate = null,
        maxBitRate = 1_500_000,
        sfuClient = mockSignalServerService,
        sessionId = "session-id",
        rejoin = { rejoinInvocations++ },
        tracer = mockk(relaxed = true),
        fastReconnect = {},
        transceiverCache = mockTransceiverCache,
    )

    private fun buildRtpParams(
        rid: String?,
        active: Boolean,
        maxFramerate: Int = 0,
        scaleResolutionDownBy: Double = 1.0,
        scalabilityMode: String? = null,
        codec: RtpParameters.Codec? = null,
        maxBitrate: Int,
    ): RtpParameters {
        val enc = RtpParameters.Encoding(
            rid ?: "",
            active,
            1.0,
        )
        enc.maxFramerate = maxFramerate
        enc.scaleResolutionDownBy = scaleResolutionDownBy
        enc.scalabilityMode = scalabilityMode
        enc.minBitrateBps = maxBitrate
        enc.maxBitrateBps = maxBitrate
        val constructor = RtpParameters::class.java.getDeclaredConstructor(
            String::class.java,
            RtpParameters.DegradationPreference::class.java,
            RtpParameters.Rtcp::class.java,
            MutableList::class.java, // for headerExtensions
            MutableList::class.java, // for encodings
            MutableList::class.java, // for codecs
        )
        constructor.isAccessible = true

        val rtpParameters = constructor.newInstance(
            "fake-transaction-id",
            null, // or a real DegradationPreference
            null, // Rtcp object or null
            emptyList<HeaderExtension>(), // headerExtensions
            mutableListOf(enc), // encodings
            codec?.let { mutableListOf(codec) } ?: mutableListOf<Codec>(), // codecs
        ) as RtpParameters
        return rtpParameters
    }

    fun buildEmptyEncodingParameters(
        rid: String?,
        active: Boolean,
        maxFramerate: Int = 0,
        scaleResolutionDownBy: Double = 1.0,
        scalabilityMode: String? = null,
        codec: RtpParameters.Codec? = null,
        maxBitrate: Int,
    ): RtpParameters {
        val enc = RtpParameters.Encoding(
            rid ?: "",
            active,
            1.0,
        )
        enc.maxFramerate = maxFramerate
        enc.scaleResolutionDownBy = scaleResolutionDownBy
        enc.scalabilityMode = scalabilityMode
        enc.minBitrateBps = maxBitrate
        enc.maxBitrateBps = maxBitrate
        val constructor = RtpParameters::class.java.getDeclaredConstructor(
            String::class.java,
            RtpParameters.DegradationPreference::class.java,
            RtpParameters.Rtcp::class.java,
            MutableList::class.java, // for headerExtensions
            MutableList::class.java, // for encodings
            MutableList::class.java, // for codecs
        )
        constructor.isAccessible = true

        val rtpParameters = constructor.newInstance(
            "fake-transaction-id",
            null, // or a real DegradationPreference
            null, // Rtcp object or null
            emptyList<HeaderExtension>(), // headerExtensions
            emptyList<RtpParameters.Encoding>(), // encodings
            codec?.let { mutableListOf(codec) } ?: mutableListOf<Codec>(), // codecs
        ) as RtpParameters
        return rtpParameters
    }

    /**
     * Uses reflection to create a [RtpParameters.Codec] instance, bypassing the private/package-private
     * constructor. Adjust argument defaults or values as needed.
     */
    fun createCodecViaReflection(
        payloadType: Int = 96,
        name: String = "VP8",
        kind: MediaStreamTrack.MediaType = MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
        clockRate: Int? = 90000,
        numChannels: Int? = null,
        parameters: Map<String, String> = emptyMap(),
    ): RtpParameters.Codec {
        val constructor: Constructor<RtpParameters.Codec> = RtpParameters.Codec::class.java
            .getDeclaredConstructor(
                Int::class.javaPrimitiveType,
                String::class.java,
                MediaStreamTrack.MediaType::class.java,
                Int::class.javaObjectType,
                Int::class.javaObjectType,
                Map::class.java,
            )
        constructor.isAccessible = true

        return constructor.newInstance(
            payloadType,
            name,
            kind,
            clockRate,
            numChannels,
            parameters,
        )
    }

    /**
     * Example usage for VP8
     */
    fun vp8Codec(): RtpParameters.Codec {
        return createCodecViaReflection(
            payloadType = 96,
            name = "VP8",
            kind = MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            clockRate = 90000,
            numChannels = null,
            parameters = mapOf("profile-level-id" to "42E01F"),
        )
    }

    /**
     * Example usage for VP9
     */
    fun vp9Codec(): RtpParameters.Codec {
        return createCodecViaReflection(
            payloadType = 98,
            name = "VP9",
            kind = MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            clockRate = 90000,
            numChannels = null,
            parameters = mapOf(),
        )
    }
    //endregion
}
