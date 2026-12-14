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

package io.getstream.video.android.core.screenshare

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import io.getstream.video.android.core.R
import io.getstream.video.android.core.notifications.internal.receivers.StopScreenshareBroadcastReceiver

/**
 * Screen-sharing in Android requires a ForegroundService (with type foregroundServiceType set to "mediaProjection").
 * The Stream SDK will start this [StreamScreenShareService] once screen-sharing is enabled and then
 * will stop it when screen-sharing it's either stopped by the user or we get a callback that the
 * screen-sharing was stopped by the system.
 *
 * This Service isn't doing any long-running operations. It's just an empty Service to meet the platform
 * requirement (https://developer.android.com/reference/android/media/projection/MediaProjectionManager).
 *
 * [MediaProjectionManager.getMediaProjection] is only legal after [startForeground] has returned
 * with [ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION]. Binding the service is not that
 * signal: [onBind] can run before [onStartCommand] finishes. Callers wait for
 * [LocalBinder.setForegroundListener].
 */
internal class StreamScreenShareService : Service() {

    companion object {
        internal const val NOTIFICATION_ID = 43534
        internal const val EXTRA_CALL_ID = "EXTRA_CALL_ID"
        internal const val BROADCAST_CANCEL_ACTION =
            "io.getstream.video.android.action.CANCEL_SCREEN_SHARE"
        internal const val INTENT_EXTRA_CALL_ID = "io.getstream.video.android.intent-extra.call_cid"
        internal const val TRIGGER_SHARE_SCREEN = "share_screen"
        private const val TAG = "StreamScreenShareService"

        fun createIntent(context: Context, callId: String) =
            Intent(context, StreamScreenShareService::class.java).apply {
                putExtra(EXTRA_CALL_ID, callId)
            }
    }

    private val channelId = "StreamScreenShareService"

    private val binder = LocalBinder()

    private var foregroundState = ForegroundState.PENDING

    private var foregroundListener: ((Boolean) -> Unit)? = null

    /**
     * Delivers whether [startForeground] with the media-projection type has succeeded.
     * [onServiceConnected] alone is not enough to start capture.
     */
    inner class LocalBinder : Binder() {
        fun setForegroundListener(listener: (started: Boolean) -> Unit) {
            foregroundListener = listener
            when (foregroundState) {
                ForegroundState.STARTED -> dispatchForegroundResult(started = true)
                ForegroundState.FAILED -> dispatchForegroundResult(started = false)
                ForegroundState.PENDING -> Unit
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        return binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val callId = intent?.getStringExtra(EXTRA_CALL_ID)
        if (callId == null) {
            Log.e(TAG, "Screen share service started without a call id")
            failForeground(startId)
            return START_NOT_STICKY
        }

        val started = try {
            startMediaProjectionForeground(callId)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enter the media projection foreground", e)
            false
        }
        if (!started) {
            failForeground(startId)
            return START_NOT_STICKY
        }

        foregroundState = ForegroundState.STARTED
        dispatchForegroundResult(started = true)
        return START_NOT_STICKY
    }

    private fun startMediaProjectionForeground(callId: String) {
        val cancelScreenShareIntent = Intent(
            this,
            StopScreenshareBroadcastReceiver::class.java,
        ).apply {
            action = BROADCAST_CANCEL_ACTION
            putExtra(INTENT_EXTRA_CALL_ID, callId)
        }
        val cancelScreenSharePendingIntent: PendingIntent =
            PendingIntent.getBroadcast(
                this,
                0,
                cancelScreenShareIntent,
                PendingIntent.FLAG_IMMUTABLE,
            )

        val builder = NotificationCompat.Builder(applicationContext, channelId).apply {
            priority = NotificationCompat.PRIORITY_HIGH
            setAutoCancel(false)
            setOngoing(true)
            setSmallIcon(R.drawable.stream_video_ic_screenshare)
            setContentTitle(getString(R.string.stream_video_screen_sharing_notification_title))
            setContentText(getString(R.string.stream_video_screen_sharing_notification_description))
            setAllowSystemGeneratedContextualActions(false)
            addAction(
                R.drawable.stream_video_ic_cancel_screenshare,
                getString(R.string.stream_video_screen_sharing_notification_action_stop),
                cancelScreenSharePendingIntent,
            )
        }

        NotificationManagerCompat.from(application).also {
            it.createNotificationChannel(
                NotificationChannelCompat
                    .Builder(channelId, NotificationManager.IMPORTANCE_DEFAULT)
                    .setName(
                        getString(R.string.stream_video_screen_sharing_notification_channel_title),
                    )
                    .setDescription(
                        getString(
                            R.string.stream_video_screen_sharing_notification_channel_description,
                        ),
                    )
                    .build(),
            )
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                builder.build(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, builder.build())
        }
    }

    private fun failForeground(startId: Int) {
        foregroundState = ForegroundState.FAILED
        dispatchForegroundResult(started = false)
        stopSelf(startId)
    }

    private fun dispatchForegroundResult(started: Boolean) {
        val listener = foregroundListener ?: return
        try {
            listener(started)
        } catch (t: Exception) {
            Log.e(TAG, "Screen share foreground listener failed", t)
        }
    }

    private enum class ForegroundState {
        PENDING,
        STARTED,
        FAILED,
    }
}
