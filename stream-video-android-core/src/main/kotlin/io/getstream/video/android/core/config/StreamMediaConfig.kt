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

package io.getstream.video.android.core.config

import io.getstream.video.android.core.call.hls.HlsPlayerFactory
import io.getstream.video.android.core.model.PreferredVideoPublishOptions
import io.getstream.video.android.core.permission.android.DefaultStreamPermissionCheck
import io.getstream.video.android.core.permission.android.StreamPermissionCheck
import io.getstream.webrtc.ManagedAudioProcessingFactory

/**
 * Audio, video, playback and media permission options for
 * [io.getstream.video.android.core.StreamVideoBuilder].
 *
 * @property audioProcessing The audio processor used for custom modifications to audio data within WebRTC.
 * @property permissionCheck Used to check for system permission based on call capabilities. See
 * [StreamPermissionCheck].
 * @property crashOnMissingPermission Throw an exception or just log an error if [permissionCheck] fails.
 * @property preferredVideoPublishOptions Codec, bitrate and simulcast depth to prefer for the camera on
 * every call. A call replaces this with
 * [io.getstream.video.android.core.Call.updatePreferredPublishOptions] before
 * [io.getstream.video.android.core.Call.join]. H.264 is requested as baseline, packetization-mode 1.
 * Currently only the codec has an effect; bitrate and simulcast depth are hints the SFU may ignore.
 * @property hlsPlayerFactory Builds the player when [io.getstream.video.android.core.Call.join]
 * is called with `enableHlsPlayback` and the backend serves the call as HLS. Register
 * `ExoHlsPlayerFactory` from `stream-video-android-hls`. Null by default. The factory
 * is the player, not the opt-in: a join asks for HLS with `enableHlsPlayback`, and
 * without a factory that flag is ignored because an HLS grant carries no SFU
 * credentials. A call joined over HLS stays on HLS until it is left: if the host stops
 * the HLS broadcast, or the viewer is granted permission to publish, the call is not
 * moved to WebRTC: leave it and join a new call from
 * [io.getstream.video.android.core.StreamVideo.call] with the same type and id.
 */
public data class StreamMediaConfig @JvmOverloads constructor(
    public val audioProcessing: ManagedAudioProcessingFactory? = null,
    public val permissionCheck: StreamPermissionCheck = DefaultStreamPermissionCheck(),
    public val crashOnMissingPermission: Boolean = false,
    public val preferredVideoPublishOptions: PreferredVideoPublishOptions? = null,
    public val hlsPlayerFactory: HlsPlayerFactory? = null,
)
