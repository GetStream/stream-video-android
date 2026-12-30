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

import io.getstream.video.android.core.DEFAULT_CONNECTION_TIMEOUT_MS

/**
 * Connection and client lifetime options for [io.getstream.video.android.core.StreamVideoBuilder].
 *
 * @property connectionTimeoutInMs Connection timeout in milliseconds. Applies both to the
 * coordinator/SFU OkHttp clients (HTTP and WebSocket upgrade) and to the SFU join-response
 * wait (time allowed for the SFU to deliver its JoinCallResponse after the socket opens).
 * Defaults to 10s.
 * @property connectOnInit Determines whether the socket should automatically connect as soon as a user is set.
 * If `false`, the connection is established only when explicitly requested or when core SDK features
 * (such as audio or video calls) are used.
 * When `false` and the socket is not connected, incoming calls will not be delivered via WebSocket events;
 * the SDK will rely on push notifications instead.
 * To start receiving WebSocket events, explicitly invoke `client.connect()`.
 * @property leaveAfterDisconnectSeconds The number of seconds to wait before leaving the call after the
 * connection is disconnected. `0` means no limit.
 * @property callUpdatesAfterLeave Whether to update the call state after leaving the call.
 * @property ensureSingleInstance Verify that only 1 version of the video client exists. Prevents
 * integration mistakes.
 */
public data class StreamConnectionConfig @JvmOverloads constructor(
    public val connectionTimeoutInMs: Long = DEFAULT_CONNECTION_TIMEOUT_MS,
    public val connectOnInit: Boolean = true,
    public val leaveAfterDisconnectSeconds: Long = 30,
    public val callUpdatesAfterLeave: Boolean = false,
    public val ensureSingleInstance: Boolean = true,
)
