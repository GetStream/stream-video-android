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

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.getstream.android.core.api.StreamClient
import io.getstream.log.Priority
import io.getstream.video.android.core.call.hls.HlsPlayerFactory
import io.getstream.video.android.core.config.StreamConnectionConfig
import io.getstream.video.android.core.config.StreamDiagnosticsConfig
import io.getstream.video.android.core.config.StreamMediaConfig
import io.getstream.video.android.core.config.StreamNotificationsConfig
import io.getstream.video.android.core.logging.LoggingLevel
import io.getstream.video.android.core.model.PreferredVideoPublishOptions
import io.getstream.video.android.core.notifications.NotificationConfig
import io.getstream.video.android.core.notifications.internal.service.CallServiceConfigRegistry
import io.getstream.video.android.core.notifications.internal.telecom.TelecomConfig
import io.getstream.video.android.core.permission.android.DefaultStreamPermissionCheck
import io.getstream.video.android.core.permission.android.StreamPermissionCheck
import io.getstream.video.android.core.ringing.RingStatePollingConfig
import io.getstream.video.android.core.sounds.defaultMutedRingingConfig
import io.getstream.video.android.core.sounds.defaultResourcesRingingConfig
import io.getstream.video.android.core.sounds.disableVibrationConfig
import io.getstream.video.android.core.sounds.emptyRingingConfig
import io.getstream.video.android.core.sounds.enableRingingCallVibrationConfig
import io.getstream.video.android.model.User
import io.getstream.webrtc.ManagedAudioProcessingFactory
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertFailsWith

/**
 * Checks that every option of the [StreamVideoBuilder] config objects reaches the client, and that
 * a builder without config objects keeps the SDK defaults.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
internal class StreamVideoBuilderConfigTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        StreamVideo.removeClient()
    }

    @After
    fun tearDown() {
        StreamVideo.removeClient()
    }

    @Test
    fun `a builder without config objects keeps the default options`() {
        val client = builder().buildClient()

        val bundledSounds = defaultResourcesRingingConfig(context)
        assertThat(client.ringingConfig.incomingCallSoundUri)
            .isEqualTo(bundledSounds.incomingCallSoundUri)
        assertThat(client.ringingConfig.outgoingCallSoundUri)
            .isEqualTo(bundledSounds.outgoingCallSoundUri)
        assertThat(client.mutedRingingConfig).isNull()
        assertThat(client.vibrationConfig).isEqualTo(disableVibrationConfig())
        assertThat(client.telecomConfig).isNull()
        assertThat(client.ringStatePolling).isEqualTo(RingStatePollingConfig())
        assertThat(client.rejectCallWhenBusy).isFalse()
        assertThat(client.enableCallNotificationUpdates).isTrue()

        assertThat(client.audioProcessing).isNull()
        assertThat(client.permissionCheck).isInstanceOf(DefaultStreamPermissionCheck::class.java)
        assertThat(client.crashOnMissingPermission).isFalse()
        assertThat(client.preferredVideoPublishOptions).isNull()
        assertThat(client.hlsPlayerFactory).isNull()

        assertThat(client.connectionTimeoutInMs).isEqualTo(10_000L)
        assertThat(client.coordinatorConnectionModule.connectionTimeoutInMs).isEqualTo(10_000L)
        assertThat(client.leaveAfterDisconnectSeconds).isEqualTo(30L)
        assertThat(client.enableCallUpdatesAfterLeave).isFalse()
        assertThat(StreamConnectionConfig().connectOnInit).isTrue()

        assertThat(client.loggingLevel).isEqualTo(LoggingLevel())
        assertThat(client.appName).isNull()
        assertThat(client.enableStatsCollection).isTrue()

        assertThat(client.enableStereoForSubscriber).isTrue()
        assertThat(client.coordinatorConnectionModule.apiUrl)
            .isEqualTo("https:///video.stream-io-api.com")
        assertThat(client.coordinatorConnectionModule.wssUrl)
            .isEqualTo("wss://video.stream-io-api.com/video/connect")
    }

    @Test
    fun `notification options reach the client`() {
        val registry = CallServiceConfigRegistry()
        val ringing = emptyRingingConfig()
        val muted = defaultMutedRingingConfig(playIncomingSoundIfMuted = true)
        val telecom = TelecomConfig("schema")

        val client = builder(
            notifications = StreamNotificationsConfig(
                notificationConfig = NotificationConfig(enableCallNotificationUpdates = false),
                callServiceConfigRegistry = registry,
                ringingConfig = ringing,
                mutedRingingConfig = muted,
                vibrationConfig = enableRingingCallVibrationConfig(),
                telecomConfig = telecom,
                ringStatePolling = null,
                rejectCallWhenBusy = true,
            ),
        ).buildClient()

        assertThat(client.enableCallNotificationUpdates).isFalse()
        assertThat(client.callServiceConfigRegistry).isSameInstanceAs(registry)
        assertThat(client.ringingConfig).isSameInstanceAs(ringing)
        assertThat(client.mutedRingingConfig).isSameInstanceAs(muted)
        assertThat(client.vibrationConfig).isEqualTo(enableRingingCallVibrationConfig())
        assertThat(client.telecomConfig).isEqualTo(telecom)
        assertThat(client.ringStatePolling).isNull()
        assertThat(client.rejectCallWhenBusy).isTrue()
    }

    @Test
    fun `media options reach the client`() {
        val audio = mockk<ManagedAudioProcessingFactory>(relaxed = true)
        val permissions = mockk<StreamPermissionCheck>(relaxed = true)
        val publishOptions = PreferredVideoPublishOptions(maxBitrate = 1)
        val hls = mockk<HlsPlayerFactory>(relaxed = true)

        val client = builder(
            media = StreamMediaConfig(
                audioProcessing = audio,
                permissionCheck = permissions,
                crashOnMissingPermission = true,
                preferredVideoPublishOptions = publishOptions,
                hlsPlayerFactory = hls,
            ),
        ).buildClient()

        assertThat(client.audioProcessing).isSameInstanceAs(audio)
        assertThat(client.permissionCheck).isSameInstanceAs(permissions)
        assertThat(client.crashOnMissingPermission).isTrue()
        assertThat(client.preferredVideoPublishOptions).isEqualTo(publishOptions)
        assertThat(client.hlsPlayerFactory).isSameInstanceAs(hls)
    }

    @Test
    fun `connection and diagnostics options reach the client`() {
        val logging = LoggingLevel(priority = Priority.INFO)
        var appNameForCore: String? = null

        val client = builder(
            connection = StreamConnectionConfig(
                connectionTimeoutInMs = 1_234L,
                leaveAfterDisconnectSeconds = 5L,
                callUpdatesAfterLeave = true,
            ),
            diagnostics = StreamDiagnosticsConfig(
                loggingLevel = logging,
                appName = "app",
                enableStatsReporting = false,
            ),
        ).streamClientFactory { args ->
            appNameForCore = args.appName
            streamClient()
        }.build() as StreamVideoClient

        assertThat(client.connectionTimeoutInMs).isEqualTo(1_234L)
        assertThat(client.coordinatorConnectionModule.connectionTimeoutInMs).isEqualTo(1_234L)
        assertThat(client.leaveAfterDisconnectSeconds).isEqualTo(5L)
        assertThat(client.enableCallUpdatesAfterLeave).isTrue()
        assertThat(client.loggingLevel).isEqualTo(logging)
        assertThat(client.appName).isEqualTo("app")
        assertThat(appNameForCore).isEqualTo("app")
        assertThat(client.enableStatsCollection).isFalse()
    }

    @Test
    fun `ensureSingleInstance decides whether a second client can be built`() {
        builder().buildClient()

        assertFailsWith<RuntimeException> { builder().buildClient() }
        builder(connection = StreamConnectionConfig(ensureSingleInstance = false)).buildClient()
    }

    @Test
    fun `test only options are set through builder methods`() {
        val client = builder()
            .forceVideoDomain("video.example.com")
            .forceStereoForSubscriber(false)
            .buildClient()

        assertThat(client.coordinatorConnectionModule.apiUrl)
            .isEqualTo("https:///video.example.com")
        assertThat(client.coordinatorConnectionModule.wssUrl)
            .isEqualTo("wss://video.example.com/video/connect")
        assertThat(client.enableStereoForSubscriber).isFalse()
    }

    @Test
    fun `the local coordinator address wins over the forced urls`() {
        val client = builder()
            .forceApiUrl("https://api.example.com")
            .forceWssUrl("wss://wss.example.com")
            .forceLocalCoordinatorAddress("10.0.2.2:3030/")
            .buildClient()

        assertThat(client.coordinatorConnectionModule.apiUrl).isEqualTo("http://10.0.2.2:3030")
        assertThat(client.coordinatorConnectionModule.wssUrl)
            .isEqualTo("ws://10.0.2.2:3030/video/connect")
    }

    private fun builder(
        notifications: StreamNotificationsConfig = StreamNotificationsConfig(),
        media: StreamMediaConfig = StreamMediaConfig(),
        connection: StreamConnectionConfig = StreamConnectionConfig(),
        diagnostics: StreamDiagnosticsConfig = StreamDiagnosticsConfig(),
    ) = StreamVideoBuilder(
        context = context,
        apiKey = "apikey",
        user = User.anonymous(),
        notifications = notifications,
        media = media,
        connection = connection,
        diagnostics = diagnostics,
    )

    private fun StreamVideoBuilder.buildClient(): StreamVideoClient =
        streamClientFactory { streamClient() }.build() as StreamVideoClient

    private fun streamClient(): StreamClient = mockk(relaxed = true) {
        every { subscribe(any()) } returns Result.success(mockk(relaxed = true))
    }
}
