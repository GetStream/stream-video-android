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

package io.getstream.video.android.compose.ui.components.call.internal

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable

/**
 * A back callback that the call screens do not register for the system back press.
 *
 * It can still be invoked, for example by a back button in custom content.
 */
internal class PassiveBackPress(private val onBackPressed: () -> Unit) : () -> Unit {
    override fun invoke() = onBackPressed()
}

/**
 * Default value of the `onBackPressed` parameters. It marks that the caller did not pass a
 * callback, so the system back press is left to the host (navigation, predictive back).
 */
internal val NoOpBackPress: () -> Unit = PassiveBackPress {}

/** Whether this callback was passed by the caller to handle the system back press. */
internal val (() -> Unit).handlesSystemBack: Boolean
    get() = this !is PassiveBackPress

/**
 * Registers a [BackHandler] for [onBackPressed], only when the caller passed a callback.
 */
@Composable
internal fun SystemBackHandler(onBackPressed: () -> Unit) {
    if (onBackPressed.handlesSystemBack) {
        BackHandler(onBack = onBackPressed)
    }
}
