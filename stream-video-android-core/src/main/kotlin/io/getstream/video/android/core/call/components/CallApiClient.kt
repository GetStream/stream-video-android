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

package io.getstream.video.android.core.call.components

import io.getstream.android.video.api.generated.models.AcceptCallResponse
import io.getstream.android.video.api.generated.models.BlockUserResponse
import io.getstream.android.video.api.generated.models.CallSettingsRequest
import io.getstream.android.video.api.generated.models.GetCallResponse
import io.getstream.android.video.api.generated.models.GetCallRingStateResponse
import io.getstream.android.video.api.generated.models.GetOrCreateCallResponse
import io.getstream.android.video.api.generated.models.GoLiveResponse
import io.getstream.android.video.api.generated.models.JoinCallResponse
import io.getstream.android.video.api.generated.models.KickUserResponse
import io.getstream.android.video.api.generated.models.ListRecordingsResponse
import io.getstream.android.video.api.generated.models.ListTranscriptionsResponse
import io.getstream.android.video.api.generated.models.MemberRequest
import io.getstream.android.video.api.generated.models.MuteUsersResponse
import io.getstream.android.video.api.generated.models.PinResponse
import io.getstream.android.video.api.generated.models.RejectCallResponse
import io.getstream.android.video.api.generated.models.RingCallRequest
import io.getstream.android.video.api.generated.models.RingCallResponse
import io.getstream.android.video.api.generated.models.SendCallEventResponse
import io.getstream.android.video.api.generated.models.SendVideoReactionResponse
import io.getstream.android.video.api.generated.models.StartClosedCaptionsResponse
import io.getstream.android.video.api.generated.models.StartTranscriptionResponse
import io.getstream.android.video.api.generated.models.StopClosedCaptionsResponse
import io.getstream.android.video.api.generated.models.StopLiveResponse
import io.getstream.android.video.api.generated.models.StopTranscriptionResponse
import io.getstream.android.video.api.generated.models.UnpinResponse
import io.getstream.android.video.api.generated.models.UpdateCallMembersRequest
import io.getstream.android.video.api.generated.models.UpdateCallMembersResponse
import io.getstream.android.video.api.generated.models.UpdateCallRequest
import io.getstream.android.video.api.generated.models.UpdateCallResponse
import io.getstream.android.video.api.generated.models.UpdateUserPermissionsResponse
import io.getstream.log.taggedLogger
import io.getstream.result.Error
import io.getstream.result.Result
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.CreateCallOptions
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.analytics.call.CallAnalytics
import io.getstream.video.android.core.analytics.call.observer.model.JoinAnalyticsModel
import io.getstream.video.android.core.model.MuteUsersData
import io.getstream.video.android.core.model.QueriedMembers
import io.getstream.video.android.core.model.RejectReason
import io.getstream.video.android.core.model.SortField
import io.getstream.video.android.core.model.UpdateUserPermissionsData
import io.getstream.video.android.core.recording.RecordingType
import io.getstream.video.android.core.utils.toQueriedMembers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.time.Instant

/**
 * Wraps all coordinator (REST) API calls for a call. Each method delegates to the
 * coordinator client and, where relevant, updates [CallState] from the response.
 *
 * This component holds no mutable call state — it is a stateless façade over the
 * coordinator endpoints, extracted from the call to keep the public class focused.
 */
internal class CallApiClient(
    private val type: String,
    private val id: String,
    private val state: CallState,
    private val clientImpl: StreamVideoClient,
    private val scope: CoroutineScope,
    private val callSessionId: () -> String,
    private val callRegistry: ClientCallRegistry,
    private val callAnalytics: CallAnalytics,
    private val sessionManager: CallSessionManager,
    // Used when a caller omits [e2ee] — rejoin and migrate. First join passes the flag
    // itself. The manager lives on Call and is attached after this client is built.
    private val e2eeRequested: () -> Boolean = { false },
    // Leave detaches the registry before the call job is cancelled. A create(ring=true)
    // response that lands in that window must not re-register the outgoing ring.
    private val hasLeaveStarted: () -> Boolean = { false },
    // Create's post-response writes do not suspend, so cancelling the call job cannot
    // stop them. The lock keeps leave from landing between the leave check and those writes.
    private val withLeaveLock: (() -> Unit) -> Unit = { it() },
) {
    private val logger by taggedLogger("Call:ApiClient:$type:$id")

    /**
     * Executes the coordinator join request. Shared by the join flow and the reconnect flow
     * (rejoin / migrate), which is why it lives here rather than in either of them.
     *
     * Only the first join passes [playbackCapabilities]. Rejoin and migrate recover an SFU
     * session, so they must always get SFU credentials back.
     */
    suspend fun joinRequest(
        create: CreateCallOptions? = null,
        location: String,
        migratingFrom: String? = null,
        migratingFromList: List<String>? = null,
        ring: Boolean = false,
        notify: Boolean = false,
        hintHighScaleLivestreamPublisher: Boolean? = null,
        joinAnalyticsModel: JoinAnalyticsModel,
        e2ee: Boolean? = null,
        playbackCapabilities: List<String>? = null,
    ): Result<JoinCallResponse> {
        val migratingFromList =
            migratingFromList ?: sessionManager.failedSfuIdsSnapshot().takeIf { it.isNotEmpty() }
        // First join passes [e2ee] so the request matches what the session will encrypt.
        // Rejoin / migrate omit it and we reuse the manager that survived the reconnect.
        val requestE2ee = e2ee ?: e2eeRequested()
        logger.i {
            "[joinRequest] e2ee=$requestE2ee encryptionMode=${state.settings.value?.encryption?.mode}"
        }
        callAnalytics.joinAnalytics.onJoinRequestStart(
            joinAnalyticsModel.joinReason,
            joinAnalyticsModel.joinSource,
        )
        val result = clientImpl.joinCall(
            type, id,
            create = create != null,
            members = create?.memberRequestsFromIds(),
            custom = create?.custom,
            settingsOverride = create?.settings,
            startsAt = create?.startsAt,
            team = create?.team,
            ring = ring,
            notify = notify,
            location = location,
            migratingFrom = migratingFrom,
            migratingFromList = migratingFromList,
            hintHighScaleLivestreamPublisher = hintHighScaleLivestreamPublisher,
            e2ee = requestE2ee,
            playbackCapabilities = playbackCapabilities,
            unifiedSessionId = sessionManager.unifiedSessionId,
            ringId = knownRingId(),
        )
        result.onSuccess {
            callAnalytics.joinAnalytics.onJoinRequestSuccess(
                joinAnalyticsModel,
                it.call.currentSessionId,
            )
            state.updateFromResponse(it)
        }
        return result
    }

    suspend fun get(): Result<GetCallResponse> {
        val response = clientImpl.getCall(type, id)
        response.onSuccess {
            state.updateFromResponse(it)
        }
        return response
    }

    suspend fun create(
        memberIds: List<String>? = null,
        members: List<MemberRequest>? = null,
        custom: Map<String, Any>? = null,
        settings: CallSettingsRequest? = null,
        startsAt: Instant? = null,
        team: String? = null,
        ring: Boolean = false,
        notify: Boolean = false,
        video: Boolean? = null,
    ): Result<GetOrCreateCallResponse> {
        val response = if (members != null) {
            clientImpl.getOrCreateCallFullMembers(
                type = type,
                id = id,
                members = members,
                custom = custom,
                settingsOverride = settings,
                startsAt = startsAt,
                team = team,
                ring = ring,
                notify = notify,
                video = video,
            )
        } else {
            clientImpl.getOrCreateCall(
                type = type,
                id = id,
                memberIds = memberIds,
                custom = custom,
                settingsOverride = settings,
                startsAt = startsAt,
                team = team,
                ring = ring,
                notify = notify,
                video = video,
            )
        }

        var shouldAwaitOutgoingTelecom = false
        response.onSuccess {
            withLeaveLock {
                if (hasLeaveStarted()) {
                    logger.w {
                        "[create] Leave already started — skipping create state and ring registration"
                    }
                    return@withLeaveLock
                }
                // Ordering matters: updateFromResponse reads the client's ringing call, so this
                // call has to occupy that slot before the update and join the registry after it.
                if (ring) {
                    callRegistry.markRinging()
                }
                state.updateFromResponse(it)
                // updateFromResponse can leave() synchronously when the session is already
                // rejected. The leave lock is reentrant, so re-check before ringing again.
                if (ring && !hasLeaveStarted()) {
                    callRegistry.registerOutgoingRing()
                    shouldAwaitOutgoingTelecom = true
                }
            }
        }
        if (shouldAwaitOutgoingTelecom && !hasLeaveStarted()) {
            callRegistry.awaitOutgoingTelecomRegistration()
        }
        // A rejected-session response can leave() inside updateFromResponse. Returning the
        // HTTP success would race cleanup cancelling the call job, so pin Failure instead.
        return if (hasLeaveStarted()) {
            Result.Failure(Error.GenericError("Call was left before create finished"))
        } else {
            response
        }
    }

    suspend fun update(
        custom: Map<String, Any>? = null,
        settingsOverride: CallSettingsRequest? = null,
        startsAt: Instant? = null,
    ): Result<UpdateCallResponse> {
        val request = UpdateCallRequest(
            custom = custom,
            settingsOverride = settingsOverride,
            startsAt = startsAt,
        )
        val response = clientImpl.updateCall(type, id, request)
        response.onSuccess {
            state.updateFromResponse(it)
        }
        return response
    }

    suspend fun pinForEveryone(sessionId: String, userId: String): Result<PinResponse> {
        return clientImpl.pinForEveryone(type, id, sessionId, userId)
    }

    suspend fun unpinForEveryone(sessionId: String, userId: String): Result<UnpinResponse> {
        return clientImpl.unpinForEveryone(type, id, sessionId, userId)
    }

    /**
     * Reads who accepted, rejected or missed the ring for a call session, so a caller can
     * reconcile after a dropped `call.accepted`, `call.rejected` or `call.missed` event.
     *
     * @param callSessionId the session to read, taken from the `session_id` of the ring event
     * being reconciled. It is required rather than inferred: ending a call clears the call's
     * current session, so a session read live at this point would return empty state for
     * exactly the case this call exists to answer.
     */
    suspend fun getRingState(callSessionId: String): Result<GetCallRingStateResponse> {
        return clientImpl.getCallRingState(type, id, callSessionId)
    }

    suspend fun sendReaction(
        type: String,
        emoji: String? = null,
        custom: Map<String, Any>? = null,
    ): Result<SendVideoReactionResponse> {
        return clientImpl.sendReaction(this.type, id, type, emoji, custom)
    }

    suspend fun queryMembers(
        filter: Map<String, Any>,
        sort: List<SortField> = mutableListOf(SortField.Desc("created_at")),
        limit: Int = 25,
        prev: String? = null,
        next: String? = null,
    ): Result<QueriedMembers> {
        return clientImpl.queryMembersInternal(
            type = type,
            id = id,
            filter = filter,
            sort = sort,
            prev = prev,
            next = next,
            limit = limit,
        ).onSuccess { state.updateFromResponse(it) }.map { it.toQueriedMembers() }
    }

    suspend fun muteAllUsers(
        audio: Boolean = true,
        video: Boolean = false,
        screenShare: Boolean = false,
    ): Result<MuteUsersResponse> {
        val request = MuteUsersData(
            muteAllUsers = true,
            audio = audio,
            video = video,
            screenShare = screenShare,
        )
        return clientImpl.muteUsers(type, id, request)
    }

    suspend fun goLive(
        startHls: Boolean = false,
        startRecording: Boolean = false,
        startTranscription: Boolean = false,
    ): Result<GoLiveResponse> {
        val result = clientImpl.goLive(
            type = type,
            id = id,
            startHls = startHls,
            startRecording = startRecording,
            startTranscription = startTranscription,
        )
        result.onSuccess { state.updateFromResponse(it) }

        return result
    }

    suspend fun stopLive(): Result<StopLiveResponse> {
        val result = clientImpl.stopLive(type, id)
        result.onSuccess { state.updateFromResponse(it) }
        return result
    }

    suspend fun sendCustomEvent(data: Map<String, Any>): Result<SendCallEventResponse> {
        return clientImpl.sendCustomEvent(type, id, data)
    }

    suspend fun requestPermissions(vararg permission: String): Result<Unit> {
        return clientImpl.requestPermissions(type, id, permission.toList())
    }

    suspend fun startRecording(recordingType: RecordingType): Result<Unit> {
        return clientImpl.startRecording(type, id, recordingType = recordingType)
    }

    suspend fun stopRecording(recordingType: RecordingType): Result<Unit> {
        return clientImpl.stopRecording(type, id, recordingType)
    }

    suspend fun startHLS(): Result<Unit> {
        return clientImpl.startBroadcasting(type, id)
            .onSuccess {
                state.updateFromResponse(it)
            }
            .map { }
    }

    suspend fun stopHLS(): Result<Unit> {
        return clientImpl.stopBroadcasting(type, id)
    }

    suspend fun blockUser(userId: String): Result<BlockUserResponse> {
        return clientImpl.blockUser(type, id, userId)
    }

    suspend fun removeMembers(userIds: List<String>): Result<UpdateCallMembersResponse> {
        val request = UpdateCallMembersRequest(removeMembers = userIds)
        return clientImpl.updateMembers(type, id, request)
    }

    suspend fun grantPermissions(
        userId: String,
        permissions: List<String>,
    ): Result<UpdateUserPermissionsResponse> {
        val request = UpdateUserPermissionsData(
            userId = userId,
            grantedPermissions = permissions,
        )
        return clientImpl.updateUserPermissions(type, id, request)
    }

    suspend fun revokePermissions(
        userId: String,
        permissions: List<String>,
    ): Result<UpdateUserPermissionsResponse> {
        val request = UpdateUserPermissionsData(
            userId = userId,
            revokedPermissions = permissions,
        )
        return clientImpl.updateUserPermissions(type, id, request)
    }

    suspend fun updateMembers(memberRequests: List<MemberRequest>): Result<UpdateCallMembersResponse> {
        val request = UpdateCallMembersRequest(updateMembers = memberRequests)
        return clientImpl.updateMembers(type, id, request)
    }

    suspend fun listRecordings(sessionId: String? = null): Result<ListRecordingsResponse> {
        return clientImpl.listRecordings(type, id, sessionId)
    }

    suspend fun kickUser(
        userId: String,
        block: Boolean = false,
    ): Result<KickUserResponse> = clientImpl.kickUser(
        type,
        id,
        userId,
        block,
    )

    suspend fun muteUser(
        userId: String,
        audio: Boolean = true,
        video: Boolean = false,
        screenShare: Boolean = false,
    ): Result<MuteUsersResponse> {
        val request = MuteUsersData(
            users = listOf(userId),
            muteAllUsers = false,
            audio = audio,
            video = video,
            screenShare = screenShare,
        )
        return clientImpl.muteUsers(type, id, request)
    }

    suspend fun muteUsers(
        userIds: List<String>,
        audio: Boolean = true,
        video: Boolean = false,
        screenShare: Boolean = false,
    ): Result<MuteUsersResponse> {
        val request = MuteUsersData(
            users = userIds,
            muteAllUsers = false,
            audio = audio,
            video = video,
            screenShare = screenShare,
        )
        return clientImpl.muteUsers(type, id, request)
    }

    suspend fun ring(): Result<GetCallResponse> {
        logger.d { "[ring] #ringing; no args" }
        return clientImpl.ring(type, id)
    }

    suspend fun ring(ringCallRequest: RingCallRequest): Result<RingCallResponse> {
        logger.d { "[ring] #ringing ringCallRequest: $ringCallRequest" }
        return clientImpl.ring(type, id, ringCallRequest)
            .onSuccess { state.updateFromResponse(it) }
    }

    suspend fun notify(): Result<GetCallResponse> {
        logger.d { "[notify] #ringing; no args" }
        return clientImpl.notify(type, id)
    }

    suspend fun accept(): Result<AcceptCallResponse> {
        logger.d { "[accept] #ringing; no args, call_id:$id" }
        var leaveBlocked = false
        withLeaveLock {
            if (hasLeaveStarted()) {
                logger.w { "[accept] Leave already started — skipping accept state" }
                leaveBlocked = true
                return@withLeaveLock
            }
            state.acceptedOnThisDevice = true
            callRegistry.markAccepted()
        }
        if (leaveBlocked) {
            return Result.Failure(Error.GenericError("Call was left before accept finished"))
        }
        val response = clientImpl.accept(type, id, ringId = knownRingId())
        return if (hasLeaveStarted()) {
            Result.Failure(Error.GenericError("Call was left before accept finished"))
        } else {
            response
        }
    }

    suspend fun reject(reason: RejectReason? = null): Result<RejectCallResponse> {
        logger.d { "[reject] #ringing; rejectReason: $reason, call_id:$id" }
        return clientImpl.reject(type, id, reason, ringId = knownRingId())
    }

    /** The ring id to send back, or null so the request stays as it was without one. */
    private fun knownRingId(): String? = state.ringId()?.takeIf { it.isNotBlank() }

    fun collectUserFeedback(
        rating: Int,
        reason: String? = null,
        custom: Map<String, Any>? = null,
    ) {
        scope.launch {
            clientImpl.collectFeedback(
                callType = type,
                id = id,
                sessionId = callSessionId(),
                rating = rating,
                reason = reason,
                custom = custom,
            )
        }
    }

    suspend fun startTranscription(): Result<StartTranscriptionResponse> {
        return clientImpl.startTranscription(type, id)
    }

    suspend fun stopTranscription(): Result<StopTranscriptionResponse> {
        return clientImpl.stopTranscription(type, id)
    }

    suspend fun listTranscription(): Result<ListTranscriptionsResponse> {
        return clientImpl.listTranscription(type, id)
    }

    suspend fun startClosedCaptions(): Result<StartClosedCaptionsResponse> {
        return clientImpl.startClosedCaptions(type, id)
    }

    suspend fun stopClosedCaptions(): Result<StopClosedCaptionsResponse> {
        return clientImpl.stopClosedCaptions(type, id)
    }
}
