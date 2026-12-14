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

package io.getstream.video.android.core.socket.sfu

import stream.video.sfu.event.JoinRequest
import stream.video.sfu.event.SfuRequest

/** Stands in for a token in log output, as OkHttp does for redacted headers. */
internal const val REDACTED_TOKEN = "██"

/**
 * Returns a copy safe to log: the generated `toString` prints every field, the SFU token included.
 */
internal fun JoinRequest.withRedactedToken(): JoinRequest =
    if (token.isEmpty()) this else copy(token = REDACTED_TOKEN)

/**
 * Returns a copy safe to log: a join request carries the SFU token.
 */
internal fun SfuRequest.withRedactedToken(): SfuRequest =
    join_request?.let { copy(join_request = it.withRedactedToken()) } ?: this
