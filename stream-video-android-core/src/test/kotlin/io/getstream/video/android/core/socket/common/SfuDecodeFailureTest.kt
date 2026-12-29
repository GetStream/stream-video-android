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

package io.getstream.video.android.core.socket.common

import com.google.common.truth.Truth.assertThat
import io.getstream.result.Error
import io.getstream.result.Result
import io.getstream.video.android.core.errors.VideoErrorCode
import io.getstream.video.android.core.internal.network.SfuWireConverterFactory
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import retrofit2.Retrofit
import stream.video.sfu.signal.SetPublisherResponse
import java.io.IOException

internal class SfuDecodeFailureTest {

    @Test
    fun `a frame too deeply nested to decode is a parse failure`() {
        val parser = object : SfuParser {}

        val result = onSmallStack { parser.decodeOrError(deeplyNestedFrame()) }

        assertThat(result.isSuccess).isTrue()
        val failure = result.getOrThrow() as Result.Failure
        val error = failure.value as Error.NetworkError
        assertThat(
            error.serverErrorCode,
        ).isEqualTo(VideoErrorCode.UNABLE_TO_PARSE_SOCKET_EVENT.code)
        // Wire stops at its own recursion limit before the stack overflows; the StackOverflowError
        // guard in the parser stays as a backstop.
        assertThat(error.cause).isInstanceOf(IOException::class.java)
    }

    @Test
    fun `a response too deeply nested to decode fails with an IOException`() {
        val retrofit = Retrofit.Builder()
            .baseUrl("http://localhost/")
            .addConverterFactory(SfuWireConverterFactory())
            .build()
        val converter = retrofit.responseBodyConverter<SetPublisherResponse>(
            SetPublisherResponse::class.java,
            emptyArray(),
        )
        val body: ResponseBody = deeplyNestedFrame().toResponseBody(
            "application/protobuf".toMediaType(),
        )

        val result = onSmallStack { converter.convert(body) }

        val thrown = result.exceptionOrNull()
        assertThat(thrown).isInstanceOf(IOException::class.java)
        assertThat(thrown).hasMessageThat().contains("recursion limit")
    }

    /** Groups of an unknown field, each opened inside the previous one and never closed. */
    private fun deeplyNestedFrame(depth: Int = 200_000): ByteArray {
        // Field 2000, wire type 3 (start group), as a varint: (2000 shl 3) or 3 = 16003.
        val startGroup = byteArrayOf(0x83.toByte(), 0x7D)
        return ByteArray(depth * startGroup.size) { startGroup[it % startGroup.size] }
    }

    /** Runs [block] on a thread with a small stack, so deep recursion overflows whatever the runner's stack size. */
    private fun <T> onSmallStack(block: () -> T): kotlin.Result<T> {
        var result: kotlin.Result<T>? = null
        val thread = Thread(null, { result = runCatching(block) }, "small-stack", 256L * 1024)
        thread.start()
        thread.join()
        return checkNotNull(result)
    }
}
