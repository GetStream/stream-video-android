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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CredentialCacheGateTest {

    @Test
    fun `write captured before invalidate does not run after sign-out`() = runTest {
        val gate = CredentialCacheGate()
        val generation = gate.currentGeneration()
        gate.invalidate { }

        var ran = false
        assertFalse(gate.writeIfCurrent(generation) { ran = true })
        assertFalse(ran)
    }

    @Test
    fun `in-flight write is cleared by invalidate and a later write from that generation is dropped`() =
        runTest {
            val gate = CredentialCacheGate()
            val generation = gate.currentGeneration()
            val writeEntered = CompletableDeferred<Unit>()
            val releaseWrite = CompletableDeferred<Unit>()
            val order = mutableListOf<String>()

            val writer = launch {
                val wrote = gate.writeIfCurrent(generation) {
                    writeEntered.complete(Unit)
                    releaseWrite.await()
                    order += "write"
                }
                assertTrue(wrote)
            }
            writeEntered.await()

            val invalidator = launch {
                gate.invalidate { order += "clear" }
            }
            yield()
            assertEquals(emptyList(), order)

            releaseWrite.complete(Unit)
            writer.join()
            invalidator.join()
            assertEquals(listOf("write", "clear"), order)

            var ran = false
            assertFalse(gate.writeIfCurrent(generation) { ran = true })
            assertFalse(ran)

            assertTrue(gate.writeIfCurrent(gate.currentGeneration()) { ran = true })
            assertTrue(ran)
        }
}
