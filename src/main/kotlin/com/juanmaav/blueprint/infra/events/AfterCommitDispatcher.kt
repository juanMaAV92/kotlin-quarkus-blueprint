package com.juanmaav.blueprint.infra.events

import com.juanmaav.blueprint.core.port.output.Delivery
import com.juanmaav.blueprint.core.port.output.DomainEvent
import com.juanmaav.blueprint.core.port.output.EventHandler
import com.juanmaav.platform.logger.StructuredLogger
import com.juanmaav.platform.logger.threadLabel
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.transaction.Status
import jakarta.transaction.Synchronization
import jakarta.transaction.TransactionSynchronizationRegistry
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

/**
 * Delivers `notify` events in memory: each handler on its own virtual thread named `notify-<n>`,
 * in a span `notify <handler>` under the one the caller had when it notified (a new trace if it had
 * none), with a request context of its own and no transaction active.
 *
 * Inside a transaction, delivery starts once that transaction commits: the outermost block, since
 * nested ones join it. A transaction that rolls back, or can no longer commit, delivers nothing.
 * Without a transaction, delivery starts right away.
 *
 * Nothing is stored or retried. A handler that fails leaves an error line. At most
 * [MAX_IN_FLIGHT] deliveries run at once; one more is dropped with a warning, never queued. That
 * warning is written on another thread: the caller may be committing, with its database permit held.
 * Log lines and spans say what [failureAttributes] allows plus the event and handler names: never
 * the event, the exception message or a stack trace.
 *
 * Stopping (see [DefaultEvents.stop]) closes admission: no handler starts after it, also when its
 * notification had been accepted a moment before, and the running ones are waited for.
 */
@ApplicationScoped
class AfterCommitDispatcher internal constructor(
    private val transactions: TransactionSynchronizationRegistry,
    private val logger: StructuredLogger,
    private val tracer: Tracer,
    /** Starts the thread of one delivery. Replaced in tests to hold a thread back or make its start fail. */
    private val startThread: (Runnable) -> Unit,
) {
    @Inject
    constructor(
        transactions: TransactionSynchronizationRegistry,
        logger: StructuredLogger,
        tracer: Tracer,
    ) : this(transactions, logger, tracer, ::startVirtualThread)

    private val permits = Semaphore(MAX_IN_FLIGHT)

    /** Taken by each warning being written. Without one left, a drop is only counted, in [untold]. */
    private val warnings = Semaphore(MAX_IN_FLIGHT)
    private val untold = AtomicLong()

    @Volatile
    private var closed = false

    fun dispatch(
        eventName: String,
        event: DomainEvent,
        handlers: List<EventHandler<DomainEvent>>,
    ) {
        // Captured here, on the caller's thread: after the commit there may be no span left.
        val context = Context.current()
        val notifications = handlers.map { Notification(eventName, event, it, context) }
        when (transactions.transactionStatus) {
            Status.STATUS_NO_TRANSACTION -> notifications.forEach(::start)
            Status.STATUS_ACTIVE -> afterCommit().addAll(notifications)
            // Marked for rollback or already rolled back: it will never commit.
            else -> Unit
        }
    }

    /** What this thread's transaction will deliver if it commits. Kept in the transaction itself. */
    private fun afterCommit(): MutableList<Notification> {
        @Suppress("UNCHECKED_CAST")
        (transactions.getResource(PENDING) as MutableList<Notification>?)?.let { return it }
        val pending = ArrayList<Notification>()
        transactions.putResource(PENDING, pending)
        transactions.registerInterposedSynchronization(
            object : Synchronization {
                override fun beforeCompletion() = Unit

                // Runs on the committing thread, which still holds its admission permit: only start threads here.
                override fun afterCompletion(status: Int) {
                    if (status == Status.STATUS_COMMITTED) pending.forEach(::start)
                }
            },
        )
        return pending
    }

    /** Never throws, not even an Error: it runs inside the caller's commit. */
    private fun start(notification: Notification) {
        if (closed) return rejected(notification, "the service is stopping")
        if (!permits.tryAcquire()) {
            return rejected(notification, "too many deliveries in flight", mapOf("in_flight_limit" to MAX_IN_FLIGHT))
        }
        try {
            startThread { run(notification) }
        } catch (e: Throwable) {
            permits.release()
            rejected(notification, "its thread could not start", failureAttributes(e))
        }
    }

    /**
     * A notification that got no thread: its warning is written in its span too. Elsewhere, because
     * writing waits while the output is slower than the logs, and the caller must not. Never throws.
     */
    private fun rejected(
        notification: Notification,
        reason: String,
        details: Map<String, Any> = emptyMap(),
    ) {
        if (!warnings.tryAcquire()) {
            untold.incrementAndGet()
            return
        }
        try {
            Thread.ofVirtual().name(threadLabel()).start {
                try {
                    inSpan(notification) { dropped(notification, reason, details) }
                } finally {
                    warnings.release()
                }
                tellUntold()
            }
        } catch (e: Throwable) {
            warnings.release()
            untold.incrementAndGet()
        }
    }

    /**
     * One line for all the drops that got no warning of their own. Called after giving a permit back:
     * whoever finds none left knows that its holder will come through here.
     */
    private fun tellUntold() {
        while (untold.get() > 0 && warnings.tryAcquire()) {
            try {
                val count = untold.getAndSet(0)
                if (count > 0) logger.warn(STEP, "More notifications dropped", mapOf("dropped" to count))
            } finally {
                warnings.release()
            }
        }
    }

    /** The body of a delivery thread. It holds a permit, and gives it back whatever happens. */
    private fun run(notification: Notification) {
        try {
            inSpan(notification) { span ->
                try {
                    inRequestContext {
                        // Last thing before the handler. Read with the permit held: whoever stops the bus either
                        // sees this permit taken and waits, or this thread sees the stop and the handler never starts.
                        if (closed) {
                            dropped(notification, "the service is stopping")
                        } else {
                            notification.handler.handle(notification.event, Delivery(UUID.randomUUID(), attempt = 1))
                        }
                    }
                } catch (e: Throwable) {
                    // An Error too (a TODO(), a missing class): otherwise it would end as a stack trace on stderr.
                    span.recordFailure(e)
                    logger.error(STEP, "Notification handler failed", attributes = notification.names + failureAttributes(e))
                }
            }
        } finally {
            permits.release()
        }
    }

    /**
     * Runs [block] in a span of this notification, child of the caller's. Every line written after the
     * handoff goes through here: the caller's own span has usually ended by then.
     */
    private inline fun inSpan(
        notification: Notification,
        block: (Span) -> Unit,
    ) {
        val span =
            tracer
                .spanBuilder("notify ${notification.handler.name}")
                .setParent(notification.context)
                .setSpanKind(SpanKind.CONSUMER)
                .startSpan()
        try {
            notification.context
                .with(span)
                .makeCurrent()
                .use { block(span) }
        } finally {
            span.end()
        }
    }

    private fun dropped(
        notification: Notification,
        reason: String,
        details: Map<String, Any> = emptyMap(),
    ) = logger.warn(STEP, "Notification dropped: $reason", notification.names + details)

    /** From now on no handler starts: what is notified, or was accepted and has not started, is dropped. */
    internal fun closeAdmission() {
        closed = true
    }

    /** Waits until [deadlineNanos] (a `System.nanoTime` value) for the running deliveries; returns whether they finished. */
    internal fun awaitIdle(deadlineNanos: Long): Boolean {
        // Holding every permit means no delivery thread is alive. They are given back: `closed` keeps handlers from starting.
        val idle = permits.tryAcquire(MAX_IN_FLIGHT, max(0, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS)
        if (idle) {
            permits.release(MAX_IN_FLIGHT)
            // So that the warnings of what was dropped are in the log before it is closed.
            if (warnings.tryAcquire(MAX_IN_FLIGHT, max(0, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                warnings.release(MAX_IN_FLIGHT)
                tellUntold()
            }
        } else {
            logger.warn(STEP, "Stopping with notifications still running", mapOf("running" to MAX_IN_FLIGHT - permits.availablePermits()))
        }
        return idle
    }

    /** [closeAdmission], then [awaitIdle] for [timeout]. */
    internal fun stop(timeout: Duration): Boolean {
        closeAdmission()
        return awaitIdle(System.nanoTime() + timeout.toNanos())
    }

    private class Notification(
        eventName: String,
        val event: DomainEvent,
        val handler: EventHandler<DomainEvent>,
        val context: Context,
    ) {
        val names = mapOf("event" to eventName, "handler" to handler.name)
    }

    private companion object {
        const val STEP = "events_notify"
        const val MAX_IN_FLIGHT = 100

        /** Key of the pending notifications in the transaction's resources. */
        val PENDING = Any()

        val threadCount = AtomicLong()

        fun startVirtualThread(task: Runnable) {
            Thread.ofVirtual().name("notify-${threadCount.incrementAndGet()}").start(task)
        }
    }
}
