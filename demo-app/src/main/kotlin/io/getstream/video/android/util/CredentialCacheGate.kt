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

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger

/**
 * Serializes credential writes against sign-out.
 *
 * A token refresh captures [currentGeneration] when its provider is created. Sign-out
 * [invalidate]s that generation and clears storage while holding the same lock, so a refresh
 * that started before teardown cannot commit after the clear.
 */
internal class CredentialCacheGate {
    private val lock = Mutex()
    private val generation = AtomicInteger(0)

    fun currentGeneration(): Int = generation.get()

    /**
     * Runs [block] only when [capturedGeneration] is still current.
     * Returns false when sign-out has already moved the generation forward.
     */
    suspend fun writeIfCurrent(capturedGeneration: Int, block: suspend () -> Unit): Boolean {
        return lock.withLock {
            if (capturedGeneration != generation.get()) return@withLock false
            block()
            true
        }
    }

    /** Moves the generation forward, then runs [block] before any older writer can commit. */
    suspend fun invalidate(block: suspend () -> Unit) {
        lock.withLock {
            generation.incrementAndGet()
            block()
        }
    }
}
