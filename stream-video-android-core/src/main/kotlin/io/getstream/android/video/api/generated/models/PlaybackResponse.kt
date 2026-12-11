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
 * How the client should play the call when it is not given SFU credentials
 */
@JsonClass(generateAdapter = true)
public data class PlaybackResponse (
    @Json(name = "playlist_url")
    public val playlistUrl: String,

    @Json(name = "reason")
    public val reason: Reason,

    @Json(name = "type")
    public val type: Type,

    @Json(name = "stats_token")
    public val statsToken: String? = null
)
{
    
    /**
    * Reason Enum
    */
    public sealed class Reason(public val value: String) {
            override fun toString(): String = value

            public companion object {
                public fun fromString(s: String): Reason = when (s) {
                    "hint" -> Hint
                    "percentage" -> Percentage
                    else -> Unknown(s)
                }
            }
            public object Hint : Reason("hint")
            public object Percentage : Reason("percentage")
            public data class Unknown(val unknownValue: String) : Reason(unknownValue)
        

        public class ReasonAdapter : JsonAdapter<Reason>() {
            @FromJson
            override fun fromJson(reader: JsonReader): Reason? {
                val s = reader.nextString() ?: return null
                return Reason.fromString(s)
            }

            @ToJson
            override fun toJson(writer: JsonWriter, value: Reason?) {
                writer.value(value?.value)
            }
        }
    }
    /**
    * Type Enum
    */
    public sealed class Type(public val value: String) {
            override fun toString(): String = value

            public companion object {
                public fun fromString(s: String): Type = when (s) {
                    "hls" -> Hls
                    else -> Unknown(s)
                }
            }
            public object Hls : Type("hls")
            public data class Unknown(val unknownValue: String) : Type(unknownValue)
        

        public class TypeAdapter : JsonAdapter<Type>() {
            @FromJson
            override fun fromJson(reader: JsonReader): Type? {
                val s = reader.nextString() ?: return null
                return Type.fromString(s)
            }

            @ToJson
            override fun toJson(writer: JsonWriter, value: Type?) {
                writer.value(value?.value)
            }
        }
    }    
}
