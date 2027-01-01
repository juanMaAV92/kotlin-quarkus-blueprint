package com.juanmaav.blueprint.infra.events

import com.juanmaav.blueprint.core.port.input.EventRelayPort
import com.juanmaav.blueprint.core.port.output.DatabaseBusyException
import com.juanmaav.blueprint.core.port.output.Delivery
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.platform.logger.StructuredLogger
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.Context
import io.opentelemetry.context.propagation.TextMapGetter
import jakarta.enterprise.context.ApplicationScoped
import java.time.Duration
import java.util.concurrent.Phaser
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/**
 * Delivers the published events waiting in the outbox, up to 50 at a time. A round repeats, while
 * rows are due:
 *
 * 1. waits for a free slot and reserves as many due rows as there are free slots, for 60 s, in a
 *    short transaction;
 * 2. calls the handler of each one on its own virtual thread `outbox-<n>`, with **no transaction,
 *    connection or admission permit held**, in a request context of its own and inside a span that
 *    continues the trace of whoever published;
 * 3. records the result: SENT, or due again after `2^attempt` seconds (5 minutes at most), or FAILED
 *    after the 10th attempt. Results that arrive together share a transaction ([ResultRecorder]).
 *
 * So, whatever the load, it uses two connections at most, and most of the time is that of the
 * handlers. [deliverDue], the tick the scheduler calls every second, starts a round unless one is
 * running and returns: it never waits for a delivery. A handler that hangs keeps one slot busy and
 * the rest keep flowing; fifty of them stop the relay until one returns. A tick with nothing due
 * costs one query. A delivery that never returns at all costs more than its slot: every 60 s its
 * reservation ends and the same row takes another one. Timeouts in the handlers are what prevents it.
 *
 * Fifty is also the most calls at a time that a service called by the handlers gets from each
 * instance of this one.
 *
 * Delivery is at least once: a result that cannot be recorded (the instance died, the database
 * was busy) leaves the row reserved, and it is delivered again when the reservation ends. Several
 * instances can run at once: a row is reserved by one of them only, and none waits for another.
 *
 * **Handlers need timeouts well under the 60 s reservation**, those of the clients they call
 * included (the notification client: 2 s to connect plus 5 s to read). A row is reserved only when it
 * has a slot, so the 60 s are all for its delivery; one that takes longer is started again while it is still running. Its own result, when it finally arrives, is
 * ignored — the row then belongs to the newer attempt — so a handler that is always that slow is
 * repeated every minute until its attempts run out.
 *
 * A row whose handler or event this version does not know counts as a failed attempt, not as
 * FAILED at once: during a rolling deploy another instance may know it.
 *
 * `last_error`, the log lines and the spans say what [failureAttributes] allows, plus the event and
 * handler names and the row id. Never the payload, the exception message or a stack trace.
 *
 * SENT rows are deleted 7 days later, up to 1000 per minute. FAILED rows are kept.
 *
 * Stopping (see [DefaultEvents.stop]) closes admission: nothing more is reserved, and a
 * reservation still open rolls back, so no attempt is spent on a delivery that did not start. The
 * running deliveries are waited for.
 */
@ApplicationScoped
class OutboxRelay(
    private val tx: Transactions,
    private val store: OutboxStore,
    private val registry: EventRegistry,
    private val tracer: Tracer,
    private val logger: StructuredLogger,
) : EventRelayPort {
    // One per delivery, held from before its row is reserved until its result is recorded.
    private val slots = Semaphore(CONCURRENCY)
    private val results = ResultRecorder(tx, store)
    private val roundRunning = AtomicBoolean()
    private val threadCount = AtomicLong()

    @Volatile
    private var closed = false

    override fun deliverDue() {
        if (closed || !roundRunning.compareAndSet(false, true)) return
        try {
            Thread.ofVirtual().name("outbox-round").start {
                try {
                    round(Run())
                } finally {
                    roundRunning.set(false)
                }
            }
        } catch (e: Throwable) {
            roundRunning.set(false)
            logger.warn(STEP, "Relay round could not start", failureAttributes(e))
        }
    }

    /**
     * The synchronous form of [deliverDue], for tests: delivers what is due and returns, once those
     * deliveries have finished, how many rows it took. Rows locked at that instant by another relay
     * are not waited for.
     */
    fun runOnce(): Int {
        val run = Run()
        round(run)
        return run.await()
    }

    /**
     * Deletes up to 1000 rows sent more than 7 days ago and returns how many. A busy database
     * skips the run with a warning.
     */
    override fun cleanUp(): Int {
        if (closed) return 0
        return try {
            tx.write { store.deleteSent(RETENTION_SECONDS, CLEANUP_BATCH) }
        } catch (e: DatabaseBusyException) {
            logger.warn(STEP, "Database busy: cleanup skipped")
            0
        }
    }

    /** From now on no round starts and none reserves another row. Deliveries already started go on. */
    internal fun closeAdmission() {
        closed = true
    }

    /** Waits until [deadlineNanos] (a `System.nanoTime` value) for the running deliveries; returns whether they finished. */
    internal fun awaitIdle(deadlineNanos: Long): Boolean {
        val idle = awaitSlots(atMost = 0, deadlineNanos)
        if (!idle) logger.warn(STEP, "Stopping with deliveries still running: they are repeated when their reservation ends")
        return idle
    }

    /** Waits until [deadlineNanos] for no more than [atMost] slots to be taken; returns whether that happened. */
    internal fun awaitSlots(
        atMost: Int,
        deadlineNanos: Long,
    ): Boolean {
        // Holding all the others means nobody else has them. They are given back at once.
        val others = CONCURRENCY - atMost
        val reached = slots.tryAcquire(others, max(0, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS)
        if (reached) slots.release(others)
        return reached
    }

    /** [closeAdmission], then [awaitIdle] for [timeout]. */
    internal fun stop(timeout: Duration): Boolean {
        closeAdmission()
        return awaitIdle(System.nanoTime() + timeout.toNanos())
    }

    /** Starts the delivery of what is due, until there is no more. Never throws. */
    private fun round(run: Run) {
        while (true) {
            val free = takeSlots()
            if (free == 0) return
            var unused = free
            try {
                val rows = reserve(free)
                rows.forEach { row ->
                    start(row, run)
                    unused--
                }
                if (rows.size < free) return
            } catch (e: Throwable) {
                // The database is down, say: the next tick tries again.
                logger.error(STEP, "Relay round failed", attributes = failureAttributes(e))
                return
            } finally {
                slots.release(unused)
            }
        }
    }

    /**
     * Waits for a slot and takes every other that is free, or returns 0 when the relay is stopping.
     * `closed` is read with the slots held and before reserving: whoever stops the relay either sees
     * them taken, or is seen here.
     */
    private fun takeSlots(): Int {
        if (closed) return 0
        slots.acquire()
        val taken = 1 + slots.drainPermits()
        if (!closed) return taken
        slots.release(taken)
        return 0
    }

    /** Delivers [row] on a thread of its own, which gives its slot back. */
    private fun start(
        row: ReservedRow,
        run: Run,
    ) {
        run.started()
        try {
            Thread.ofVirtual().name("outbox-${threadCount.incrementAndGet()}").start {
                try {
                    if (row.deliverable) deliver(row) else giveUp(row)
                } catch (e: Throwable) {
                    logger.error(STEP, "Delivery failed", attributes = row.names() + failureAttributes(e))
                } finally {
                    slots.release()
                    run.finished()
                }
            }
        } catch (e: Throwable) {
            run.finished()
            throw e
        }
    }

    /**
     * The rows to deliver next. Their deliveries count as started once this commits: a stop seen
     * before the end of the block rolls the claim back. One that arrives later, while it commits, does
     * not: those deliveries run, within the time given to those in course.
     */
    private fun reserve(limit: Int): List<ReservedRow> =
        try {
            tx.write {
                val rows = store.reserve(limit, RESERVATION_SECONDS, MAX_ATTEMPTS)
                // Last thing in the transaction, which may have waited long for its turn or for the database.
                if (rows.isNotEmpty() && closed) throw StoppedWhileReserving()
                rows
            }
        } catch (e: StoppedWhileReserving) {
            emptyList()
        } catch (e: DatabaseBusyException) {
            logger.warn(STEP, "Database busy: round skipped")
            emptyList()
        }

    /** A row whose last attempt ran out of its reservation with nothing recorded: it is only reported. */
    private fun giveUp(row: ReservedRow) {
        val span = deliverySpan(row)
        try {
            span.makeCurrent().use {
                span.setStatus(StatusCode.ERROR)
                logger.error(STEP, "Event not delivered: its last attempt never recorded a result", attributes = row.names())
            }
        } finally {
            span.end()
        }
    }

    /** `outbox <handler>`, continuing the trace of whoever published. */
    private fun deliverySpan(row: ReservedRow): Span =
        tracer
            .spanBuilder("outbox ${row.handler}")
            .setParent(parentOf(row.traceparent))
            .setSpanKind(SpanKind.CONSUMER)
            .startSpan()

    private fun deliver(row: ReservedRow) {
        val span = deliverySpan(row)
        try {
            span.makeCurrent().use {
                val failure =
                    try {
                        val handler = registry.handler(row.handler, row.event)
                        val event = registry.deserialize(handler, row.payload)
                        inRequestContext { handler.handle(event, Delivery(row.id, row.attempt)) }
                        null
                    } catch (e: Throwable) {
                        // An Error too (a TODO(), a missing class): it is that handler's failure, not the relay's.
                        span.recordFailure(e)
                        e
                    }
                try {
                    record(row, failure)
                } catch (e: Exception) {
                    logger.warn(
                        STEP,
                        "Result not recorded: the row is delivered again when its reservation ends",
                        row.names() + failureAttributes(e),
                    )
                }
            }
        } finally {
            span.end()
        }
    }

    private fun record(
        row: ReservedRow,
        failure: Throwable?,
    ) {
        val retryIn = if (row.attempt < MAX_ATTEMPTS) backoffSeconds(row.attempt) else null
        val recorded =
            results.record(
                when {
                    failure == null -> AttemptResult(row.id, row.attempt, OutboxStatus.SENT)
                    retryIn == null -> AttemptResult(row.id, row.attempt, OutboxStatus.FAILED, describeFailure(failure))
                    else -> AttemptResult(row.id, row.attempt, OutboxStatus.PENDING, describeFailure(failure), retryIn)
                },
            )
        when {
            !recorded -> logger.warn(STEP, "Late result ignored: the reservation ended and another relay took the row", row.names())
            failure == null -> logger.debug(STEP, "Event delivered", row.names())
            retryIn == null ->
                logger.error(
                    STEP,
                    "Event not delivered: no attempts left",
                    attributes =
                        row.names() + failureAttributes(failure),
                )
            else ->
                logger.warn(
                    STEP,
                    "Delivery failed: it will be retried",
                    row.names() + failureAttributes(failure) + mapOf("retry_in_s" to retryIn),
                )
        }
    }

    private fun ReservedRow.names(): Map<String, Any?> =
        mapOf(
            "outbox_id" to id.toString(),
            "event" to event,
            "handler" to handler,
            "attempt" to attempt,
        )

    /** The context a delivery continues: the publisher's trace, or none, which starts a new one. */
    private fun parentOf(traceparent: String?): Context =
        if (traceparent == null) {
            Context.root()
        } else {
            W3CTraceContextPropagator.getInstance().extract(Context.root(), traceparent, TRACEPARENT)
        }

    /** Thrown inside the reservation transaction only to roll it back. */
    private class StoppedWhileReserving : RuntimeException()

    /** The deliveries one round started. */
    private class Run {
        // The caller is a party too, so the phase cannot advance before it starts waiting.
        private val deliveries = Phaser(1)
        private val rows = AtomicInteger()

        fun started() {
            deliveries.register()
            rows.incrementAndGet()
        }

        fun finished() {
            deliveries.arriveAndDeregister()
        }

        /** Waits for every delivery of this round and returns how many there were. */
        fun await(): Int {
            deliveries.arriveAndAwaitAdvance()
            return rows.get()
        }
    }

    companion object {
        private const val STEP = "outbox_relay"
        private const val CONCURRENCY = 50
        private const val MAX_ATTEMPTS = 10
        private const val CLEANUP_BATCH = 1000
        private const val MAX_BACKOFF_SECONDS = 300
        private const val RETENTION_SECONDS = 7 * 24 * 60 * 60

        /** For one delivery. Handlers, and the clients they call, need timeouts well under it. */
        private const val RESERVATION_SECONDS = 60

        /** The wait after failed attempt number [attempt]: `2^attempt` seconds, 5 minutes at most. */
        internal fun backoffSeconds(attempt: Int): Int = min(1 shl attempt.coerceIn(0, 20), MAX_BACKOFF_SECONDS)

        /** Reads the `traceparent` header out of the stored value itself. */
        private val TRACEPARENT =
            object : TextMapGetter<String> {
                override fun keys(carrier: String): Iterable<String> = listOf("traceparent")

                override fun get(
                    carrier: String?,
                    key: String,
                ): String? = if (key == "traceparent") carrier else null
            }
    }
}
