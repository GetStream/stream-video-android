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

package io.getstream.video.android.core.internal.module

import okhttp3.logging.HttpLoggingInterceptor

/**
 * Creates the HTTP logging interceptor shared by the coordinator and SFU clients.
 *
 * Both clients add it after [CoordinatorAuthInterceptor], so the requests it logs carry the
 * user or SFU token in the `Authorization` header. At [HttpLoggingInterceptor.Level.BODY] the
 * JSON bodies carry tokens too, such as the SFU token and the ICE credentials in the join
 * response, so each line goes through [redactSecrets] before it reaches [logger].
 */
internal fun createHttpLoggingInterceptor(
    level: HttpLoggingInterceptor.Level,
    logger: HttpLoggingInterceptor.Logger = HttpLoggingInterceptor.Logger.DEFAULT,
): HttpLoggingInterceptor {
    val redactingLogger = HttpLoggingInterceptor.Logger { logger.log(redactSecrets(it)) }
    return HttpLoggingInterceptor(redactingLogger).apply {
        this.level = level
        // Keep the token out of the logged headers.
        redactHeader("Authorization")
    }
}

/** JSON fields whose string values are credentials. */
private val SECRET_JSON_FIELDS =
    listOf("token", "access_token", "stats_token", "voip_token", "password")

/** Matches `"field": "value"` for the fields in [SECRET_JSON_FIELDS], escaped quotes included. */
private val SECRET_JSON_VALUE = Regex(
    "(\"(?:${SECRET_JSON_FIELDS.joinToString("|")})\"\\s*:\\s*\")(?:[^\"\\\\]|\\\\.)*(\")",
)

/** Replaces the values of the [SECRET_JSON_FIELDS] in a logged line with `██`. */
internal fun redactSecrets(message: String): String =
    SECRET_JSON_VALUE.replace(message, "$1██$2")
