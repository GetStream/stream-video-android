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

package io.getstream.video.android.core.base

import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth
import io.getstream.android.video.api.generated.models.AudioSettingsResponse
import io.getstream.android.video.api.generated.models.BackstageSettingsResponse
import io.getstream.android.video.api.generated.models.BroadcastSettingsResponse
import io.getstream.android.video.api.generated.models.CallIngressResponse
import io.getstream.android.video.api.generated.models.CallResponse
import io.getstream.android.video.api.generated.models.CallSettingsResponse
import io.getstream.android.video.api.generated.models.EgressResponse
import io.getstream.android.video.api.generated.models.EncryptionSettingsResponse
import io.getstream.android.video.api.generated.models.FrameRecordingSettingsResponse
import io.getstream.android.video.api.generated.models.GeofenceSettingsResponse
import io.getstream.android.video.api.generated.models.HLSSettingsResponse
import io.getstream.android.video.api.generated.models.IndividualRecordingSettingsResponse
import io.getstream.android.video.api.generated.models.LifecycleSettingsResponse
import io.getstream.android.video.api.generated.models.LimitsSettingsResponse
import io.getstream.android.video.api.generated.models.RTMPIngress
import io.getstream.android.video.api.generated.models.RTMPSettingsResponse
import io.getstream.android.video.api.generated.models.RawRecordingSettingsResponse
import io.getstream.android.video.api.generated.models.RecordSettingsRequest
import io.getstream.android.video.api.generated.models.RecordSettingsResponse
import io.getstream.android.video.api.generated.models.RingSettingsResponse
import io.getstream.android.video.api.generated.models.SRTIngress
import io.getstream.android.video.api.generated.models.ScreensharingSettingsResponse
import io.getstream.android.video.api.generated.models.SessionSettingsResponse
import io.getstream.android.video.api.generated.models.TargetResolution
import io.getstream.android.video.api.generated.models.ThumbnailsSettingsResponse
import io.getstream.android.video.api.generated.models.TranscriptionSettingsResponse
import io.getstream.android.video.api.generated.models.UserResponse
import io.getstream.android.video.api.generated.models.VideoEvent
import io.getstream.android.video.api.generated.models.VideoSettingsResponse
import io.getstream.android.video.api.generated.models.WHIPIngress
import io.getstream.log.Priority
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.core.StreamVideoBuilder
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.config.StreamDiagnosticsConfig
import io.getstream.video.android.core.logging.HttpLoggingLevel
import io.getstream.video.android.core.logging.LoggingLevel
import io.mockk.MockKAnnotations
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.time.Clock

object IntegrationTestState {
    var client: StreamVideo? = null
    var call: Call? = null
}

open class IntegrationTestBase(val connectCoordinatorWS: Boolean = true) : TestBase() {

    /**
     * Integration tests hit the live coordinator, so IO must run on real time. Keeping IO on
     * the shared virtual-time dispatcher lets runTest's scheduler fast-forward the
     * StreamClient health-monitor `delay` loop millions of times while a test awaits a real
     * network response, and every iteration logs into Robolectric's ShadowLog buffer — the
     * source of the CI executor OOM (2 GB of ShadowLog$LogItem in the heap dump).
     */
    override fun createDispatcherRule(): DispatcherRule =
        DispatcherRule(ioDispatcher = Dispatchers.IO)

    /**
     * Awaits [block] on a real-time dispatcher with a real-time timeout. Needed for assertions
     * on state produced by the client scope (real IO here): the runTest virtual clock can
     * neither advance that work nor time it out.
     */
    suspend fun <T> awaitRealTime(timeoutMs: Long = 10_000, block: suspend () -> T): T =
        withContext(Dispatchers.Default) { withTimeout(timeoutMs) { block() } }

    /** Client */
    lateinit var client: StreamVideo

    /** Implementation of the client for more access to interals */
    internal lateinit var clientImpl: StreamVideoClient

    /** Tracks all events received by the client during a test */
    lateinit var events: MutableList<VideoEvent>

    /** The builder used for creating the client */
    lateinit var builder: StreamVideoBuilder

    var nextEventContinuation: Continuation<VideoEvent>? = null

    /** Scope of the per-test collector that fills [events]; cancelled after each test. */
    private lateinit var eventCollectorScope: CoroutineScope
    var nextEventCompleted: Boolean = false

    init {
        MockKAnnotations.init(this, relaxUnitFun = true)
    }

    @Before
    fun setupVideo() {
        builder = StreamVideoBuilder(
            context = ApplicationProvider.getApplicationContext(),
            apiKey = authData?.apiKey!!,
            user = testData.users["thierry"]!!,
            token = authData?.token!!,
            diagnostics = StreamDiagnosticsConfig(
                loggingLevel = LoggingLevel(Priority.DEBUG, HttpLoggingLevel.BASIC),
            ),
        )
//        if (BuildConfig.CORE_TEST_LOCAL == "1") {
//            builder.videoDomain = "localhost"
//        }

        if (IntegrationTestState.client == null) {
            client = builder.build()
            clientImpl = client as StreamVideoClient
            clientImpl.testSessionId = runBlocking {
                // Derive the WS connectionId from core's StreamClient state (StreamClient
                // replaced the coordinator-socket connectionId() flow). Null before Connected.
                (
                    clientImpl.streamClient.connectionState.value
                        as? io.getstream.android.core.api.model.connection.StreamConnectionState.Connected
                    )?.connectionId
            }
            // always mock the peer connection factory, it can't work in unit tests
            Call.testInstanceProvider.mediaManagerCreator = { mockk(relaxed = true) }
            // Connect to the WS if needed
            if (connectCoordinatorWS) {
                // wait for the connection/ avoids race conditions in tests
                runBlocking(CoroutineScope(dispatcherRule.testDispatcher).coroutineContext) {
                    withTimeout(10000) {
                        val connectResultDeferred = clientImpl.connectAsync()
                        val connectResult = connectResultDeferred.await()
                    }
                }
            }
            IntegrationTestState.client = client
        } else {
            client = IntegrationTestState.client!!
            clientImpl = client as StreamVideoClient
        }

        // monitor for events; started undispatched so the collector is subscribed before
        // setup returns, and cancelled in tearDownEventCollector so it never outlives the test
        events = mutableListOf()
        eventCollectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        eventCollectorScope.launch(start = CoroutineStart.UNDISPATCHED) {
            client.events.collect {
                events.add(it)

                nextEventContinuation?.let { continuation ->
                    if (!nextEventCompleted) {
                        nextEventCompleted = true
                        continuation.resume(value = it)
                    }
                }
            }
        }
    }

    @After
    fun tearDownEventCollector() {
        eventCollectorScope.cancel()
    }

    val call: Call by lazy {
        if (IntegrationTestState.call != null) {
            IntegrationTestState.call!!
        } else {
            val call = client.call("default", randomUUID())
            call.peerConnectionFactory = mockedPCFactory
            IntegrationTestState.call = call
            runBlocking {
                val result = call.create()
                assertSuccess(result)
            }
            call
        }
    }

    /**
     * Assert that we received the event of this type, get the event as well for
     * further checks
     */
    fun assertEventReceived(eventClass: Class<*>?): VideoEvent {
        val eventTypes = events.map { it::class.java }
        Truth.assertThat(eventTypes).contains(eventClass)
        return events.filter { it::class.java == eventClass }[0]
    }

    /**
     * If we have already received an event of this type return immediately
     * Otherwise wait for the next event of this type
     * TODO: add a timeout
     */
    suspend inline fun <reified T : VideoEvent> waitForNextEvent(): T =
        // This is needed because some of our unit tests are doing real API calls and we need
        // to wait the real time, not just the virtual dispatcher time.
        withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(10000) {
                coroutineScope {
                    // subscribe before checking history so an event arriving in between is not lost
                    val next = async(start = CoroutineStart.UNDISPATCHED) {
                        client.events.filterIsInstance<T>().first()
                    }
                    val historical = events.filterIsInstance<T>().firstOrNull()
                    if (historical != null) {
                        next.cancel()
                        historical
                    } else {
                        next.await()
                    }
                }
            }
        }

    @Before
    fun resetTestVars() {
        events = mutableListOf()
    }
}

// convert a Call object to a CallResponse object
internal fun Call.toResponse(createdBy: UserResponse): CallResponse {
    val now = Clock.System.now()
    val ingress =
        CallIngressResponse(
            rtmp = RTMPIngress(address = ""),
            srt = SRTIngress(""),
            whip = WHIPIngress(""),
        )
    val audioSettings = AudioSettingsResponse(
        accessRequestEnabled = true,
        micDefaultOn = true,
        opusDtxEnabled = true,
        redundantCodingEnabled = true,
        speakerDefaultOn = true,
        hifiAudioEnabled = true,
        defaultDevice = AudioSettingsResponse.DefaultDevice.Speaker,
    )
    val settings = CallSettingsResponse(
        audio = audioSettings,
        backstage = BackstageSettingsResponse(enabled = false),
        broadcasting = BroadcastSettingsResponse(
            enabled = false,
            hls = HLSSettingsResponse(autoOn = false, enabled = false, qualityTracks = listOf("f")),
            rtmp = RTMPSettingsResponse(enabled = false, quality = ""),
        ),
        geofencing = GeofenceSettingsResponse(names = emptyList()),
        recording = RecordSettingsResponse(
            audioOnly = false,
            mode = RecordSettingsRequest.Mode.Available.value,
            quality = RecordSettingsRequest.Quality.Quality720p.value,
        ),
        ring = RingSettingsResponse(
            autoCancelTimeoutMs = 10000,
            incomingCallTimeoutMs = 10000,
            missedCallTimeoutMs = 10000,
        ),
        screensharing = ScreensharingSettingsResponse(false, false),
        transcription = TranscriptionSettingsResponse(
            closedCaptionMode = TranscriptionSettingsResponse.ClosedCaptionMode.Available,
            language = TranscriptionSettingsResponse.Language.fromString("english"),
            mode = TranscriptionSettingsResponse.Mode.Available,
        ),
        video = VideoSettingsResponse(
            false,
            false,
            VideoSettingsResponse.CameraFacing.Front,
            false,
            TargetResolution(3000000, 1024, 1280),
        ),
        limits = LimitsSettingsResponse(
            maxParticipants = 10,
            maxDurationSeconds = 10,
        ),
        thumbnails = ThumbnailsSettingsResponse(
            enabled = false,
        ),
        frameRecording = FrameRecordingSettingsResponse(
            0,
            FrameRecordingSettingsResponse.Mode.Available,
        ),
        session = SessionSettingsResponse(0),
        individualRecording = IndividualRecordingSettingsResponse(
            IndividualRecordingSettingsResponse.Mode.Available,
        ),
        rawRecording = RawRecordingSettingsResponse(RawRecordingSettingsResponse.Mode.Available),
        encryption = EncryptionSettingsResponse(EncryptionSettingsResponse.Mode.Available),
        lifecycle = LifecycleSettingsResponse(LifecycleSettingsResponse.Mode.Reusable),
    )
    val response = CallResponse(
        id = id,
        type = type,
        cid = "$type:$id",
        backstage = false,
        createdAt = now,
        custom = emptyMap(),
        recording = false,
        transcribing = false,
        currentSessionId = "",
        createdBy = createdBy,
        blockedUserIds = emptyList(),
        ingress = ingress,
        settings = settings,
        egress = EgressResponse(false, emptyList(), null),
        updatedAt = now,
        translating = false,
        captioning = false,
    )
    return response
}
