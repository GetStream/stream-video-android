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

package io.getstream.video.android.compose.pip

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.PictureInPictureModeChangedInfo
import androidx.core.util.Consumer
import io.getstream.log.StreamLog
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.CallLeaveReason
import io.getstream.video.android.core.SdkCause
import io.getstream.video.android.core.model.ScreenSharingSession
import io.getstream.video.android.core.pip.PictureInPictureConfiguration

/**
 * Tries to move the host activity into Picture-in-Picture mode.
 *
 * @return `true` if the activity entered (or already is in) Picture-in-Picture mode, `false` if
 * the device does not support it or there is no activity to enter it with.
 */
@Suppress("DEPRECATION")
internal fun enterPictureInPicture(
    context: Context,
    call: Call,
    pictureInPictureConfiguration: PictureInPictureConfiguration,
): Boolean {
    if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
        return false
    }
    val activity = context.findActivity() ?: return false
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val currentOrientation = context.resources.configuration.orientation
        val screenSharing = call.state.screenSharingSession.value
        val params =
            getPictureInPictureParams(
                getAspect(currentOrientation, screenSharing),
                pictureInPictureConfiguration,
            )

        activity.enterPictureInPictureMode(params.build()) || activity.isInPictureInPictureMode
    } else {
        activity.enterPictureInPictureMode()
        true
    }
}

/**
 * Handles a system back press for content that supports Picture-in-Picture.
 *
 * When Picture-in-Picture is enabled the activity is moved to PiP. If that is not possible (the
 * device does not support it, there is no activity, or it was refused) [onBackPressed] is invoked
 * so back never becomes a silent no-op. If entering PiP throws, the call is left with a
 * `PIP_ERROR` reason and [onBackPressed] is invoked as well.
 */
internal fun handlePictureInPictureBackPress(
    context: Context,
    call: Call,
    pictureInPictureConfiguration: PictureInPictureConfiguration,
    tag: String,
    onBackPressed: () -> Unit,
) {
    if (!pictureInPictureConfiguration.enable) {
        onBackPressed.invoke()
        return
    }
    val enteredPictureInPicture = try {
        enterPictureInPicture(context = context, call = call, pictureInPictureConfiguration)
    } catch (e: Exception) {
        StreamLog.e(tag = tag) { e.stackTraceToString() }
        call.leave(
            CallLeaveReason.SdkDriven(
                SdkCause.PIP_ERROR,
                "Error in Pip: ${e.message}",
            ),
        )
        false
    }
    if (!enteredPictureInPicture) {
        onBackPressed.invoke()
    }
}

internal fun getAspect(currentOrientation: Int, screenSharing: ScreenSharingSession?): Rational {
    return if (currentOrientation == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT && (screenSharing == null || screenSharing.participant.isLocal)) {
        Rational(9, 16)
    } else {
        Rational(16, 9)
    }
}

@RequiresApi(Build.VERSION_CODES.O)
internal fun getPictureInPictureParams(
    aspect: Rational,
    pictureInPictureConfiguration: PictureInPictureConfiguration,
): PictureInPictureParams.Builder {
    val params = PictureInPictureParams.Builder()
    params.setAspectRatio(aspect).apply {
        var defaultAutoEnterEnabled =
            Build.VERSION.SDK_INT <= Build.VERSION_CODES.VANILLA_ICE_CREAM

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            defaultAutoEnterEnabled = pictureInPictureConfiguration.autoEnterEnabled
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            setAutoEnterEnabled(defaultAutoEnterEnabled)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setTitle("Video Player")
            setSeamlessResizeEnabled(true)
        }
    }
    params.build()
    return params
}

/**
 * Remember if the current activity is in Picture-in-Picture mode.
 * To be used in compose to  decide weather the current mode is PiP or not.
 */
@Composable
public fun rememberIsInPipMode(): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val activity = LocalContext.current.findComponentActivity()
        var pipMode by remember { mutableStateOf(activity?.isInPictureInPictureMode) }
        DisposableEffect(activity) {
            val observer = Consumer<PictureInPictureModeChangedInfo> { info ->
                pipMode = info.isInPictureInPictureMode
            }
            activity?.addOnPictureInPictureModeChangedListener(
                observer,
            )
            onDispose { activity?.removeOnPictureInPictureModeChangedListener(observer) }
        }
        return pipMode ?: false
    } else {
        return false
    }
}

/**
 * Used in other parts of the app to check if the current context is in Picture-in-Picture mode.
 */
public val Context.isInPictureInPictureMode: Boolean
    get() {
        val currentActivity = findActivity()
        return currentActivity?.isInPictureInPictureMode == true
    }

internal fun Context.findComponentActivity(): ComponentActivity? {
    var context = this
    while (context is ContextWrapper) {
        if (context is ComponentActivity) return context
        context = context.baseContext
    }
    return null
}

internal fun Context.findActivity(): Activity? {
    var context = this
    while (context is ContextWrapper) {
        if (context is Activity) return context
        context = context.baseContext
    }
    return null
}
