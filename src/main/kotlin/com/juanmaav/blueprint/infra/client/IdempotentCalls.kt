package com.juanmaav.blueprint.infra.client

import com.juanmaav.platform.exception.ErrorKind
import com.juanmaav.platform.exception.HttpException
import com.juanmaav.platform.exception.PlatformException
import com.juanmaav.platform.logger.StructuredLogger
import com.juanmaav.platform.retry.retry
import io.netty.channel.ConnectTimeoutException
import jakarta.ws.rs.WebApplicationException
import java.util.concurrent.TimeoutException

/**
 * The calls to one remote service that are safe to repeat. Each is tried twice, on timeouts and 500
 * too, and whatever still fails leaves as [timeout] or as [unavailable], with only the type of the
 * original error and the status of the response as details: client errors can quote the response.
 */
internal class IdempotentCalls(
    private val logger: StructuredLogger,
    private val timeout: (Map<String, Any>) -> PlatformException,
    private val unavailable: (Map<String, Any>) -> PlatformException,
) {
    /** A call that changes something. An interrupted attempt is one more failure: it is repeated. */
    fun <T> write(block: () -> T): T = repeating { translatingFailures(block) }

    /**
     * A call that only reads, so it can be abandoned: when its thread is interrupted, as a parallel
     * sibling that fails does, it throws [InterruptedException] and is not repeated.
     */
    fun <T> read(block: () -> T): T = repeating { translatingFailures { stoppingWhenInterrupted(block) } }

    // Translated on every attempt, so that retry never logs a message of the client either.
    private fun <T> repeating(attempt: () -> T): T =
        retry(maxAttempts = MAX_ATTEMPTS, logger = logger, retryIf = ::isWorthRepeating, block = attempt)

    // The REST client wraps the interruption and clears the flag, which hides it from retry.
    private fun <T> stoppingWhenInterrupted(block: () -> T): T =
        try {
            block()
        } catch (e: Exception) {
            if (causesOf(e).any { it is InterruptedException }) throw InterruptedException("remote read cancelled")
            throw e
        }

    private fun causesOf(e: Throwable) = generateSequence(e) { it.cause }.toList()

    private fun <T> translatingFailures(block: () -> T): T =
        try {
            block()
        } catch (e: IllegalStateException) {
            throw e // a programming error, such as calling inside a transaction
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            throw failureOf(e)
        }

    // The original exception is dropped on purpose.
    private fun failureOf(e: Exception): PlatformException {
        val causes = causesOf(e)
        val status =
            when (e) {
                is HttpException -> e.httpStatus
                is WebApplicationException -> e.response.status
                else -> null
            }
        val details =
            buildMap<String, Any> {
                put(ERROR_TYPE, causes.last().javaClass.simpleName)
                status?.let { put(HTTP_STATUS, it) }
            }
        // Netty's connect timeout is a ConnectException, not a timeout type: it is listed apart.
        return if (causes.any { it is TimeoutException || it is ConnectTimeoutException }) {
            timeout(details)
        } else {
            unavailable(details)
        }
    }

    // retry only sees the translated failure, so what is left to judge it by is in it.
    private fun isWorthRepeating(e: Exception): Boolean {
        if (e !is PlatformException) return false
        if (e.kind == ErrorKind.TIMEOUT) return true
        // No status means no usable answer.
        val status = e.details[HTTP_STATUS] as Int?
        return status == null || status >= SERVER_ERROR || status in RETRIABLE_REJECTIONS
    }

    companion object {
        const val ERROR_TYPE = "error_type"
        private const val HTTP_STATUS = "http_status"
        private const val MAX_ATTEMPTS = 2
        private const val SERVER_ERROR = 500
        private val RETRIABLE_REJECTIONS = setOf(408, 429)
    }
}
