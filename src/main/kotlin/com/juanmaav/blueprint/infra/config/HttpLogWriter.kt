package com.juanmaav.blueprint.infra.config

import com.juanmaav.platform.logger.StructuredLogger
import com.juanmaav.platform.logger.threadLabel
import io.opentelemetry.context.Context
import jakarta.enterprise.context.ApplicationScoped
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** One finished request. Without a [status] there was no answer. */
data class HttpExchangeLine(
    val method: String,
    val route: String,
    val status: Int?,
    val durationMs: Long,
    val query: String?,
    val headers: String?,
    /** The host called, only in outgoing requests. */
    val client: String? = null,
    val errorType: String? = null,
    val requestBody: String? = null,
    val responseBody: String? = null,
)

/** How many lines may be waiting to be built and written, if they are small. */
internal const val MAX_PENDING_LINES = 10_000

/** A pending line also takes the place of another for each of these that it holds: some 40 MB at most in all. */
internal const val HELD_BYTES_PER_PLACE = 4 * 1024

/** What a line holds on to until it is built, more or less: the request decides how much. */
fun heldBytes(
    query: String?,
    headers: List<Pair<String, String>>,
    vararg bodies: ByteArray?,
): Int = (query?.length ?: 0) + headers.sumOf { it.first.length + it.second.length } + bodies.sumOf { it?.size ?: 0 }

/**
 * Writes the lines of the HTTP logs, each in the trace given and on a virtual thread of its own that
 * carries the label of the thread the line is about. Never on the caller's: the end of a response is
 * reported while the lock of its connection is held, and a write that waits there, as one does when
 * the output is slower than the traffic, stops the event loops that need that lock. Neither does
 * the parsing of a body hold anyone. A line that cannot be built never reaches the request.
 *
 * Nobody waits for these threads, so their number is bounded here: logs must never take the service
 * down by memory. Beyond [MAX_PENDING_LINES] pending, fewer if they are large, a line is
 * **dropped**, never waited for, and counted. Once there is room again, one warn line says how many
 * were; while lines keep being dropped and written, at most one such line per second.
 */
@ApplicationScoped
class HttpLogWriter(
    private val logger: StructuredLogger,
    private val config: HttpLogConfig,
) {
    private val sanitizer by lazy { HttpLogSanitizer(config.headers(), config.errorBodyMaxBytes()) }
    private val offloaded = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().factory())
    private val places = Semaphore(MAX_PENDING_LINES)
    private val pending = AtomicInteger()

    /** Lines dropped and not yet told. */
    private val dropped = AtomicLong()
    private val reportedAt = AtomicLong(System.nanoTime() - REPORT_EVERY_NANOS)

    /** Lines handed over and not yet written. */
    fun pendingLines(): Int = pending.get()

    /** [held] is what [line] holds on to, see [heldBytes]. */
    fun write(
        step: String,
        trace: Context,
        thread: String,
        held: Int = 0,
        line: (HttpLogSanitizer) -> HttpExchangeLine,
    ) = offload(trace, thread, 1 + held / HELD_BYTES_PER_PLACE) {
        runCatching { log(step, line(sanitizer)) }.onFailure(::tellLost)
    }

    /** Tells, elsewhere too, that a line could not be written. */
    fun lost(failure: Throwable) = offload(Context.current(), threadLabel(), 1) { tellLost(failure) }

    private fun offload(
        trace: Context,
        thread: String,
        taken: Int,
        task: () -> Unit,
    ) {
        if (!places.tryAcquire(taken)) {
            dropped.incrementAndGet()
            return
        }
        pending.incrementAndGet()
        runCatching {
            offloaded.execute {
                // The `thread` of the line.
                Thread.currentThread().name = thread
                try {
                    trace.makeCurrent().use { task() }
                } finally {
                    places.release(taken)
                    tellDropped(roomFor = pending.decrementAndGet())
                }
            }
        }.onFailure {
            // Shutting down, or no memory for one more thread.
            places.release(taken)
            pending.decrementAndGet()
            dropped.incrementAndGet()
        }
    }

    // [roomFor] is what is still pending: with nothing left, what remains to be told is told now.
    private fun tellDropped(roomFor: Int) {
        if (dropped.get() == 0L) return
        val last = reportedAt.get()
        val now = System.nanoTime()
        if (roomFor > 0 && (now - last < REPORT_EVERY_NANOS || !reportedAt.compareAndSet(last, now))) return
        val count = dropped.getAndSet(0)
        if (count > 0) logger.warn("http_log", "HTTP log lines dropped: too many pending", mapOf("dropped" to count))
    }

    // Without the message of the failure, which may quote the request.
    private fun tellLost(failure: Throwable) {
        logger.warn("http_log", "HTTP log line not written", mapOf("error_type" to failure.javaClass.simpleName))
    }

    /** Takes no more lines and waits, at most [timeout], for those already handed over. */
    fun drain(timeout: Duration) {
        offloaded.shutdown()
        // Each line tells what was dropped before it, so nothing is left to tell once all are written.
        offloaded.awaitTermination(timeout.toNanos(), TimeUnit.NANOSECONDS)
    }

    private fun log(
        step: String,
        line: HttpExchangeLine,
    ) {
        val attributes =
            listOf(
                "client" to line.client,
                "method" to line.method,
                "route" to line.route,
                "status" to line.status,
                "duration_ms" to line.durationMs,
                "query" to line.query,
                "headers" to line.headers,
                "error_type" to line.errorType,
                "request_body" to line.requestBody,
                "response_body" to line.responseBody,
            ).filter { it.second != null }.toMap()
        val message = "${line.method} ${line.route} ${line.status ?: line.errorType}"
        when {
            line.status == null || line.errorType != null -> logger.error(step, message, attributes = attributes)
            line.status in OVERLOADED -> logger.warn(step, message, attributes)
            line.status >= SERVER_ERROR -> logger.error(step, message, attributes = attributes)
            else -> logger.info(step, message, attributes)
        }
    }

    private companion object {
        const val SERVER_ERROR = 500

        // Too much load, or a failure of another service: this one works as it should.
        val OVERLOADED = setOf(503, 504)
        val REPORT_EVERY_NANOS = TimeUnit.SECONDS.toNanos(1)
    }
}
