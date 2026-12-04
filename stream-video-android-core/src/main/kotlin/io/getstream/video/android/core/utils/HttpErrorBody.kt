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

package io.getstream.video.android.core.utils

import retrofit2.HttpException

/**
 * The error body of this response, or null when there is none or it can't be read.
 *
 * Reads without consuming: Retrofit buffers the body once, and the same exception is read by
 * the auth check and then by the join retry policy.
 */
internal fun HttpException.peekErrorBody(): String? = try {
    response()?.errorBody()?.source()?.peek()?.readUtf8()
} catch (e: Exception) {
    null
}
