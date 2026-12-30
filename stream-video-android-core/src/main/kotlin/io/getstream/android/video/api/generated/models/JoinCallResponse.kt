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

import com.squareup.moshi.FromJson
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import com.squareup.moshi.ToJson

/**
 * 
 */
@JsonClass(generateAdapter = true)
public data class JoinCallResponse (
    @Json(name = "created")
    public val created: Boolean,

    @Json(name = "duration")
    public val duration: String,

    @Json(name = "members")
    public val members: List<io.getstream.android.video.api.generated.models.MemberResponse> = emptyList(),

    @Json(name = "own_capabilities")
    public val ownCapabilities: List<io.getstream.android.video.api.generated.models.OwnCapability> = emptyList(),

    @Json(name = "call")
    public val call: io.getstream.android.video.api.generated.models.CallResponse,

    @Json(name = "credentials")
    public val credentials: io.getstream.android.video.api.generated.models.Credentials,

    @Json(name = "stats_options")
    public val statsOptions: io.getstream.android.video.api.generated.models.StatsOptions,

    @Json(name = "membership")
    public val membership: io.getstream.android.video.api.generated.models.MemberResponse? = null,

    @Json(name = "playback")
    public val playback: io.getstream.android.video.api.generated.models.PlaybackResponse? = null,

    @Json(name = "ring_id")
    public val ringId: String? = null
)
