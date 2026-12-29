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
import io.getstream.result.Error
import io.getstream.video.android.core.analytics.reporting.model.AnalyticsCallAbortReason
import io.getstream.video.android.core.utils.peekErrorBody
import kotlinx.coroutines.CancellationException
import okhttp3.Headers
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.random.Random
import okhttp3.Response as OkHttpResponse

class JoinRetryPolicyTest {

    private fun throwable(cause: Throwable) = Error.ThrowableError("Safe call failed", cause)

    private fun http(code: Int, body: String = "{}", headers: Headers = Headers.headersOf()): Error.ThrowableError {
        val raw = OkHttpResponse.Builder()
            .code(code)
            .message("HTTP $code")
            .protocol(Protocol.HTTP_1_1)
            .request(Request.Builder().url("https://video.stream-io-api.com/join").build())
            .headers(headers)
            .build()
        return throwable(HttpException(Response.error<Any>(body.toResponseBody(), raw)))
    }

    private val unrecoverableBody =
        """{"code":17,"message":"call has ended","StatusCode":403,"unrecoverable":true}"""

    @Test
    fun `timeouts and transport failures are retried`() {
        listOf(
            SocketTimeoutException("timeout"),
            InterruptedIOException("timeout"),
            UnknownHostException("Unable to resolve host"),
            ConnectException("Failed to connect"),
            IOException("unexpected end of stream"),
        ).forEach { cause ->
            assertThat(JoinRetryPolicy.isRetryable(throwable(cause))).isTrue()
        }
    }

    @Test
    fun `a transport failure wrapped in another exception is retried`() {
        val wrapped = RuntimeException("wrapper", SocketTimeoutException("timeout"))

        assertThat(JoinRetryPolicy.isRetryable(throwable(wrapped))).isTrue()
    }

    @Test
    fun `408, 429 and 5xx responses are retried`() {
        listOf(408, 429, 500, 502, 503, 504).forEach { code ->
            assertThat(JoinRetryPolicy.isRetryable(http(code))).isTrue()
        }
    }

    @Test
    fun `other 4xx responses are not retried`() {
        listOf(400, 401, 403, 404, 409).forEach { code ->
            assertThat(JoinRetryPolicy.isRetryable(http(code))).isFalse()
        }
    }

    @Test
    fun `a response marked unrecoverable is not retried`() {
        val error = http(503, unrecoverableBody)

        assertThat(JoinRetryPolicy.isUnrecoverable(error)).isTrue()
        assertThat(JoinRetryPolicy.isRetryable(error)).isFalse()
    }

    @Test
    fun `responses without the unrecoverable flag keep their status rule`() {
        val unflagged = http(503, """{"code":-1,"unrecoverable":false}""")
        val htmlGateway = http(502, "<html>Bad Gateway</html>")
        val emptyBody = http(503, "")

        listOf(unflagged, htmlGateway, emptyBody).forEach { error ->
            assertThat(JoinRetryPolicy.isUnrecoverable(error)).isFalse()
            assertThat(JoinRetryPolicy.isRetryable(error)).isTrue()
        }
        assertThat(JoinRetryPolicy.isUnrecoverable(throwable(SocketTimeoutException()))).isFalse()
        assertThat(JoinRetryPolicy.isUnrecoverable(Error.GenericError("SFU failure"))).isFalse()
    }

    @Test
    fun `the unrecoverable flag is still read after the body was read once`() {
        val error = http(503, unrecoverableBody)
        val exception = error.cause as HttpException

        assertThat(exception.peekErrorBody()).isEqualTo(unrecoverableBody)
        assertThat(JoinRetryPolicy.isUnrecoverable(error)).isTrue()
    }

    @Test
    fun `another attempt starts while the backoff still lands before the deadline`() {
        val budget = JoinRetryPolicy.MAX_JOIN_DURATION_MS

        assertThat(JoinRetryPolicy.hasTimeForAnotherAttempt(0, 500, budget)).isTrue()
        assertThat(JoinRetryPolicy.hasTimeForAnotherAttempt(20_000, 500, budget)).isTrue()
        assertThat(JoinRetryPolicy.hasTimeForAnotherAttempt(29_500, 500, budget)).isFalse()
        assertThat(JoinRetryPolicy.hasTimeForAnotherAttempt(budget, 0, budget)).isFalse()
        assertThat(
            JoinRetryPolicy.hasTimeForAnotherAttempt(1_000, Long.MAX_VALUE, budget),
        ).isFalse()
    }

    @Test
    fun `a network error is retried by its status code`() {
        val serverError = Error.NetworkError("internal", serverErrorCode = -1, statusCode = 500)
        val clientError = Error.NetworkError("forbidden", serverErrorCode = 17, statusCode = 403)

        assertThat(JoinRetryPolicy.isRetryable(serverError)).isTrue()
        assertThat(JoinRetryPolicy.isRetryable(clientError)).isFalse()
    }

    @Test
    fun `a network error carrying an unrecoverable HttpException is not retried`() {
        val http503 = http(503, unrecoverableBody).cause as HttpException
        val error = Error.NetworkError(
            message = "call has ended",
            serverErrorCode = 17,
            statusCode = 503,
            cause = http503,
        )

        assertThat(JoinRetryPolicy.isUnrecoverable(error)).isTrue()
        assertThat(JoinRetryPolicy.isRetryable(error)).isFalse()
        assertThat(JoinRetryPolicy.isTransportFailure(error)).isFalse()
        assertThat(JoinRetryPolicy.failureCode(error)).isEqualTo("503")
    }

    @Test
    fun `a network error carrying a retryable HttpException keeps retry and rate-limit semantics`() {
        val http429 = http(
            429,
            """{"code":9,"message":"rate limited","StatusCode":429}""",
        ).cause as HttpException
        val rateLimited = Error.NetworkError(
            message = "rate limited",
            serverErrorCode = 9,
            statusCode = 429,
            cause = http429,
        )

        assertThat(JoinRetryPolicy.isUnrecoverable(rateLimited)).isFalse()
        assertThat(JoinRetryPolicy.isRetryable(rateLimited)).isTrue()
        assertThat(JoinRetryPolicy.isRateLimited(rateLimited)).isTrue()
        assertThat(JoinRetryPolicy.isTransportFailure(rateLimited)).isFalse()
        assertThat(JoinRetryPolicy.failureCode(rateLimited)).isEqualTo("429")
    }

    @Test
    fun `certificate failures, cancellation and errors without a cause are not retried`() {
        val certificate = SSLHandshakeException("handshake").apply {
            initCause(CertificateException("untrusted"))
        }

        assertThat(JoinRetryPolicy.isRetryable(throwable(certificate))).isFalse()
        assertThat(JoinRetryPolicy.isRetryable(throwable(SSLPeerUnverifiedException("pin"))))
            .isFalse()
        assertThat(JoinRetryPolicy.isRetryable(throwable(CancellationException("left")))).isFalse()
        assertThat(JoinRetryPolicy.isRetryable(throwable(IllegalStateException()))).isFalse()
        assertThat(JoinRetryPolicy.isRetryable(Error.GenericError("SFU failure"))).isFalse()
    }

    @Test
    fun `only transport failures ask for a fresh connection`() {
        assertThat(JoinRetryPolicy.isTransportFailure(throwable(SocketTimeoutException())))
            .isTrue()
        assertThat(JoinRetryPolicy.isTransportFailure(throwable(UnknownHostException()))).isTrue()
        assertThat(JoinRetryPolicy.isTransportFailure(http(503))).isFalse()
        assertThat(JoinRetryPolicy.isTransportFailure(Error.GenericError("SFU failure"))).isFalse()
    }

    @Test
    fun `a client timeout is reported as a request timeout`() {
        val timeout = throwable(SocketTimeoutException("timeout"))
        val wrapped = throwable(RuntimeException("wrapper", InterruptedIOException("timeout")))

        assertThat(JoinRetryPolicy.failureCode(timeout))
            .isEqualTo(AnalyticsCallAbortReason.REQUEST_TIMEOUT.name)
        assertThat(JoinRetryPolicy.failureCode(wrapped))
            .isEqualTo(AnalyticsCallAbortReason.REQUEST_TIMEOUT.name)
    }

    @Test
    fun `an http response is reported by its status`() {
        val forbidden = Error.NetworkError("forbidden", serverErrorCode = 17, statusCode = 403)
        val gateway = http(502, "<html>Bad Gateway</html>")

        assertThat(JoinRetryPolicy.failureCode(http(403))).isEqualTo("403")
        assertThat(JoinRetryPolicy.failureCode(forbidden)).isEqualTo("403")
        assertThat(JoinRetryPolicy.failureCode(http(503, unrecoverableBody))).isEqualTo("503")
        assertThat(JoinRetryPolicy.failureCode(gateway)).isEqualTo("502")
    }

    @Test
    fun `a failure without a status stays a server error`() {
        assertThat(JoinRetryPolicy.failureCode(Error.GenericError("SFU failure")))
            .isEqualTo(AnalyticsCallAbortReason.SERVER_ERROR.name)
        assertThat(JoinRetryPolicy.failureCode(throwable(UnknownHostException("no host"))))
            .isEqualTo(AnalyticsCallAbortReason.SERVER_ERROR.name)
    }

    @Test
    fun `retry delays follow the JS SDK windows`() {
        val random = Random(seed = 42)
        repeat(200) {
            assertDelayIn(JoinRetryPolicy.retryDelayMs(1, random), 250L, 500L)
            assertDelayIn(JoinRetryPolicy.retryDelayMs(2, random), 250L, 2_500L)
            assertDelayIn(JoinRetryPolicy.retryDelayMs(3, random), 2_000L, 4_500L)
        }
        assertThat(JoinRetryPolicy.retryDelayMs(10, random)).isEqualTo(5_000L)
    }

    @Test
    fun `isRateLimited identifies HTTP 429 responses`() {
        assertThat(JoinRetryPolicy.isRateLimited(http(429))).isTrue()
        assertThat(JoinRetryPolicy.isRateLimited(http(503))).isFalse()
    }

    private fun assertDelayIn(delayMs: Long, min: Long, maxExclusive: Long) {
        assertThat(delayMs).isAtLeast(min)
        assertThat(delayMs).isLessThan(maxExclusive)
    }
}
