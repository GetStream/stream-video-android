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

package io.getstream.video.android.core.internal.network

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@OptIn(ExperimentalCoroutinesApi::class)
internal class NetworkStateProviderTest {

    private val wifi: Network = mockk()
    private val mobile: Network = mockk()
    private val callback = slot<ConnectivityManager.NetworkCallback>()
    private val listener: NetworkStateProvider.NetworkStateListener = mockk(relaxed = true)
    private var activeNetwork: Network? = wifi
    private var isValidated: Boolean = true

    private val networkCapabilities: NetworkCapabilities = mockk {
        every { hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
        every { hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } answers {
            this@NetworkStateProviderTest.isValidated
        }
    }

    private val connectivityManager: ConnectivityManager = mockk(relaxed = true) {
        every { activeNetwork } answers { this@NetworkStateProviderTest.activeNetwork }
        every { getNetworkCapabilities(any()) } returns networkCapabilities
        every { activeNetworkInfo } answers {
            val connected = this@NetworkStateProviderTest.activeNetwork != null
            mockk<NetworkInfo> { every { isConnected } returns connected }
        }
        every { registerNetworkCallback(any(), capture(callback)) } returns Unit
    }

    @Before
    fun setUp() {
        NetworkStateProvider(TestScope(UnconfinedTestDispatcher()), connectivityManager)
            .subscribe(listener)
    }

    @Test
    fun `losing a network other than the active one does not disconnect`() {
        callback.captured.onLost(mobile)

        coVerify(exactly = 0) { listener.onDisconnected() }
    }

    @Test
    fun `losing the active network disconnects`() {
        callback.captured.onLost(wifi)

        coVerify(exactly = 1) { listener.onDisconnected() }
    }

    @Test
    fun `losing a network with no active network left disconnects`() {
        activeNetwork = null

        callback.captured.onLost(mobile)

        coVerify(exactly = 1) { listener.onDisconnected() }
    }

    @Test
    fun `validation drop followed by onLost only disconnects once`() {
        isValidated = false
        callback.captured.onCapabilitiesChanged(wifi, networkCapabilities)
        activeNetwork = null
        callback.captured.onLost(wifi)

        coVerify(exactly = 1) { listener.onDisconnected() }
    }

    @Test
    fun `repeated onLost calls while already offline only disconnect once`() {
        callback.captured.onLost(wifi)
        activeNetwork = null
        callback.captured.onLost(mobile)

        coVerify(exactly = 1) { listener.onDisconnected() }
    }

    @Test
    fun `reconnecting after disconnect allows a subsequent onLost to disconnect again`() {
        isValidated = false
        callback.captured.onCapabilitiesChanged(wifi, networkCapabilities)
        isValidated = true
        callback.captured.onCapabilitiesChanged(wifi, networkCapabilities)
        callback.captured.onLost(wifi)

        coVerify(exactly = 1) { listener.onConnected() }
        coVerify(exactly = 2) { listener.onDisconnected() }
    }
}
