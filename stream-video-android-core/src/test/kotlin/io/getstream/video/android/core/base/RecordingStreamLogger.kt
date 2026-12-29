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

package io.getstream.video.android.core.base

import io.getstream.log.Priority
import io.getstream.log.StreamLog
import io.getstream.log.StreamLogger

/**
 * Records every [StreamLog] message, so a test can assert on what reaches the logs.
 *
 * Call [install] before creating the object under test: tagged loggers bind to the installed
 * logger when first used. Call [uninstall] when done.
 */
internal class RecordingStreamLogger : StreamLogger {
    private val _lines = mutableListOf<String>()
    val lines: List<String> get() = synchronized(_lines) { _lines.toList() }

    override fun log(priority: Priority, tag: String, message: String, throwable: Throwable?) {
        synchronized(_lines) { _lines += "$tag: $message" }
    }

    fun install() {
        StreamLog.setValidator { _, _ -> true }
        StreamLog.install(this)
    }

    fun uninstall() {
        StreamLog.unInstall()
        StreamLog.setValidator { priority, _ -> priority.level >= Priority.ERROR.level }
    }
}
