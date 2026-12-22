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

package io.getstream.video.android.util

import io.getstream.result.Result
import kotlinx.coroutines.CancellationException

internal sealed interface ConnectOutcome {
    data object Succeeded : ConnectOutcome
    data class Failed(val error: Throwable) : ConnectOutcome
}

/**
 * Awaits a connect and returns one outcome.
 *
 * Guest setup failure completes the connect deferred exceptionally. That throw is reported as
 * [ConnectOutcome.Failed] instead of escaping the caller. [CancellationException] is rethrown so
 * tearing down the client does not look like a failed init.
 */
internal suspend fun awaitConnectOutcome(
    connect: suspend () -> Result<Long>,
): ConnectOutcome {
    try {
        return when (val result = connect()) {
            is Result.Success -> ConnectOutcome.Succeeded
            is Result.Failure -> ConnectOutcome.Failed(
                IllegalStateException(result.value.toString()),
            )
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        return ConnectOutcome.Failed(error)
    }
}
