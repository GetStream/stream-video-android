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

package io.getstream.video.android.core

import android.graphics.SurfaceTexture
import android.view.Surface
import com.google.common.truth.Truth.assertThat
import io.getstream.video.android.core.internal.module.CoordinatorConnectionModule
import io.getstream.video.android.core.internal.network.NetworkStateProvider
import io.getstream.video.android.model.User
import io.mockk.MockKAnnotations
import io.mockk.every
import io.mockk.impl.annotations.RelaxedMockK
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.webrtc.EglBase

@RunWith(RobolectricTestRunner::class)
class CallEglLifecycleTest {

    private val testScope = TestScope(StandardTestDispatcher())

    @RelaxedMockK
    private lateinit var mockClientImpl: StreamVideoClient

    private lateinit var call: Call

    @Before
    fun setup() {
        MockKAnnotations.init(this, relaxUnitFun = true)
        StreamVideo.install(mockk(relaxed = true))

        val mockNetworkStateProvider = mockk<NetworkStateProvider>(relaxed = true)
        every { mockNetworkStateProvider.isConnected() } returns true
        val mockCoordinatorModule = mockk<CoordinatorConnectionModule>(relaxed = true)
        every { mockCoordinatorModule.networkStateProvider } returns mockNetworkStateProvider
        every { mockClientImpl.coordinatorConnectionModule } returns mockCoordinatorModule
        every { mockClientImpl.scope } returns testScope as CoroutineScope
        every { mockClientImpl.leaveAfterDisconnectSeconds } returns 120L
        every { mockClientImpl.apiKey } returns "test-api-key"

        call = Call(
            client = mockClientImpl,
            type = "default",
            id = "egl-test-call",
            user = User(id = "test-user", role = "user"),
        )
    }

    @After
    fun tearDown() {
        StreamVideo.removeClient()
        unmockkAll()
    }

    @Test
    fun `requestEglBaseRelease releases EglBase immediately when no renderers are active`() {
        val egl = FakeEglBase()
        call.eglBaseFactory = { egl }

        assertThat(call.eglBase).isSameInstanceAs(egl)

        call.requestEglBaseRelease()
        call.requestEglBaseRelease()

        assertThat(egl.releaseCount).isEqualTo(1)
    }

    @Test
    fun `requestEglBaseRelease defers release until the last renderer detaches`() {
        val egl = FakeEglBase()
        call.eglBaseFactory = { egl }

        assertThat(call.retainEglBaseForRenderer { true }).isSameInstanceAs(egl)
        assertThat(call.retainEglBaseForRenderer { true }).isSameInstanceAs(egl)
        // Re-initializing an existing renderer must not bump the user count again.
        assertThat(call.retainEglBaseForRenderer { false }).isSameInstanceAs(egl)

        call.requestEglBaseRelease()
        assertThat(egl.releaseCount).isEqualTo(0)

        call.releaseEglBaseUser()
        assertThat(egl.releaseCount).isEqualTo(0)

        call.releaseEglBaseUser()
        assertThat(egl.releaseCount).isEqualTo(1)
    }

    @Test
    fun `retainEglBaseForRenderer returns null after requestEglBaseRelease without creating a new context`() {
        val created = mutableListOf<FakeEglBase>()
        call.eglBaseFactory = { FakeEglBase().also { created += it } }

        val first = call.eglBase
        call.requestEglBaseRelease()

        var registerCalled = false
        val acquired = call.retainEglBaseForRenderer {
            registerCalled = true
            true
        }

        assertThat(acquired).isNull()
        assertThat(registerCalled).isFalse()
        assertThat(created).hasSize(1)
        assertThat(created.single()).isSameInstanceAs(first)
        assertThat(created.single().releaseCount).isEqualTo(1)
    }

    @Test
    fun `resetEglAfterRelease lets a renderer retain EGL again after leave`() {
        val created = mutableListOf<FakeEglBase>()
        call.eglBaseFactory = { FakeEglBase().also { created += it } }

        val first = call.eglBase as FakeEglBase
        call.requestEglBaseRelease()
        assertThat(first.releaseCount).isEqualTo(1)
        assertThat(call.retainEglBaseForRenderer { true }).isNull()

        call.resetEglAfterRelease()

        val reused = call.retainEglBaseForRenderer { true }
        assertThat(reused).isNotNull()
        assertThat(reused).isNotSameInstanceAs(first)
        assertThat(created).hasSize(2)
    }

    @Test
    fun `resetEglAfterRelease keeps a renderer context that leave has not released yet`() {
        val egl = FakeEglBase()
        call.eglBaseFactory = { egl }

        assertThat(call.retainEglBaseForRenderer { true }).isSameInstanceAs(egl)
        call.requestEglBaseRelease()
        assertThat(egl.releaseCount).isEqualTo(0)

        call.resetEglAfterRelease()

        assertThat(call.retainEglBaseForRenderer { false }).isSameInstanceAs(egl)
        call.releaseEglBaseUser()
        assertThat(egl.releaseCount).isEqualTo(0)
        call.requestEglBaseRelease()
        assertThat(egl.releaseCount).isEqualTo(1)
    }

    @Test
    fun `direct eglBase access after release does not clear releaseRequested`() {
        val created = mutableListOf<FakeEglBase>()
        call.eglBaseFactory = { FakeEglBase().also { created += it } }

        val first = call.eglBase as FakeEglBase
        call.requestEglBaseRelease()
        assertThat(first.releaseCount).isEqualTo(1)

        // If a non-renderer caller still reads eglBase post-teardown, releaseRequested stays set
        // so a subsequent cleanup or renderer detach releases it instead of leaking it.
        val second = call.eglBase as FakeEglBase
        assertThat(second).isNotSameInstanceAs(first)
        call.requestEglBaseRelease()
        assertThat(second.releaseCount).isEqualTo(1)
    }

    private class FakeEglBase(
        private val context: EglBase.Context = mockk(relaxed = true),
    ) : EglBase {
        var releaseCount = 0

        override fun createSurface(surface: Surface) = Unit
        override fun createSurface(surfaceTexture: SurfaceTexture) = Unit
        override fun createDummyPbufferSurface() = Unit
        override fun createPbufferSurface(width: Int, height: Int) = Unit
        override fun getEglBaseContext(): EglBase.Context = context
        override fun hasSurface(): Boolean = false
        override fun surfaceWidth(): Int = 0
        override fun surfaceHeight(): Int = 0
        override fun releaseSurface() = Unit
        override fun release() {
            releaseCount++
        }
        override fun makeCurrent() = Unit
        override fun detachCurrent() = Unit
        override fun swapBuffers() = Unit
        override fun swapBuffers(presentationTimeStampNs: Long) = Unit
    }
}
