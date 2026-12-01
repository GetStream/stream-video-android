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

package io.getstream.video.android.compose.ui.components.livestream

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.viewinterop.AndroidView
import com.google.common.truth.Truth.assertThat
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.internal.ExperimentalStreamVideoApi
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@OptIn(ExperimentalStreamVideoApi::class)
internal class HlsLivestreamRendererTest {

    private companion object {
        const val FRAMES = 5
        const val FRAME_MS = 20L
    }

    private val activities = mutableListOf<ActivityController<ComponentActivity>>()

    // Each test drives its own frames: Compose caches the window recomposer per thread, bound to
    // the first test's Choreographer.
    private val frameClock = BroadcastFrameClock()
    private val recomposerScope = CoroutineScope(
        Handler(Looper.getMainLooper()).asCoroutineDispatcher() + frameClock + Job(),
    )
    private val recomposer = Recomposer(recomposerScope.coroutineContext).also { recomposer ->
        recomposerScope.launch { recomposer.runRecomposeAndApplyChanges() }
    }

    private val paused = mutableListOf<Boolean>()
    private val callbacks = mutableListOf<Boolean>()
    private val audio = mutableListOf<Boolean>()
    private val pausedFlow = MutableStateFlow(false)
    private val call: Call = mockk {
        every { hlsPlaybackPaused } returns pausedFlow
        every { setHlsPlaybackPaused(any()) } answers {
            val value = firstArg<Boolean>()
            pausedFlow.value = value
            paused += value
            true
        }
    }

    @After
    fun tearDown() {
        activities.forEach { runCatching { it.pause().stop().destroy() } }
        recomposer.cancel()
        recomposerScope.cancel()
    }

    @Test
    fun `showing the broadcast leaves the call's pause setting alone`() {
        show()

        assertThat(paused).isEmpty()
    }

    @Test
    fun `tapping a broadcast the call already paused resumes it`() {
        pausedFlow.value = true
        val view = show()

        view.tap()

        assertThat(paused).containsExactly(false)
        assertThat(callbacks).containsExactly(false)
        assertThat(audio).containsExactly(true)
    }

    @Test
    fun `tapping the broadcast pauses it and tapping again resumes it`() {
        val view = show()

        view.tap()
        assertThat(paused).containsExactly(true)
        assertThat(callbacks).containsExactly(true)
        assertThat(audio).containsExactly(false)

        view.tap()
        assertThat(paused).containsExactly(true, false).inOrder()
        assertThat(callbacks).containsExactly(true, false).inOrder()
        assertThat(audio).containsExactly(false, true).inOrder()
    }

    @Test
    fun `a tap the call ignores reports nothing`() {
        val ignored = mockk<Call> {
            every { hlsPlaybackPaused } returns MutableStateFlow(false)
            every { setHlsPlaybackPaused(any()) } returns false
        }
        val view = show(call = ignored)

        view.tap()

        assertThat(callbacks).isEmpty()
        assertThat(audio).isEmpty()
    }

    @Test
    fun `tapping does nothing when pausing is disabled`() {
        val view = show(enablePausing = false)

        view.tap()

        assertThat(paused).isEmpty()
        assertThat(callbacks).isEmpty()
        assertThat(audio).isEmpty()
    }

    @Test
    fun `tapping does nothing without a pause callback, like a webrtc livestream`() {
        val view = show(onPausedPlayer = null)

        view.tap()

        assertThat(paused).isEmpty()
        assertThat(audio).isEmpty()
    }

    private fun show(
        enablePausing: Boolean = true,
        onPausedPlayer: ((Boolean) -> Unit)? = { callbacks += it },
        call: Call = this.call,
    ): View {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        activities += controller
        val view = ComposeView(controller.get()).apply {
            setParentCompositionContext(recomposer)
            setContent {
                Box(Modifier.fillMaxSize()) {
                    HlsLivestreamRenderer(
                        call = call,
                        enablePausing = enablePausing,
                        onPausedPlayer = onPausedPlayer,
                        onAudioToggle = { audio += it },
                    ) {
                        // A real surface, as HlsVideoRenderer draws: taps must reach through it.
                        AndroidView(::SurfaceView, Modifier.fillMaxSize())
                    }
                }
            }
        }
        controller.get().setContentView(view)
        settle()
        return view
    }

    private fun View.tap() {
        val x = width / 2f
        val y = height / 2f
        val downTime = SystemClock.uptimeMillis()
        dispatchTouchEvent(MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0))
        dispatchTouchEvent(
            MotionEvent.obtain(downTime, downTime + 10, MotionEvent.ACTION_UP, x, y, 0),
        )
        settle()
    }

    /** Runs the frames that follow, so state written by an effect is composed and applied. */
    private fun settle() {
        val looper = shadowOf(Looper.getMainLooper())
        repeat(FRAMES) {
            Snapshot.sendApplyNotifications()
            looper.idle()
            frameClock.sendFrame(System.nanoTime())
            looper.idleFor(Duration.ofMillis(FRAME_MS))
        }
    }
}
