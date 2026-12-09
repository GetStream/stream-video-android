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

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

class IncomingAudioPreferenceTest {

    @Test
    fun `defaults to enabled for all sessions and unresolved streams`() {
        val preference = IncomingAudioPreference()

        assertThat(preference.isDefaultEnabled()).isTrue()
        assertThat(preference.isEnabledFor("s1")).isTrue()
        assertThat(preference.isEnabledForUnresolvedSession()).isTrue()
    }

    @Test
    fun `call-wide update disables all sessions and clears prior per-session overrides`() {
        val preference = IncomingAudioPreference()
        preference.update(enabled = false, sessionIds = listOf("s1"))
        assertThat(preference.isEnabledFor("s1")).isFalse()
        assertThat(preference.isEnabledFor("s2")).isTrue()

        preference.update(enabled = true, sessionIds = null)
        assertThat(preference.isEnabledFor("s1")).isTrue()
        assertThat(preference.isEnabledFor("s2")).isTrue()
        assertThat(preference.isEnabledForUnresolvedSession()).isTrue()

        preference.update(enabled = true, sessionIds = listOf("s1"))
        preference.update(enabled = false, sessionIds = null)
        assertThat(preference.isEnabledFor("s1")).isFalse()
        assertThat(preference.isEnabledFor("s2")).isFalse()
        assertThat(preference.isEnabledForUnresolvedSession()).isFalse()
    }

    @Test
    fun `per-session mute keeps unresolved streams disabled until session is resolved`() {
        val preference = IncomingAudioPreference()

        preference.update(enabled = false, sessionIds = listOf("s1"))

        assertThat(preference.isDefaultEnabled()).isTrue()
        assertThat(preference.isEnabledFor("s1")).isFalse()
        assertThat(preference.isEnabledFor("s2")).isTrue()
        assertThat(preference.isEnabledForUnresolvedSession()).isFalse()
    }

    @Test
    fun `applyFor retries and converges when a concurrent mute races with apply`() {
        val preference = IncomingAudioPreference()
        val enteredApply = CountDownLatch(1)
        val muteCompleted = CountDownLatch(1)
        val observedValues = mutableListOf<Boolean>()

        val applier = thread {
            preference.applyFor("s1") { enabled ->
                observedValues.add(enabled)
                if (observedValues.size == 1) {
                    enteredApply.countDown()
                    muteCompleted.await()
                }
            }
        }

        enteredApply.await()
        preference.update(enabled = false, sessionIds = null)
        muteCompleted.countDown()
        applier.join()

        assertThat(observedValues).containsExactly(true, false).inOrder()
    }
}
