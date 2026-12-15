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

package io.getstream.video.android.xml.imageloading

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
internal class CoilStreamImageLoaderTest {

    private val server = LocalImageServer(PNG)

    @After
    fun tearDown() {
        server.close()
        CoilStreamImageLoader.imageHeadersProvider = DefaultImageHeadersProvider
    }

    @Test
    fun `on loading a URL, then fetch it over the network with the provided headers`() {
        CoilStreamImageLoader.imageHeadersProvider = object : ImageHeadersProvider {
            override fun getImageRequestHeaders() = mapOf(HEADER to "header-value")
        }
        runBlocking {
            CoilStreamImageLoader.loadAsBitmap(
                context = RuntimeEnvironment.getApplication(),
                url = server.url,
                transformation = StreamImageLoader.ImageTransformation.None,
            )
        }

        assertThat(server.requests.map { it[HEADER.lowercase()] }).containsExactly("header-value")
    }

    private companion object {
        const val HEADER = "X-Test-Header"

        // A 1x1 transparent PNG.
        val PNG: ByteArray = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=",
        )
    }
}

/** Serves [body] to every request on a local port and records each request's headers. */
private class LocalImageServer(private val body: ByteArray) : AutoCloseable {
    private val socket = ServerSocket(0, 0, InetAddress.getLoopbackAddress())
    val requests = CopyOnWriteArrayList<Map<String, String>>()
    val url: String get() = "http://127.0.0.1:${socket.localPort}/avatar.png"

    private val thread = thread(isDaemon = true) {
        while (!socket.isClosed) {
            val client = runCatching { socket.accept() }.getOrNull() ?: break
            client.use { serve(it) }
        }
    }

    private fun serve(client: Socket) {
        val reader = client.getInputStream().bufferedReader()
        reader.readLine() ?: return
        val headers = generateSequence { reader.readLine() }
            .takeWhile { it.isNotEmpty() }
            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        requests += headers
        client.getOutputStream().apply {
            write(
                (
                    "HTTP/1.1 200 OK\r\nContent-Type: image/png\r\n" +
                        "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    ).toByteArray(),
            )
            write(body)
            flush()
        }
    }

    override fun close() {
        socket.close()
        thread.join(1_000)
    }
}
