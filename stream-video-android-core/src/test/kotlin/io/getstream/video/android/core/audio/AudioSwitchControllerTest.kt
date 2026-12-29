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

package io.getstream.video.android.core.audio

import android.content.Context
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.just
import io.mockk.mockkConstructor
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import kotlin.test.Test
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AudioSwitchControllerTest {

    private lateinit var context: Context
    private lateinit var listener: StreamAudioDeviceChangeListener
    private lateinit var controller: AudioSwitchController

    @Before
    fun setup() {
        context = RuntimeEnvironment.getApplication()
        mockkConstructor(StreamAudioSwitch::class)
        every { anyConstructed<StreamAudioSwitch>().start(any()) } just runs
        every { anyConstructed<StreamAudioSwitch>().stop() } just runs
        every { anyConstructed<StreamAudioSwitch>().stopKeepingAudioRouting() } just runs
        every { anyConstructed<StreamAudioSwitch>().stopAbandoningOwnFocusKeepingRoute() } just runs
        every { anyConstructed<StreamAudioSwitch>().selectDevice(any()) } just runs
        every { anyConstructed<StreamAudioSwitch>().hasDeferredRouting() } returns true

        listener = { _, _ -> }
        controller = AudioSwitchController(context, emptyList(), listener)
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `start should create and start StreamAudioSwitch`() {
        controller.start()

        verify { anyConstructed<StreamAudioSwitch>().start(listener) }
    }

    @Test
    fun `start should not create StreamAudioSwitch twice`() {
        controller.start()
        controller.start()

        verify(exactly = 1) { anyConstructed<StreamAudioSwitch>().start(any()) }
    }

    @Test
    fun `stop should call stop on StreamAudioSwitch`() {
        controller.start()

        controller.stop()

        verify { anyConstructed<StreamAudioSwitch>().stop() }
    }

    @Test
    fun `selectDevice should delegate to StreamAudioSwitch`() {
        controller.start()

        val device = StreamAudioDevice.Speakerphone()

        controller.selectDevice(device)

        verify { anyConstructed<StreamAudioSwitch>().selectDevice(device) }
    }

    @Test
    fun `selectDevice should do nothing if not started`() {
        val device = StreamAudioDevice.Speakerphone()

        controller.selectDevice(device)

        verify(exactly = 0) { anyConstructed<StreamAudioSwitch>().selectDevice(any()) }
    }

    @Test
    fun `stop without releasing active routing tears down tracking but keeps the audio routing`() {
        controller.start()

        controller.stop(releaseActiveAudioRouting = false)

        verify(exactly = 1) { anyConstructed<StreamAudioSwitch>().stopKeepingAudioRouting() }
        verify(exactly = 0) { anyConstructed<StreamAudioSwitch>().stop() }
    }

    @Test
    fun `stop releasing active routing stops AudioSwitch`() {
        controller.start()

        controller.stop(releaseActiveAudioRouting = true)

        verify(exactly = 1) { anyConstructed<StreamAudioSwitch>().stop() }
        verify(exactly = 0) { anyConstructed<StreamAudioSwitch>().stopKeepingAudioRouting() }
    }

    @Test
    fun `stop after stop without releasing releases the retained switch`() {
        controller.start()
        controller.stop(releaseActiveAudioRouting = false)
        verify(exactly = 0) { anyConstructed<StreamAudioSwitch>().stop() }

        controller.stop(releaseActiveAudioRouting = true)

        verify(exactly = 1) { anyConstructed<StreamAudioSwitch>().stop() }
    }

    @Test
    fun `a switch holding nothing is not retained`() {
        every { anyConstructed<StreamAudioSwitch>().hasDeferredRouting() } returns false
        controller.start()
        controller.stop(releaseActiveAudioRouting = false)

        controller.stop(releaseActiveAudioRouting = true)

        verify(exactly = 0) { anyConstructed<StreamAudioSwitch>().stop() }
    }

    @Test
    fun `retained switches are released only once`() {
        controller.start()
        controller.stop(releaseActiveAudioRouting = false)

        controller.stop(releaseActiveAudioRouting = true)
        controller.stop(releaseActiveAudioRouting = true)

        verify(exactly = 1) { anyConstructed<StreamAudioSwitch>().stop() }
    }

    @Test
    fun `retained switches are released in reverse order even if one throws`() {
        val stopped = mutableListOf<Any>()
        val keptOrder = mutableListOf<Any>()
        every { anyConstructed<StreamAudioSwitch>().stopKeepingAudioRouting() } answers {
            keptOrder.add(self)
        }
        every { anyConstructed<StreamAudioSwitch>().stop() } answers {
            stopped.add(self)
            if (self === keptOrder.last()) throw IllegalStateException("latest fails")
            Unit
        }
        repeat(3) {
            controller.start()
            controller.stop(releaseActiveAudioRouting = false)
        }

        controller.stop(releaseActiveAudioRouting = true)

        assertThat(stopped).containsExactlyElementsIn(keptOrder.reversed()).inOrder()
    }

    @Test
    fun `a failing active switch does not stop retained switches from being released`() {
        val stopped = mutableListOf<Any>()
        every { anyConstructed<StreamAudioSwitch>().stop() } answers {
            stopped.add(self)
            if (stopped.size == 1) throw IllegalStateException("active fails")
            Unit
        }
        controller.start()
        controller.stop(releaseActiveAudioRouting = false)
        controller.start()

        controller.stop(releaseActiveAudioRouting = true)

        assertThat(stopped).hasSize(2)
    }

    @Test
    fun `a failing stop without releasing still retains the switch`() {
        every { anyConstructed<StreamAudioSwitch>().stopKeepingAudioRouting() } throws
            IllegalStateException("fails")
        controller.start()

        controller.stop(releaseActiveAudioRouting = false)
        controller.stop(releaseActiveAudioRouting = true)

        verify(exactly = 1) { anyConstructed<StreamAudioSwitch>().stop() }
    }

    @Test
    fun `stop abandoning own focus does not fully stop or retain the switch`() {
        controller.start()

        controller.stopAbandoningOwnFocusKeepingRoute()
        controller.stop(releaseActiveAudioRouting = true)

        verify(exactly = 1) {
            anyConstructed<StreamAudioSwitch>().stopAbandoningOwnFocusKeepingRoute()
        }
        verify(exactly = 0) { anyConstructed<StreamAudioSwitch>().stop() }
        verify(exactly = 0) { anyConstructed<StreamAudioSwitch>().stopKeepingAudioRouting() }
    }

    @Test
    fun `stop abandoning own focus drains a switch retained by a non-releasing stop`() {
        controller.start()
        controller.stop(releaseActiveAudioRouting = false)

        controller.stopAbandoningOwnFocusKeepingRoute()
        controller.stop(releaseActiveAudioRouting = true)

        verify(exactly = 1) {
            anyConstructed<StreamAudioSwitch>().stopAbandoningOwnFocusKeepingRoute()
        }
        verify(exactly = 0) { anyConstructed<StreamAudioSwitch>().stop() }
    }

    @Test
    fun `a controller whose switch failed to start can start again`() {
        var failures = 1
        every { anyConstructed<StreamAudioSwitch>().start(any()) } answers {
            if (failures-- > 0) throw IllegalStateException("start fails")
            Unit
        }

        assertFailsWith<IllegalStateException> { controller.start() }
        controller.start()

        verify(exactly = 2) { anyConstructed<StreamAudioSwitch>().start(any()) }
        controller.selectDevice(StreamAudioDevice.Speakerphone())
        verify(exactly = 1) { anyConstructed<StreamAudioSwitch>().selectDevice(any()) }
    }
}
