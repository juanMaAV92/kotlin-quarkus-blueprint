package com.juanmaav.blueprint.infra.events

import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.port.output.Delivery
import com.juanmaav.blueprint.core.port.output.DomainEvent
import com.juanmaav.blueprint.core.port.output.EventHandler
import com.juanmaav.blueprint.core.port.output.Events
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.core.port.output.UserRepository
import com.juanmaav.blueprint.fakes.RecordingLogger
import com.juanmaav.blueprint.fakes.uniqueEmail
import com.juanmaav.blueprint.infra.config.SpanCollector
import com.juanmaav.platform.logger.StructuredLogger
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.Tracer
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import jakarta.transaction.Status
import jakarta.transaction.TransactionSynchronizationRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@QuarkusTest
class NotifyTest {
    @Inject
    lateinit var events: Events

    @Inject
    lateinit var tx: Transactions

    @Inject
    lateinit var users: UserRepository

    @Inject
    lateinit var rows: OutboxRows

    @Inject
    lateinit var transactions: TransactionSynchronizationRegistry

    @Inject
    lateinit var tracer: Tracer

    @Inject
    lateinit var collector: SpanCollector

    @Inject
    lateinit var registry: EventRegistry

    private val logger = RecordingLogger()

    @BeforeEach
    fun reset() = Probes.reset()

    /** Counts down once per handler (there are two) that got the event of [key], after running [body]. */
    private fun delivered(
        key: String,
        body: (ProbeDelivery) -> Unit = {},
    ): CountDownLatch {
        val latch = CountDownLatch(2)
        Probes.script(key) {
            try {
                body(it)
            } finally {
                latch.countDown()
            }
        }
        return latch
    }

    private fun CountDownLatch.arrives(): Boolean = await(5, TimeUnit.SECONDS)

    /** Bounded: with a correct bus nothing is ever started, so this only costs its 200 ms. */
    private fun CountDownLatch.startedArriving(): Boolean = count < 2 || await(200, TimeUnit.MILLISECONDS)

    /** A dispatcher of its own, so a test can watch its log, fill it or stop it. */
    private fun dispatcher() = AfterCommitDispatcher(transactions, logger, tracer)

    /** Waits, without stopping it, until nothing is running. */
    private fun AfterCommitDispatcher.idle(): Boolean = awaitIdle(System.nanoTime() + Duration.ofSeconds(5).toNanos())

    /** Waits for the warnings of what was dropped, which are written on another thread. */
    private fun warnings(count: Int): List<RecordingLogger.Line> {
        val deadline = System.nanoTime() + 5_000_000_000
        while (logger.at("warn").size < count && System.nanoTime() < deadline) Thread.sleep(5)
        return logger.at("warn")
    }

    private fun probeHandlers() = registry.handlersOf(ProbeEvent("any"))

    private class Scripted(
        override val name: String,
        private val body: () -> Unit,
    ) : EventHandler<DomainEvent> {
        override val event = DomainEvent::class

        override fun handle(
            event: DomainEvent,
            delivery: Delivery,
        ) = body()
    }

    @Test
    fun `notify is delivered after the commit and sees committed data`() {
        val key = Probes.newKey()
        val user = User.create("Ana", uniqueEmail(), 30)
        val found = ConcurrentHashMap<String, Boolean>()
        // Each handler looks the user up in its own transaction: before the commit it would not be there.
        val delivered = delivered(key) { found[it.handler] = tx.read { users.findById(it.event.note) } != null }

        tx.write {
            users.insert(user)
            events.notify(ProbeEvent(key, user.id))
            assertFalse(delivered.startedArriving(), "delivered before the commit")
        }

        assertTrue(delivered.arrives())
        assertEquals(mapOf("probe-a" to true, "probe-b" to true), found.toMap())
        assertEquals(0, rows.ofKey(key).size, "notify stores nothing")
    }

    @Test
    fun `notify inside a joined transaction waits for the outermost commit`() {
        val key = Probes.newKey()
        val delivered = delivered(key)

        tx.write {
            tx.write { events.notify(ProbeEvent(key)) }
            assertFalse(delivered.startedArriving(), "delivered when the inner block returned")
        }

        assertTrue(delivered.arrives())
        assertEquals(2, Probes.of(key).size)
    }

    @Test
    fun `a rolled back transaction notifies nobody`() {
        val key = Probes.newKey()
        val delivered = delivered(key)

        assertThrows<IllegalStateException> {
            tx.write {
                events.notify(ProbeEvent(key))
                error("the use case fails")
            }
        }
        // Also when the inner block that notified is the one that failed and the caller swallowed it.
        assertThrows<Exception> {
            tx.write {
                runCatching {
                    tx.write {
                        events.notify(ProbeEvent(key))
                        error("the inner block fails")
                    }
                }
                // The transaction can only roll back from here on: there is nothing to wait for.
                events.notify(ProbeEvent(key))
            }
        }

        assertFalse(delivered.startedArriving())
        assertEquals(emptyList<ProbeDelivery>(), Probes.of(key))
    }

    @Test
    fun `without a transaction it is delivered right away`() {
        val key = Probes.newKey()
        val delivered = delivered(key)

        events.notify(ProbeEvent(key, "now"))

        assertTrue(delivered.arrives())
        val deliveries = Probes.of(key)
        assertEquals(setOf("probe-a", "probe-b"), deliveries.map { it.handler }.toSet())
        assertTrue(deliveries.all { it.virtualThread && it.transactionStatus == Status.STATUS_NO_TRANSACTION })
        assertTrue(deliveries.all { it.delivery.attempt == 1 && it.event == ProbeEvent(key, "now") })
    }

    @Test
    fun `notifying an event with no handler fails`() {
        val e = assertThrows<IllegalStateException> { events.notify(OrphanEvent("k")) }

        assertEquals("no handler for event OrphanEvent", e.message)
    }

    @Test
    fun `a failing handler does not affect the caller nor other handlers`() {
        val done = CountDownLatch(2)
        val healthy = AtomicInteger()
        val handlers =
            listOf(
                Scripted("broken") {
                    done.countDown()
                    // A handler is free to put personal data in its exception.
                    throw IllegalArgumentException("cannot write to ana@private.test", RuntimeException("smtp said no to ana@private.test"))
                },
                Scripted("healthy") {
                    healthy.incrementAndGet()
                    done.countDown()
                },
            )
        val dispatcher = dispatcher()

        tx.write { dispatcher.dispatch("test.probe", ProbeEvent("secret-key"), handlers) }

        assertTrue(done.arrives())
        assertTrue(dispatcher.idle(), "both deliveries finished")
        assertEquals(1, healthy.get())
        val line = logger.lines.single()
        assertEquals("error", line.level)
        assertEquals(setOf("event", "handler", "error_type", "root_cause_type", "error_at"), line.attributes.keys)
        assertEquals(
            listOf("test.probe", "broken", "IllegalArgumentException", "RuntimeException"),
            listOf("event", "handler", "error_type", "root_cause_type").map { line.attributes[it] },
        )
        assertTrue(line.attributes["error_at"].toString().startsWith("NotifyTest.kt:"), "${line.attributes}")
        assertEquals(null, line.error, "no stack trace: its text carries the messages")
        assertFalse(line.toString().contains("private.test") || line.toString().contains("smtp"), "$line")
    }

    @Test
    fun `a handler that throws an Error is logged like any other failure`() {
        val dispatcher = dispatcher()

        dispatcher.dispatch("test.probe", ProbeEvent("k"), listOf(Scripted("unfinished") { TODO("not written yet") }))

        assertTrue(dispatcher.idle(), "the delivery finished")
        val line = logger.lines.single()
        assertEquals("error", line.level)
        assertEquals("NotImplementedError", line.attributes["error_type"])
    }

    @Test
    fun `the caller does not wait for the handler`() {
        val key = Probes.newKey()
        val callerReturned = CountDownLatch(1)
        val sawTheCallerReturn = ConcurrentHashMap<String, Boolean>()
        // A handler run by the caller's own thread would wait here until the timeout and record false.
        val delivered = delivered(key) { sawTheCallerReturn[it.handler] = callerReturned.await(5, TimeUnit.SECONDS) }

        tx.write { events.notify(ProbeEvent(key)) }
        callerReturned.countDown()

        assertTrue(delivered.arrives())
        assertEquals(mapOf("probe-a" to true, "probe-b" to true), sawTheCallerReturn.toMap())
    }

    @Test
    fun `when full it drops and logs a warning`() {
        val running = CountDownLatch(100)
        val release = CountDownLatch(1)
        val delivered = AtomicInteger()
        val blocking =
            Scripted("slow") {
                delivered.incrementAndGet()
                running.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "never released" }
            }
        val dispatcher = dispatcher()

        try {
            repeat(100) { dispatcher.dispatch("test.probe", ProbeEvent("k"), listOf(blocking)) }
            assertTrue(running.arrives(), "100 deliveries in flight")

            dispatcher.dispatch("test.probe", ProbeEvent("secret-key"), listOf(blocking))

            val line = warnings(1).single()
            assertEquals(mapOf("event" to "test.probe", "handler" to "slow", "in_flight_limit" to 100), line.attributes)
        } finally {
            release.countDown()
        }
        assertTrue(dispatcher.stop(Duration.ofSeconds(5)))
        assertEquals(100, delivered.get(), "the one that did not fit was dropped, not queued")
    }

    @Test
    fun `a commit that drops notifications does not wait for the log, and none goes untold`() {
        val writable = CountDownLatch(1)
        val stuck =
            object : StructuredLogger by logger {
                override fun warn(
                    step: String,
                    message: String,
                    attributes: Map<String, Any?>,
                ) {
                    writable.await()
                    logger.warn(step, message, attributes)
                }
            }
        // It never gets a thread, so everything is dropped.
        val dispatcher = AfterCommitDispatcher(transactions, stuck, tracer) { error("no thread") }
        val handler = listOf(Scripted("any") {})
        val drops = 150

        assertTimeoutPreemptively(Duration.ofSeconds(5)) {
            repeat(drops) { dispatcher.dispatch("test.probe", ProbeEvent("k"), handler) }
        }
        assertEquals(0, logger.lines.size)

        writable.countDown()
        assertTrue(dispatcher.idle(), "every warning written")
        val (summaries, own) = logger.at("warn").partition { "dropped" in it.attributes }
        assertEquals(drops.toLong(), own.size + summaries.sumOf { it.attributes["dropped"] as Long })
    }

    @Test
    fun `the handler keeps the caller trace`() {
        val immediate = Probes.newKey()
        val afterCommit = Probes.newKey()
        val deliveredNow = delivered(immediate)
        val deliveredAfterCommit = delivered(afterCommit)
        val span = tracer.spanBuilder("caller").startSpan()

        span.makeCurrent().use {
            events.notify(ProbeEvent(immediate))
            tx.write { events.notify(ProbeEvent(afterCommit)) }
        }
        span.end()

        assertTrue(deliveredNow.arrives() && deliveredAfterCommit.arrives())
        val traceId = span.spanContext.traceId
        assertEquals(List(4) { traceId }, (Probes.of(immediate) + Probes.of(afterCommit)).map { it.traceId })
    }

    @Test
    fun `each notification has a request context of its own, ended when it finishes`() {
        val key = Probes.newKey()
        val dispatcher = dispatcher()

        repeat(2) { dispatcher.dispatch("test.probe", ProbeEvent(key), probeHandlers()) }

        assertTrue(dispatcher.idle(), "the four deliveries finished")
        val scopes = Probes.of(key).map { it.requestScope }
        assertEquals(4, scopes.toSet().size, "a request-scoped bean shared between deliveries: $scopes")
        assertEquals(scopes.toSet(), Probes.endedRequestScopes.toSet())
    }

    /** The line was written in a span of this notification, still open, child of the publisher's. */
    private fun assertUnder(
        publisher: Span,
        line: RecordingLogger.Line,
    ) {
        assertTrue(line.live, "logged under a span that had ended, or under none: $line")
        val span = collector.spans.single { it.spanId == line.span.spanContext.spanId }
        assertEquals(publisher.spanContext.spanId, span.parentSpanId, line.message)
        assertEquals(publisher.spanContext.traceId, span.traceId)
        assertTrue(span.name.startsWith("notify "), span.name)
    }

    private fun <T> published(block: () -> T): Pair<Span, T> {
        val publisher = tracer.spanBuilder("publisher").startSpan()
        try {
            return publisher to publisher.makeCurrent().use { block() }
        } finally {
            publisher.end()
        }
    }

    @Test
    fun `a notification admitted just before the stop does not start after it`() {
        // The thread of the notification is held back: the stop arrives between "admitted" and "running".
        val heldBack = CopyOnWriteArrayList<Runnable>()
        val delivered = AtomicInteger()
        val dispatcher = AfterCommitDispatcher(transactions, logger, tracer) { heldBack.add(it) }

        val (publisher) =
            published {
                dispatcher.dispatch("test.probe", ProbeEvent("k"), listOf(Scripted("late") { delivered.incrementAndGet() }))
            }
        assertEquals(1, heldBack.size)
        assertFalse(dispatcher.stop(Duration.ofMillis(50)), "its thread has not finished: the stop cannot call this idle")

        heldBack.single().run()

        assertEquals(0, delivered.get(), "the handler ran after the stop")
        assertTrue(dispatcher.stop(Duration.ofSeconds(5)), "the permit came back")
        val dropped = logger.at("warn").single { it.message.startsWith("Notification dropped") }
        assertUnder(publisher, dropped)
    }

    @Test
    fun `a notification dropped at the handoff logs in a span of its own`() {
        val heldBack = CopyOnWriteArrayList<Runnable>()
        val dispatcher = AfterCommitDispatcher(transactions, logger, tracer) { heldBack.add(it) }
        val handler = listOf(Scripted("late") {})
        repeat(100) { dispatcher.dispatch("test.probe", ProbeEvent("k"), handler) }

        val (saturated) = published { dispatcher.dispatch("test.probe", ProbeEvent("k"), handler) }
        dispatcher.closeAdmission()
        val (stopping) = published { dispatcher.dispatch("test.probe", ProbeEvent("k"), handler) }
        // Before the ones held back, which find it stopping too.
        val lines = warnings(2)
        heldBack.forEach { it.run() }

        assertUnder(saturated, lines.single { "too many" in it.message })
        assertUnder(stopping, lines.first { "stopping" in it.message })
    }

    @Test
    fun `a thread that cannot start logs in a span of the notification`() {
        val dispatcher = AfterCommitDispatcher(transactions, logger, tracer) { error("no thread") }

        val (publisher) = published { dispatcher.dispatch("test.probe", ProbeEvent("k"), listOf(Scripted("late") {})) }

        assertUnder(publisher, warnings(1).single())
    }

    @Test
    fun `what is logged while the request context starts and ends is in the span of the notification`() {
        val dispatcher = dispatcher()
        Probes.onRequestContext = { logger.info("probe", "context starts") }
        Probes.onRequestScopeEnd = { logger.info("probe", "context ends") }

        val (publisher) = published { dispatcher.dispatch("test.probe", ProbeEvent("k"), probeHandlers().take(1)) }

        assertTrue(dispatcher.idle(), "the delivery thread finished")
        listOf("context starts", "context ends").forEach { message ->
            assertUnder(publisher, logger.at("info").single { it.message == message })
        }
    }

    @Test
    fun `a stop that arrives while the request context starts keeps the handler from running`() {
        val delivered = AtomicInteger()
        val dispatcher = dispatcher()
        Probes.onRequestContext = { dispatcher.closeAdmission() }

        dispatcher.dispatch("test.probe", ProbeEvent("k"), listOf(Scripted("late") { delivered.incrementAndGet() }))

        assertTrue(dispatcher.idle(), "the delivery thread finished")
        assertEquals(0, delivered.get(), "the handler ran after the stop")
        assertEquals(1, logger.at("warn").count { it.message.startsWith("Notification dropped") })
    }

    @Test
    fun `a thread that cannot start gives its permit back, whatever it throws`() {
        val failures = AtomicInteger()
        val delivered = CountDownLatch(100)
        val handler = listOf(Scripted("counted") { delivered.countDown() })
        val dispatcher =
            AfterCommitDispatcher(transactions, logger, tracer) { task ->
                // The first 100 starts fail, half with an Error; a leaked permit each would leave no room for the rest.
                when (val n = failures.incrementAndGet()) {
                    in 1..100 -> if (n % 2 == 0) throw InternalError("unable to create native thread") else error("no thread")
                    else -> Thread.ofVirtual().start(task)
                }
            }

        // The first two inside a commit, one with each kind of failure: neither may reach the caller's transaction.
        repeat(2) { tx.write { dispatcher.dispatch("test.probe", ProbeEvent("k"), handler) } }
        repeat(98) { dispatcher.dispatch("test.probe", ProbeEvent("k"), handler) }
        repeat(100) { dispatcher.dispatch("test.probe", ProbeEvent("k"), handler) }

        assertTrue(delivered.arrives(), "${delivered.count} deliveries found no permit")
        assertTrue(dispatcher.stop(Duration.ofSeconds(5)))
        assertEquals(100, logger.at("warn").size)
    }

    @Test
    fun `stopping waits for the running deliveries and drops what comes later`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = AtomicInteger()
        val slow =
            Scripted("slow") {
                started.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "never released" }
                delivered.incrementAndGet()
            }
        val dispatcher = dispatcher()

        dispatcher.dispatch("test.probe", ProbeEvent("k"), listOf(slow))
        try {
            assertTrue(started.arrives())
            assertFalse(dispatcher.stop(Duration.ofMillis(50)), "the delivery is still running")
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val stopped = executor.submit<Boolean> { dispatcher.stop(Duration.ofSeconds(5)) }
                release.countDown()
                assertTrue(stopped.get(5, TimeUnit.SECONDS))
            }
        } finally {
            release.countDown()
        }
        assertEquals(1, delivered.get())

        dispatcher.dispatch("test.probe", ProbeEvent("k"), listOf(slow))

        assertEquals(1, delivered.get())
        assertEquals(2, warnings(2).size, "the stop that timed out, and the drop")
    }
}
