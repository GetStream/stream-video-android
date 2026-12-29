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

import io.getstream.video.android.core.StreamVideo
import io.getstream.video.android.core.StreamVideoClient
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import kotlin.test.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AudioSwitchCoroutineDecoratorTest {

    private val controller = mockk<AudioSwitchController>(relaxed = true)

    private val audioExecutionContext = mockk<AudioExecutionContext>(relaxed = true)
    private val client = mockk<StreamVideoClient>(relaxed = true)

    private lateinit var handler: AudioSwitchDecorator

    @Before
    fun setup() {
        mockkObject(StreamVideo)

        every { StreamVideo.instanceOrNull() } returns client
        every { client.getAudioContext() } returns audioExecutionContext

        handler = AudioSwitchDecorator(controller)
    }

    @Test
    fun `start should delegate to controller`() = runTest {
        every { audioExecutionContext.createChildScope() } returns this

        handler.start()

        advanceUntilIdle()

        verify { controller.start() }
    }

    @Test
    fun `stop should delegate to controller`() = runTest {
        every { audioExecutionContext.createChildScope() } returns this

        handler.stop()

        advanceUntilIdle()

        verify { controller.stop() }
    }

    @Test
    fun `stop with releaseActiveAudioRouting false should delegate without releasing routing`() =
        runTest {
            every { audioExecutionContext.createChildScope() } returns this

            handler.stop(releaseActiveAudioRouting = false)

            advanceUntilIdle()

            verify(exactly = 1) { controller.stop(releaseActiveAudioRouting = false) }
            verify(exactly = 0) { controller.stop() }
        }

    @Test
    fun `stop abandoning own focus should delegate without a full stop`() = runTest {
        every { audioExecutionContext.createChildScope() } returns this

        handler.stopAbandoningOwnFocusKeepingRoute()

        advanceUntilIdle()

        verify(exactly = 1) { controller.stopAbandoningOwnFocusKeepingRoute() }
        verify(exactly = 0) { controller.stop() }
        verify(exactly = 0) { controller.stop(releaseActiveAudioRouting = false) }
    }

    @Test
    fun `stop abandoning own focus still runs when the audio scope is missing`() = runTest {
        every { audioExecutionContext.createChildScope() } returns null

        handler.stopAbandoningOwnFocusKeepingRoute()

        verify(exactly = 1) { controller.stopAbandoningOwnFocusKeepingRoute() }
    }

    @Test
    fun `stop with releaseActiveAudioRouting true should delegate to full stop`() = runTest {
        every { audioExecutionContext.createChildScope() } returns this

        handler.stop(releaseActiveAudioRouting = true)

        advanceUntilIdle()

        verify(exactly = 1) { controller.stop() }
        verify(exactly = 0) { controller.stop(releaseActiveAudioRouting = false) }
    }

    @Test
    fun `selectDevice should delegate to controller`() = runTest {
        every { audioExecutionContext.createChildScope() } returns this

        val device = StreamAudioDevice.Speakerphone()

        handler.selectDevice(device)

        advanceUntilIdle()

        verify { controller.selectDevice(device) }
    }

    @Test
    fun `should not call controller when scope is null`() = runTest {
        every { audioExecutionContext.createChildScope() } returns null

        handler.start()
        handler.stop()
        handler.selectDevice(null)

        advanceUntilIdle()

        verify(exactly = 0) { controller.start() }
        verify(exactly = 0) { controller.stop() }
        verify(exactly = 0) { controller.selectDevice(any()) }
    }

    @Test
    fun `should reuse existing active scope`() = runTest {
        val scope = TestScope()
        every { audioExecutionContext.createChildScope() } returns scope

        handler.start()
        handler.selectDevice(null)
        handler.stop()

        advanceUntilIdle()

        verify(exactly = 1) { audioExecutionContext.createChildScope() }
    }

    @Test
    fun `should recreate scope if previous is cancelled`() = runTest {
        val scope1 = TestScope()
        val scope2 = TestScope()

        every { audioExecutionContext.createChildScope() } returnsMany listOf(scope1, scope2)

        handler.start()
        scope1.cancel() // simulate lifecycle end

        handler.selectDevice(null)

        advanceUntilIdle()

        verify(exactly = 2) { audioExecutionContext.createChildScope() }
    }

    @Test
    fun `ensureScope should not create multiple scopes under concurrency`() = runTest {
        val scope = TestScope()
        every { audioExecutionContext.createChildScope() } returns scope

        coroutineScope {
            repeat(10) {
                launch {
                    handler.start()
                }
            }
        }

        advanceUntilIdle()

        verify(exactly = 1) { audioExecutionContext.createChildScope() }
    }

    @Test
    fun `deferred stop runs afterStop after the controller stops`() = runTest {
        every { audioExecutionContext.createChildScope() } returns this
        val order = mutableListOf<String>()
        every { controller.stop(releaseActiveAudioRouting = false) } answers {
            order.add("stop")
        }

        handler.stop(releaseActiveAudioRouting = false) {
            order.add("afterStop")
        }
        advanceUntilIdle()

        kotlin.test.assertEquals(listOf("stop", "afterStop"), order)
        verify(exactly = 0) { controller.stop() }
    }

    @Test
    fun `deferred stop runs afterStop when the controller stop throws`() = runTest {
        val audioScope = CoroutineScope(
            coroutineContext.minusKey(Job) + SupervisorJob() + CoroutineExceptionHandler { _, _ -> },
        )
        every { audioExecutionContext.createChildScope() } returns audioScope
        val order = mutableListOf<String>()
        every { controller.stop(releaseActiveAudioRouting = false) } answers {
            order.add("stop")
            throw IllegalStateException("stop failed")
        }

        handler.stop(releaseActiveAudioRouting = false) {
            order.add("afterStop")
        }
        advanceUntilIdle()

        kotlin.test.assertEquals(listOf("stop", "afterStop"), order)
        audioScope.cancel()
    }

    @Test
    fun `deferred stop runs afterStop when the audio scope is missing`() = runTest {
        every { audioExecutionContext.createChildScope() } returns null
        var ran = false

        handler.stop(releaseActiveAudioRouting = false) {
            ran = true
        }

        kotlin.test.assertTrue(ran)
        verify(exactly = 0) { controller.stop(any()) }
        verify(exactly = 0) { controller.stop() }
    }

    @Test
    fun `deferred stop runs afterStop once when the audio scope is cancelled before launch`() =
        runTest {
            val cancelledScope = CoroutineScope(
                coroutineContext.minusKey(Job) + Job().apply { cancel() },
            )
            every { audioExecutionContext.createChildScope() } returns cancelledScope
            val order = mutableListOf<String>()
            every { controller.stop(releaseActiveAudioRouting = false) } answers {
                order.add("stop")
            }

            handler.stop(releaseActiveAudioRouting = false) {
                order.add("afterStop")
            }
            advanceUntilIdle()

            kotlin.test.assertEquals(listOf("stop", "afterStop"), order)
        }

    @Test
    fun `deferred stop runs afterStop without throwing when launch fails synchronously`() =
        runTest {
            val failingDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(
                    context: kotlin.coroutines.CoroutineContext,
                    block: Runnable,
                ) {
                    throw java.util.concurrent.RejectedExecutionException("dispatcher shut down")
                }
            }
            val failingScope = CoroutineScope(SupervisorJob() + failingDispatcher)
            every { audioExecutionContext.createChildScope() } returns failingScope
            var afterStopCount = 0

            handler.stop(releaseActiveAudioRouting = false) {
                afterStopCount += 1
            }

            kotlin.test.assertEquals(1, afterStopCount)
            failingScope.cancel()
        }

    @Test
    fun `no-arg stop catches controller failure without propagating uncaught exception`() = runTest {
        var uncaught: Throwable? = null
        val audioScope = CoroutineScope(
            coroutineContext.minusKey(Job) +
                SupervisorJob() +
                CoroutineExceptionHandler { _, throwable -> uncaught = throwable },
        )
        every { audioExecutionContext.createChildScope() } returns audioScope
        every { controller.stop() } throws IllegalStateException("stop failed")

        handler.stop()
        advanceUntilIdle()

        verify(exactly = 1) { controller.stop() }
        kotlin.test.assertNull(uncaught)
        audioScope.cancel()
    }

    @Test
    fun `no-arg stop catches synchronous launch failure without throwing`() = runTest {
        val failingDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(
                context: kotlin.coroutines.CoroutineContext,
                block: Runnable,
            ) {
                throw java.util.concurrent.RejectedExecutionException("dispatcher shut down")
            }
        }
        val failingScope = CoroutineScope(SupervisorJob() + failingDispatcher)
        every { audioExecutionContext.createChildScope() } returns failingScope

        handler.stop()

        failingScope.cancel()
    }

    @Test
    fun `start catches controller failure and synchronous launch failure without throwing`() =
        runTest {
            var uncaught: Throwable? = null
            val audioScope = CoroutineScope(
                coroutineContext.minusKey(Job) +
                    SupervisorJob() +
                    CoroutineExceptionHandler { _, throwable -> uncaught = throwable },
            )
            every { audioExecutionContext.createChildScope() } returns audioScope
            every { controller.start() } throws SecurityException("start failed")

            handler.start()
            advanceUntilIdle()

            verify(exactly = 1) { controller.start() }
            kotlin.test.assertNull(uncaught)
            audioScope.cancel()

            val failingDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(
                    context: kotlin.coroutines.CoroutineContext,
                    block: Runnable,
                ) {
                    throw java.util.concurrent.RejectedExecutionException("dispatcher shut down")
                }
            }
            val failingScope = CoroutineScope(SupervisorJob() + failingDispatcher)
            every { audioExecutionContext.createChildScope() } returns failingScope

            handler.start()

            failingScope.cancel()
        }

    @Test
    fun `selectDevice catches controller failure and synchronous launch failure without throwing`() =
        runTest {
            var uncaught: Throwable? = null
            val audioScope = CoroutineScope(
                coroutineContext.minusKey(Job) +
                    SupervisorJob() +
                    CoroutineExceptionHandler { _, throwable -> uncaught = throwable },
            )
            every { audioExecutionContext.createChildScope() } returns audioScope
            val device = StreamAudioDevice.Speakerphone()
            every { controller.selectDevice(device) } throws IllegalStateException("select failed")

            handler.selectDevice(device)
            advanceUntilIdle()

            verify(exactly = 1) { controller.selectDevice(device) }
            kotlin.test.assertNull(uncaught)
            audioScope.cancel()

            val failingDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(
                    context: kotlin.coroutines.CoroutineContext,
                    block: Runnable,
                ) {
                    throw java.util.concurrent.RejectedExecutionException("dispatcher shut down")
                }
            }
            val failingScope = CoroutineScope(SupervisorJob() + failingDispatcher)
            every { audioExecutionContext.createChildScope() } returns failingScope

            handler.selectDevice(device)

            failingScope.cancel()
        }

    @After
    fun tearDown() {
        unmockkAll()
    }
}
