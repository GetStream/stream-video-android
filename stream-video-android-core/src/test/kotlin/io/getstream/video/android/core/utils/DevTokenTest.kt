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

package io.getstream.video.android.core.utils

import android.util.Base64
import com.google.common.truth.Truth.assertThat
import org.json.JSONObject
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
class DevTokenTest {

    @Test
    fun `devToken round-trips the user id`() {
        val userId = "jack"

        assertThat(decodeUserId(TokenUtils.devToken(userId))).isEqualTo(userId)
    }

    @Test
    fun `devToken escapes special characters in the user id`() {
        val userId = "user\"with\\quotes"

        assertThat(decodeUserId(TokenUtils.devToken(userId))).isEqualTo(userId)
    }

    @Test
    fun `devToken rejects an empty user id`() {
        assertThrows(IllegalArgumentException::class.java) { TokenUtils.devToken("") }
    }

    private fun decodeUserId(token: String): String {
        val payload = token.split(".")[1]
        val json = String(Base64.decode(payload, Base64.DEFAULT), StandardCharsets.UTF_8)
        return JSONObject(json).getString("user_id")
    }
}
