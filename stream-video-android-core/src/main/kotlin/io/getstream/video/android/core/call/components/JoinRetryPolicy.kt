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

import io.getstream.result.Error
import io.getstream.video.android.core.analytics.reporting.model.AnalyticsCallAbortReason
import io.getstream.video.android.core.utils.peekErrorBody
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import retrofit2.HttpException
import java.io.IOException
import java.io.InterruptedIOException
import java.security.cert.CertificateException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.random.Random

/**
 * Decides whether a failed join attempt is retried, and how long to wait before the next one.
 *
 * Timeouts, transport failures, 408, 429 and 5xx responses are retried: the request may never
 * have reached the coordinator, or its response may have been lost on the way back, and the
 * join is safe to repeat. Other 4xx responses, certificate failures, cancellation and errors
 * without a cause (such as a terminal SFU failure) fail the join at once, and so does any
 * response the coordinator marks `unrecoverable`.
 */
internal object JoinRetryPolicy {

    const val MAX_ATTEMPTS = 3

    /**
     * Time allowed for one join, including its retries. The attempt in flight is cancelled when
     * this elapses. Same duration as the iOS join deadline, and like that one it is not
     * configurable.
     */
    const val MAX_JOIN_DURATION_MS = 30_000L

    private const val HTTP_REQUEST_TIMEOUT = 408
    private const val HTTP_TOO_MANY_REQUESTS = 429
    private const val RETRY_AFTER_HEADER = "Retry-After"
    private const val MILLIS_PER_SECOND = 1_000L
    private const val MIN_RETRY_DELAY_MS = 250L
    private const val FIRST_RETRY_MAX_DELAY_MS = 500L
    private const val RETRY_DELAY_STEP_MS = 2_000L
    private const val MAX_RETRY_DELAY_MS = 5_000L

    private val errorBodyJson = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class UnrecoverableFlag(val unrecoverable: Boolean? = null)

    fun isRetryable(error: Error): Boolean {
        if (isUnrecoverable(error)) return false
        return when (error) {
            is Error.NetworkError -> isRetryableStatus(error.statusCode) ||
                error.cause?.let(::isRetryableCause) == true
            is Error.ThrowableError -> isRetryableCause(error.cause)
            else -> false
        }
    }

    /**
     * True when the coordinator answered with `unrecoverable: true`, which means no retry of
     * this request can succeed, for example a join of an ended single-use call.
     */
    fun isUnrecoverable(error: Error): Boolean {
        val cause = when (error) {
            is Error.ThrowableError -> error.cause
            is Error.NetworkError -> error.cause
            else -> null
        } ?: return false
        val body = cause.causeChain().firstNotNullOfOrNull { it as? HttpException }
            ?.peekErrorBody()
            ?: return false
        return try {
            errorBodyJson.decodeFromString<UnrecoverableFlag>(body).unrecoverable == true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * The `retry_failure_code` for a join that fails without another attempt. A client timeout is
     * [AnalyticsCallAbortReason.REQUEST_TIMEOUT]. An HTTP response is reported by its status, so a
     * gateway 502 with an HTML body is still distinguishable. Anything else stays
     * [AnalyticsCallAbortReason.SERVER_ERROR].
     */
    fun failureCode(error: Error): String {
        if (isClientTimeout(error)) return AnalyticsCallAbortReason.REQUEST_TIMEOUT.name
        val status = httpStatus(error)
        if (status != null && status > 0) return status.toString()
        return AnalyticsCallAbortReason.SERVER_ERROR.name
    }

    /**
     * The deadline cancellation, when [error] is that cancellation wrapped by the safe call.
     * The safe call turns it into a [Error.ThrowableError], which would otherwise look like a
     * permanent failure.
     */
    fun deadlineCancellation(error: Error): TimeoutCancellationException? {
        val cause = when (error) {
            is Error.ThrowableError -> error.cause
            is Error.NetworkError -> error.cause
            else -> null
        } ?: return null
        return cause.causeChain().firstOrNull { it is TimeoutCancellationException }
            as? TimeoutCancellationException
    }

    /** True when the client gave up waiting, rather than receiving an HTTP response. */
    fun isClientTimeout(error: Error): Boolean {
        val cause = when (error) {
            is Error.ThrowableError -> error.cause
            is Error.NetworkError -> error.cause
            else -> null
        } ?: return false
        return cause.causeChain().any { it is InterruptedIOException }
    }

    /**
     * True when the next attempt can start after [delayMs], [elapsedMs] into a join whose
     * deadline is [budgetMs]. A non-positive budget is no deadline. The attempt itself runs
     * until that deadline and is cancelled then, so it does not have to fit a full request
     * timeout.
     */
    fun hasTimeForAnotherAttempt(elapsedMs: Long, delayMs: Long, budgetMs: Long): Boolean =
        budgetMs <= 0L || elapsedMs + delayMs < budgetMs

    /**
     * True when [error] came from the transport rather than from a server response. The
     * connection it used may be dead while still pooled, so the retry should open a new one.
     */
    fun isTransportFailure(error: Error): Boolean {
        val cause = when (error) {
            is Error.ThrowableError -> error.cause
            is Error.NetworkError -> error.cause
            else -> null
        } ?: return false
        val chain = cause.causeChain()
        return chain.none { it is HttpException } && chain.any { it is IOException }
    }

    /** True when the coordinator refused the join with HTTP 429. */
    fun isRateLimited(error: Error): Boolean = httpStatus(error) == HTTP_TOO_MANY_REQUESTS

    /**
     * Parses a non-negative integer `Retry-After` header (in seconds) from a 429 response into
     * milliseconds, matching the JS SDK's `buildRequestMetadata`. Returns null when the error is
     * not a 429 or the header is missing or not a number of seconds.
     */
    fun retryAfterDelayMs(error: Error): Long? {
        if (!isRateLimited(error)) return null
        val cause = when (error) {
            is Error.ThrowableError -> error.cause
            is Error.NetworkError -> error.cause
            else -> null
        } ?: return null
        val header = cause.causeChain()
            .firstNotNullOfOrNull { it as? HttpException }
            ?.response()
            ?.headers()
            ?.get(RETRY_AFTER_HEADER)
            ?.trim()
            ?: return null
        val seconds = header.toLongOrNull()?.takeIf { it >= 0L } ?: return null
        return seconds.coerceAtMost(Long.MAX_VALUE / MILLIS_PER_SECOND) * MILLIS_PER_SECOND
    }

    /**
     * Delay before the next attempt for [error]. Uses `Retry-After` when a 429 provides one;
     * otherwise falls back to [retryDelayMs] randomized backoff.
     */
    fun retryDelayMs(
        error: Error,
        failedAttempts: Int,
        random: Random = Random.Default,
    ): Long = retryAfterDelayMs(error) ?: retryDelayMs(failedAttempts, random)

    /**
     * Delay before the next attempt once [failedAttempts] attempts have failed, randomized to
     * spread retries from many clients. Matches the JS SDK: 250–500 ms after the first failure,
     * then a window that moves up by 2 s per failure, capped at 5 s.
     */
    fun retryDelayMs(failedAttempts: Int, random: Random = Random.Default): Long {
        val failedAttemptIndex = (failedAttempts - 1).coerceAtLeast(0)
        val max = (FIRST_RETRY_MAX_DELAY_MS + failedAttemptIndex * RETRY_DELAY_STEP_MS)
            .coerceAtMost(MAX_RETRY_DELAY_MS)
        val min = ((failedAttemptIndex - 1) * RETRY_DELAY_STEP_MS)
            .coerceIn(MIN_RETRY_DELAY_MS, MAX_RETRY_DELAY_MS)
        return if (min < max) random.nextLong(min, max) else max
    }

    private fun isRetryableCause(cause: Throwable): Boolean {
        val chain = cause.causeChain()
        if (chain.any { it is CancellationException }) return false
        chain.firstNotNullOfOrNull { it as? HttpException }?.let {
            return isRetryableStatus(
                it.code(),
            )
        }
        if (chain.any { it is SSLPeerUnverifiedException || it is CertificateException }) return false
        return chain.any { it is IOException }
    }

    private fun httpStatus(error: Error): Int? = when (error) {
        is Error.NetworkError -> error.statusCode
        is Error.ThrowableError ->
            error.cause.causeChain().firstNotNullOfOrNull { it as? HttpException }?.code()
        else -> null
    }

    private fun isRetryableStatus(statusCode: Int): Boolean =
        statusCode == HTTP_REQUEST_TIMEOUT ||
            statusCode == HTTP_TOO_MANY_REQUESTS ||
            statusCode in 500..599

    private fun Throwable.causeChain(): Sequence<Throwable> =
        generateSequence(this) { current -> current.cause?.takeIf { it !== current } }
}
