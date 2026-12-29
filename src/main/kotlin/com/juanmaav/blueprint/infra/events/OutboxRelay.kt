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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/**
 * Delivers the published events waiting in the outbox, with up to 5 workers, each on its own
 * virtual thread `outbox-<n>`. A worker repeats, while rows are due:
 *
 * 1. reserves ONE due row for 60 s, in a short transaction;
 * 2. calls its handler with **no transaction, connection or admission permit held**, in a request
 *    context of its own and inside a span that continues the trace of whoever published;
 * 3. records the result in another short transaction: SENT, or due again after `2^attempt`
 *    seconds (5 minutes at most), or FAILED after the 10th attempt.
 *
 * [deliverDue], the tick the scheduler calls every second, only starts workers for the free slots
 * and returns: it never waits for a delivery. A handler that hangs keeps one slot busy and the
 * rest keep flowing; five of them stop the relay until one returns. A tick with nothing due costs
 * one query. A delivery that never returns at all costs more than its slot: every 60 s its
 * reservation ends and another worker starts the same row, so within five minutes all the slots
 * hang on it. Timeouts in the handlers are what prevents it.
 *
 * Delivery is at least once: a result that cannot be recorded (the instance died, the database
 * was busy) leaves the row reserved, and it is delivered again when the reservation ends. Several
 * instances can run at once: a row is reserved by one of them only, and none waits for another.
 *
 * **Handlers need timeouts well under the 60 s reservation**, those of the clients they call
 * included (the notification client: 2 s to connect plus 5 s to read). A row is reserved right
 * before its own delivery, so the 60 s are all for that delivery; one that takes longer is started
 * again by another worker while it is still running. Its own result, when it finally arrives, is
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
 * Stopping (see [DefaultEvents.stop]) closes admission: a worker reserves nothing more, and a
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
    // One per worker, held from before it looks for a row until it has recorded its last result.
    private val slots = Semaphore(CONCURRENCY)
    private val threadCount = AtomicLong()

    @Volatile
    private var closed = false

    override fun deliverDue() {
        startWorker(Run())
    }

    /**
     * The synchronous form of [deliverDue], for tests: delivers what is due and returns, once the
     * workers it started have finished, how many rows they took. Rows locked at that instant by
     * another relay are not waited for. Returns 0 at once when every slot is busy.
     */
    fun runOnce(): Int {
        val run = Run()
        startWorker(run)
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

    /** From now on no worker starts and none reserves another row. Deliveries already started go on. */
    internal fun closeAdmission() {
        closed = true
    }

    /** Waits until [deadlineNanos] (a `System.nanoTime` value) for the running deliveries; returns whether they finished. */
    internal fun awaitIdle(deadlineNanos: Long): Boolean {
        val idle = awaitWorkers(atMost = 0, deadlineNanos)
        if (!idle) logger.warn(STEP, "Stopping with deliveries still running: they are repeated when their reservation ends")
        return idle
    }

    /** Waits until [deadlineNanos] for no more than [atMost] workers to be alive; returns whether that happened. */
    internal fun awaitWorkers(
        atMost: Int,
        deadlineNanos: Long,
    ): Boolean {
        // Holding all the other slots means no other worker is alive. They are given back at once.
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

    /** Starts one more worker if a slot is free. Never throws and never waits. */
    private fun startWorker(run: Run) {
        if (closed || !slots.tryAcquire()) return
        run.workerStarted()
        try {
            Thread.ofVirtual().name("outbox-${threadCount.incrementAndGet()}").start { work(run) }
        } catch (e: Throwable) {
            slots.release()
            run.workerFinished()
            logger.warn(STEP, "Relay worker could not start", failureAttributes(e))
        }
    }

    private fun work(run: Run) {
        try {
            // `closed` is read with the slot held and before reserving: whoever stops the relay
            // either sees this worker's slot taken, or this worker sees the stop and reserves nothing.
            while (!closed) {
                val row = reserve() ?: break
                run.rowTaken()
                // More may be due: one more worker, if there is room, while this one delivers.
                startWorker(run)
                if (row.deliverable) {
                    deliver(row)
                } else {
                    giveUp(row)
                }
            }
        } catch (e: Throwable) {
            // The database is down, say: this worker ends and the next tick tries again.
            logger.error(STEP, "Relay worker failed", attributes = failureAttributes(e))
        } finally {
            slots.release()
            run.workerFinished()
        }
    }

    /**
     * The row to deliver next, or null when there is none to take. The delivery counts as started
     * once this commits: a stop seen before the end of the block rolls the claim back. One that arrives
     * later, while it commits, does not: that delivery runs, within the time given to those in course.
     */
    private fun reserve(): ReservedRow? =
        try {
            tx.write {
                val row = store.reserveOne(RESERVATION_SECONDS, MAX_ATTEMPTS)
                // Last thing in the transaction, which may have waited long for its turn or for the database.
                if (row != null && closed) throw StoppedWhileReserving()
                row
            }
        } catch (e: StoppedWhileReserving) {
            null
        } catch (e: DatabaseBusyException) {
            logger.warn(STEP, "Database busy: round skipped")
            null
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
                        // An Error too (a TODO(), a missing class): it is that handler's failure, not the worker's.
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
            tx.write {
                if (failure == null) {
                    store.markSent(row.id, row.attempt)
                } else {
                    store.markFailed(row.id, row.attempt, describeFailure(failure), retryIn)
                }
            }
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

    /** The workers one call started, directly or one from another, and the rows they took. */
    private class Run {
        // The caller is a party too, so the phase cannot advance before it starts waiting.
        private val workers = Phaser(1)
        private val rows = AtomicInteger()

        fun workerStarted() {
            workers.register()
        }

        fun workerFinished() {
            workers.arriveAndDeregister()
        }

        fun rowTaken() {
            rows.incrementAndGet()
        }

        /** Waits for every worker of this run and returns the rows they took. */
        fun await(): Int {
            workers.arriveAndAwaitAdvance()
            return rows.get()
        }
    }

    companion object {
        private const val STEP = "outbox_relay"
        private const val CONCURRENCY = 5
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
