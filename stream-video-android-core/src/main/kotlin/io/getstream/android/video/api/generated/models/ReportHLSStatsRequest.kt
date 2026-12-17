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

@file:Suppress(
    "ArrayInDataClass",
    "EnumEntryName",
    "RemoveRedundantQualifierName",
    "UnusedImport"
)

package io.getstream.android.video.api.generated.models

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

/**
 * A playback report from a viewer that join call sent to HLS playback
 */
@JsonClass(generateAdapter = true)
public data class ReportHLSStatsRequest (
    @Json(name = "stats_token")
    public val statsToken: String,

    @Json(name = "call_session_id")
    public val callSessionId: String,

    @Json(name = "user_session_id")
    public val userSessionId: String,

    @Json(name = "unified_session_id")
    public val unifiedSessionId: String,

    @Json(name = "type")
    public val type: String,

    @Json(name = "timestamp")
    public val timestamp: Long,

    @Json(name = "sdk")
    public val sdk: String? = null,

    @Json(name = "sdk_version")
    public val sdkVersion: String? = null,

    @Json(name = "os")
    public val os: String? = null,

    @Json(name = "os_version")
    public val osVersion: String? = null,

    @Json(name = "end_reason")
    public val endReason: String? = null,

    @Json(name = "error_code")
    public val errorCode: String? = null,

    @Json(name = "stats")
    public val stats: io.getstream.android.video.api.generated.models.HLSPlaybackStats? = null,

    @Json(name = "events")
    public val events: List<io.getstream.android.video.api.generated.models.HLSPlayerEvent>? = null
)
