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

package io.getstream.video.android.core.internal.module

import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.core.StreamVideoBuilder
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.model.User
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CoordinatorConnectionModuleTimeoutTest {

    @After
    fun tearDown() {
        StreamVideo.removeClient()
    }

    @Test
    fun `default builder connection timeout is 10 seconds and bounds every coordinator request phase`() {
        val client = StreamVideoBuilder(
            context = ApplicationProvider.getApplicationContext(),
            apiKey = "api-key",
            user = User.anonymous(),
            token = "token",
            ensureSingleInstance = false,
            enableStatsReporting = false,
        ).build() as StreamVideoClient

        assertThat(client.connectionTimeoutInMs).isEqualTo(10_000L)

        val http = client.coordinatorConnectionModule.http
        assertThat(http.connectTimeoutMillis).isEqualTo(10_000)
        assertThat(http.readTimeoutMillis).isEqualTo(10_000)
        assertThat(http.writeTimeoutMillis).isEqualTo(10_000)
        assertThat(http.callTimeoutMillis).isEqualTo(10_000)
    }
}
