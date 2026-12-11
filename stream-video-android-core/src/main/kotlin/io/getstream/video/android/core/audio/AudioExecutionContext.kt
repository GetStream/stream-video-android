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

package io.getstream.video.android.core.audio

import io.getstream.log.StreamLog
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal class AudioExecutionContext {

    val isReleased = AtomicBoolean(false)
    private val dispatcher: ExecutorCoroutineDispatcher by lazy {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "stream-audio-thread").apply { isDaemon = true }
        }.asCoroutineDispatcher()
    }

    private val exceptionHandler = CoroutineExceptionHandler { coroutineContext, exception ->
        val coroutineName = coroutineContext[CoroutineName]?.name ?: "stream-audio"
        StreamLog.e("AudioExecutionContext", exception) {
            "[AudioExecutionContext] Uncaught exception in coroutine $coroutineName: $exception"
        }
    }

    private val scope: CoroutineScope by lazy {
        CoroutineScope(SupervisorJob() + dispatcher + exceptionHandler)
    }

    fun createChildScope(): CoroutineScope? {
        if (isReleased.get()) {
            return null
        }
        return CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    }

    fun release() {
        isReleased.set(true)
        scope.cancel()
        dispatcher.close()
    }
}
