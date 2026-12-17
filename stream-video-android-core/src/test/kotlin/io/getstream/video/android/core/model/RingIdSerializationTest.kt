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

package io.getstream.video.android.core.model

import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.jakewharton.threetenabp.AndroidThreeTen
import io.getstream.android.video.generated.infrastructure.Serializer
import io.getstream.android.video.generated.models.AcceptCallRequest
import io.getstream.android.video.generated.models.CallRingEvent
import io.getstream.android.video.generated.models.JoinCallRequest
import io.getstream.android.video.generated.models.RejectCallRequest
import io.getstream.android.video.generated.models.RingCallResponse
import io.getstream.android.video.generated.models.VideoEvent
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.base.toResponse
import io.getstream.video.android.core.utils.toResponse
import io.getstream.video.android.model.User
import io.mockk.every
import io.mockk.mockk
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.threeten.bp.Clock
import org.threeten.bp.OffsetDateTime

/**
 * The `ring_id` field on the wire: read from the ring event and the ring response, written on
 * accept, reject and join only when a ring id is known.
 */
@RunWith(RobolectricTestRunner::class)
class RingIdSerializationTest {

    private val moshi = Serializer.moshi

    @Before
    fun setUp() {
        AndroidThreeTen.init(ApplicationProvider.getApplicationContext())
    }

    @Test
    fun `join request carries ring_id only when set`() {
        val adapter = moshi.adapter(JoinCallRequest::class.java)

        assertThat(adapter.toJson(JoinCallRequest(location = "AMS", ringId = "ring-1")))
            .contains("\"ring_id\":\"ring-1\"")
        assertThat(adapter.toJson(JoinCallRequest(location = "AMS")))
            .doesNotContain("ring_id")
    }

    @Test
    fun `reject request without a ring id is unchanged`() {
        val adapter = moshi.adapter(RejectCallRequest::class.java)

        assertThat(adapter.toJson(RejectCallRequest(reason = "decline")))
            .isEqualTo("""{"reason":"decline"}""")
        assertThat(adapter.toJson(RejectCallRequest(reason = "decline", ringId = "ring-1")))
            .isEqualTo("""{"reason":"decline","ring_id":"ring-1"}""")
    }

    @Test
    fun `accept request carries the ring id`() {
        assertThat(moshi.adapter(AcceptCallRequest::class.java).toJson(AcceptCallRequest("ring-1")))
            .isEqualTo("""{"ring_id":"ring-1"}""")
    }

    @Test
    fun `ring response reads ring_id and tolerates its absence`() {
        val adapter = moshi.adapter(RingCallResponse::class.java)

        assertThat(
            adapter.fromJson(
                """{"duration":"1ms","members_ids":["a"],"ring_id":"ring-1"}""",
            )?.ringId,
        )
            .isEqualTo("ring-1")
        assertThat(adapter.fromJson("""{"duration":"1ms","members_ids":["a"]}""")?.ringId)
            .isNull()
    }

    @Test
    fun `call ring event reads ring_id and tolerates its absence`() {
        val adapter = moshi.adapter(VideoEvent::class.java)
        val json = moshi.adapter(CallRingEvent::class.java).toJson(ringEvent(ringId = "ring-1"))
        assertThat(json).contains("\"ring_id\":\"ring-1\"")

        val withId = adapter.fromJson(json)
        val withoutId = adapter.fromJson(json.replace(",\"ring_id\":\"ring-1\"", ""))

        assertThat((withId as CallRingEvent).ringId).isEqualTo("ring-1")
        assertThat((withoutId as CallRingEvent).ringId).isNull()
    }

    private fun ringEvent(ringId: String?): CallRingEvent {
        val now = OffsetDateTime.now(Clock.systemUTC())
        val caller = User(id = "caller", createdAt = now, updatedAt = now).toResponse()
        val call = mockk<Call>(relaxed = true) {
            every { type } returns "default"
            every { id } returns "123"
            every { cid } returns "default:123"
        }
        return CallRingEvent(
            callCid = "default:123",
            createdAt = now,
            sessionId = "session-1",
            video = true,
            call = call.toResponse(caller),
            user = caller,
            type = "call.ring",
            ringId = ringId,
        )
    }
}
