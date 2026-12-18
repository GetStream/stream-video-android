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

import io.getstream.result.Error
import io.getstream.result.Result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ConnectOutcomeTest {

    @Test
    fun `thrown guest failure becomes Failed and does not escape`() = runTest {
        val outcome = awaitConnectOutcome {
            throw IllegalStateException("Failed to create guest user")
        }

        val failed = outcome as ConnectOutcome.Failed
        assertEquals("Failed to create guest user", failed.error.message)
    }

    @Test
    fun `Result Failure becomes Failed`() = runTest {
        val outcome = awaitConnectOutcome {
            Result.Failure(Error.GenericError("socket down"))
        }

        assertTrue(outcome is ConnectOutcome.Failed)
    }

    @Test
    fun `successful connect stays Succeeded`() = runTest {
        val outcome = awaitConnectOutcome { Result.Success(12L) }

        assertTrue(outcome is ConnectOutcome.Succeeded)
    }

    @Test
    fun `cancellation is not reported as a failed connect`() = runTest {
        assertFailsWith<CancellationException> {
            awaitConnectOutcome { throw CancellationException("client removed") }
        }
    }
}
