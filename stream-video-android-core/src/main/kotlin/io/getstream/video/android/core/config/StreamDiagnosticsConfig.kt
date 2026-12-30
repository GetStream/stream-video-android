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

import io.getstream.video.android.core.logging.LoggingLevel

/**
 * Logging and reporting options for [io.getstream.video.android.core.StreamVideoBuilder].
 *
 * @property loggingLevel Represents and wraps SDK logging levels for Stream logger, HTTP interceptor and
 * native WebRTC logging.
 * @property appName Optional name for the application that is using the Stream Video SDK. Used for logging
 * and debugging purposes.
 * @property enableStatsReporting Whether call stats are collected and reported to Stream.
 */
public data class StreamDiagnosticsConfig @JvmOverloads constructor(
    public val loggingLevel: LoggingLevel = LoggingLevel(),
    public val appName: String? = null,
    public val enableStatsReporting: Boolean = true,
)
