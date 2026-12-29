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

package io.getstream.android.video.generated.models

import kotlin.collections.List
import kotlin.collections.Map
import kotlin.collections.*
import kotlin.io.*
import com.squareup.moshi.FromJson
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import com.squareup.moshi.ToJson

/**
 * Create device request
 */

@JsonClass(generateAdapter = true)
data class CreateDeviceRequest (
    @Json(name = "id")
    val id: kotlin.String,

    @Json(name = "push_provider")
    val pushProvider: PushProvider,

    @Json(name = "hardware_id")
    val hardwareId: kotlin.String? = null,

    @Json(name = "push_provider_name")
    val pushProviderName: kotlin.String? = null,

    @Json(name = "voip_token")
    val voipToken: kotlin.Boolean? = null,

    @Json(name = "id_type")
    val idType: IdType? = null
)
{
    
    /**
    * PushProvider Enum
    */
    sealed class PushProvider(val value: kotlin.String) {
            override fun toString(): String = value

            companion object {
                fun fromString(s: kotlin.String): PushProvider = when (s) {
                    "apn" -> Apn
                    "firebase" -> Firebase
                    "huawei" -> Huawei
                    "xiaomi" -> Xiaomi
                    else -> Unknown(s)
                }
            }
            object Apn : PushProvider("apn")
            object Firebase : PushProvider("firebase")
            object Huawei : PushProvider("huawei")
            object Xiaomi : PushProvider("xiaomi")
            data class Unknown(val unknownValue: kotlin.String) : PushProvider(unknownValue)
        

        class PushProviderAdapter : JsonAdapter<PushProvider>() {
            @FromJson
            override fun fromJson(reader: JsonReader): PushProvider? {
                val s = reader.nextString() ?: return null
                return PushProvider.fromString(s)
            }

            @ToJson
            override fun toJson(writer: JsonWriter, value: PushProvider?) {
                writer.value(value?.value)
            }
        }
    }
    /**
    * IdType Enum
    */
    sealed class IdType(val value: kotlin.String) {
            override fun toString(): String = value

            companion object {
                fun fromString(s: kotlin.String): IdType = when (s) {
                    "fid" -> Fid
                    "token" -> Token
                    else -> Unknown(s)
                }
            }
            object Fid : IdType("fid")
            object Token : IdType("token")
            data class Unknown(val unknownValue: kotlin.String) : IdType(unknownValue)


        class IdTypeAdapter : JsonAdapter<IdType>() {
            @FromJson
            override fun fromJson(reader: JsonReader): IdType? {
                val s = reader.nextString() ?: return null
                return IdType.fromString(s)
            }

            @ToJson
            override fun toJson(writer: JsonWriter, value: IdType?) {
                writer.value(value?.value)
            }
        }
    }
}
