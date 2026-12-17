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

@file:Suppress(
    "ArrayInDataClass",
    "EnumEntryName",
    "RemoveRedundantQualifierName",
    "UnusedImport"
)

package io.getstream.android.video.api.generated.models

import com.squareup.moshi.FromJson
import com.squareup.moshi.Json
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import com.squareup.moshi.ToJson

public abstract class VideoEvent {
    public abstract fun getEventType(): String 
        
}


public class VideoEventAdapter : JsonAdapter<VideoEvent>() {

    @FromJson
    override fun fromJson(reader: JsonReader): VideoEvent? {
        val peek = reader.peekJson()
        try {
            var eventType: String? = null
            reader.beginObject()
            while (reader.hasNext()) {
                if (reader.nextName() == "type") {
                    eventType = reader.nextString()
                } else {
                    reader.skipValue()
                }
            }
            reader.endObject()

            val type = eventType ?: return null
            val subclass = getSubclass(type)
            // Unknown types have no generated or handwritten adapter. Construct the
            // placeholder from the type already read. Asking Moshi to reflect this
            // class throws and the coordinator socket treats that as a fatal parse error.
            if (subclass == UnsupportedVideoEvent::class.java) {
                return UnsupportedVideoEvent(type)
            }
            return io.getstream.android.video.internal.generated.infrastructure.Serializer.moshi
                .adapter(subclass)
                .fromJson(peek)
        } finally {
            peek.close()
        }
    }

    @ToJson
    override fun toJson(writer: JsonWriter, value: VideoEvent?) {
        throw UnsupportedOperationException("toJson not implemented")
    }

    private fun getSubclass(type: String): Class<out VideoEvent> {
        return when (type) {
            "app.updated" -> io.getstream.android.video.api.generated.models.AppUpdatedEvent::class.java
            "call.accepted" -> io.getstream.android.video.api.generated.models.CallAcceptedEvent::class.java
            "call.blocked_user" -> io.getstream.android.video.api.generated.models.BlockedUserEvent::class.java
            "call.closed_caption" -> io.getstream.android.video.api.generated.models.ClosedCaptionEvent::class.java
            "call.closed_captions_failed" -> io.getstream.android.video.api.generated.models.CallClosedCaptionsFailedEvent::class.java
            "call.closed_captions_started" -> io.getstream.android.video.api.generated.models.CallClosedCaptionsStartedEvent::class.java
            "call.closed_captions_stopped" -> io.getstream.android.video.api.generated.models.CallClosedCaptionsStoppedEvent::class.java
            "call.created" -> io.getstream.android.video.api.generated.models.CallCreatedEvent::class.java
            "call.deleted" -> io.getstream.android.video.api.generated.models.CallDeletedEvent::class.java
            "call.dtmf" -> io.getstream.android.video.api.generated.models.CallDTMFEvent::class.java
            "call.ended" -> io.getstream.android.video.api.generated.models.CallEndedEvent::class.java
            "call.frame_recording_failed" -> io.getstream.android.video.api.generated.models.CallFrameRecordingFailedEvent::class.java
            "call.frame_recording_ready" -> io.getstream.android.video.api.generated.models.CallFrameRecordingFrameReadyEvent::class.java
            "call.frame_recording_started" -> io.getstream.android.video.api.generated.models.CallFrameRecordingStartedEvent::class.java
            "call.frame_recording_stopped" -> io.getstream.android.video.api.generated.models.CallFrameRecordingStoppedEvent::class.java
            "call.hls_broadcasting_failed" -> io.getstream.android.video.api.generated.models.CallHLSBroadcastingFailedEvent::class.java
            "call.hls_broadcasting_started" -> io.getstream.android.video.api.generated.models.CallHLSBroadcastingStartedEvent::class.java
            "call.hls_broadcasting_stopped" -> io.getstream.android.video.api.generated.models.CallHLSBroadcastingStoppedEvent::class.java
            "call.kicked_user" -> io.getstream.android.video.api.generated.models.KickedUserEvent::class.java
            "call.live_started" -> io.getstream.android.video.api.generated.models.CallLiveStartedEvent::class.java
            "call.member_added" -> io.getstream.android.video.api.generated.models.CallMemberAddedEvent::class.java
            "call.member_removed" -> io.getstream.android.video.api.generated.models.CallMemberRemovedEvent::class.java
            "call.member_updated" -> io.getstream.android.video.api.generated.models.CallMemberUpdatedEvent::class.java
            "call.member_updated_permission" -> io.getstream.android.video.api.generated.models.CallMemberUpdatedPermissionEvent::class.java
            "call.missed" -> io.getstream.android.video.api.generated.models.CallMissedEvent::class.java
            "call.moderation_blur" -> io.getstream.android.video.api.generated.models.CallModerationBlurEvent::class.java
            "call.moderation_warning" -> io.getstream.android.video.api.generated.models.CallModerationWarningEvent::class.java
            "call.notification" -> io.getstream.android.video.api.generated.models.CallNotificationEvent::class.java
            "call.permission_request" -> io.getstream.android.video.api.generated.models.PermissionRequestEvent::class.java
            "call.permissions_updated" -> io.getstream.android.video.api.generated.models.UpdatedCallPermissionsEvent::class.java
            "call.reaction_new" -> io.getstream.android.video.api.generated.models.CallReactionEvent::class.java
            "call.recording_failed" -> io.getstream.android.video.api.generated.models.CallRecordingFailedEvent::class.java
            "call.recording_ready" -> io.getstream.android.video.api.generated.models.CallRecordingReadyEvent::class.java
            "call.recording_started" -> io.getstream.android.video.api.generated.models.CallRecordingStartedEvent::class.java
            "call.recording_stopped" -> io.getstream.android.video.api.generated.models.CallRecordingStoppedEvent::class.java
            "call.rejected" -> io.getstream.android.video.api.generated.models.CallRejectedEvent::class.java
            "call.ring" -> io.getstream.android.video.api.generated.models.CallRingEvent::class.java
            "call.rtmp_broadcast_failed" -> io.getstream.android.video.api.generated.models.CallRtmpBroadcastFailedEvent::class.java
            "call.rtmp_broadcast_started" -> io.getstream.android.video.api.generated.models.CallRtmpBroadcastStartedEvent::class.java
            "call.rtmp_broadcast_stopped" -> io.getstream.android.video.api.generated.models.CallRtmpBroadcastStoppedEvent::class.java
            "call.session_ended" -> io.getstream.android.video.api.generated.models.CallSessionEndedEvent::class.java
            "call.session_participant_count_updated" -> io.getstream.android.video.api.generated.models.CallSessionParticipantCountsUpdatedEvent::class.java
            "call.session_participant_joined" -> io.getstream.android.video.api.generated.models.CallSessionParticipantJoinedEvent::class.java
            "call.session_participant_left" -> io.getstream.android.video.api.generated.models.CallSessionParticipantLeftEvent::class.java
            "call.session_started" -> io.getstream.android.video.api.generated.models.CallSessionStartedEvent::class.java
            "call.stats_report_ready" -> io.getstream.android.video.api.generated.models.CallStatsReportReadyEvent::class.java
            "call.transcription_failed" -> io.getstream.android.video.api.generated.models.CallTranscriptionFailedEvent::class.java
            "call.transcription_ready" -> io.getstream.android.video.api.generated.models.CallTranscriptionReadyEvent::class.java
            "call.transcription_started" -> io.getstream.android.video.api.generated.models.CallTranscriptionStartedEvent::class.java
            "call.transcription_stopped" -> io.getstream.android.video.api.generated.models.CallTranscriptionStoppedEvent::class.java
            "call.unblocked_user" -> io.getstream.android.video.api.generated.models.UnblockedUserEvent::class.java
            "call.updated" -> io.getstream.android.video.api.generated.models.CallUpdatedEvent::class.java
            "call.user_feedback_submitted" -> io.getstream.android.video.api.generated.models.CallUserFeedbackSubmittedEvent::class.java
            "call.user_muted" -> io.getstream.android.video.api.generated.models.CallUserMutedEvent::class.java
            "connection.error" -> io.getstream.android.video.api.generated.models.ConnectionErrorEvent::class.java
            "connection.ok" -> io.getstream.android.video.api.generated.models.ConnectedEvent::class.java
            "custom" -> io.getstream.android.video.api.generated.models.CustomVideoEvent::class.java
            "health.check" -> io.getstream.android.video.api.generated.models.HealthCheckEvent::class.java
            "ingress.error" -> io.getstream.android.video.api.generated.models.IngressErrorEvent::class.java
            "ingress.started" -> io.getstream.android.video.api.generated.models.IngressStartedEvent::class.java
            "ingress.stopped" -> io.getstream.android.video.api.generated.models.IngressStoppedEvent::class.java
            "user.banned" -> io.getstream.android.video.api.generated.models.UserBannedEvent::class.java
            "user.deactivated" -> io.getstream.android.video.api.generated.models.UserDeactivatedEvent::class.java
            "user.deleted" -> io.getstream.android.video.api.generated.models.UserDeletedEvent::class.java
            "user.presence.changed" -> io.getstream.android.video.api.generated.models.UserPresenceChangedEvent::class.java
            "user.reactivated" -> io.getstream.android.video.api.generated.models.UserReactivatedEvent::class.java
            "user.unbanned" -> io.getstream.android.video.api.generated.models.UserUnbannedEvent::class.java
            "user.updated" -> io.getstream.android.video.api.generated.models.UserUpdatedEvent::class.java
            else -> UnsupportedVideoEvent::class.java       
        }
    }
}

public class UnsupportedVideoEvent(public val type: String) : VideoEvent() {
    override fun getEventType(): String {
        return type
    }
}

public class UnsupportedVideoEventException(public val type: String) : Exception()
