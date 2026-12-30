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

import com.google.common.truth.Truth.assertThat
import io.getstream.android.video.api.generated.models.CreateDeviceRequest
import io.getstream.android.video.internal.generated.infrastructure.Serializer
import org.junit.Test

/**
 * The `id_type` field on the wire: written only when the device id is not a registration token.
 */
class CreateDeviceRequestSerializationTest {

    private val adapter = Serializer.moshi.adapter(CreateDeviceRequest::class.java)

    @Test
    fun `token device request is unchanged`() {
        val request = CreateDeviceRequest(
            id = "token",
            pushProvider = CreateDeviceRequest.PushProvider.Firebase,
            pushProviderName = "firebase",
        )

        assertThat(adapter.toJson(request))
            .isEqualTo(
                """{"id":"token","push_provider":"firebase","push_provider_name":"firebase"}""",
            )
    }

    @Test
    fun `FID device request carries id_type fid`() {
        val request = CreateDeviceRequest(
            id = "fid",
            pushProvider = CreateDeviceRequest.PushProvider.Firebase,
            pushProviderName = "firebase",
            idType = CreateDeviceRequest.IdType.Fid,
        )

        assertThat(adapter.toJson(request))
            .isEqualTo(
                """{"id":"fid","push_provider":"firebase","push_provider_name":"firebase","id_type":"fid"}""",
            )
    }
}
