package com.juanmaav.blueprint.infra.events

import com.juanmaav.blueprint.core.port.output.DatabaseBusyException
import com.juanmaav.blueprint.core.port.output.Delivery
import com.juanmaav.blueprint.core.port.output.Events
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.fakes.RecordingLogger
import com.juanmaav.blueprint.fakes.uniqueEmail
import io.opentelemetry.api.trace.Tracer
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import jakarta.transaction.Status
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@QuarkusTest
class OutboxRelayTest {
    @Inject
    lateinit var events: Events

    @Inject
    lateinit var tx: Transactions

    @Inject
    lateinit var rows: OutboxRows

    @Inject
    lateinit var relay: OutboxRelay

    @Inject
    lateinit var store: OutboxStore

    @Inject
    lateinit var registry: EventRegistry

    @Inject
    lateinit var tracer: Tracer

    private val logger = RecordingLogger()

    @BeforeEach
    fun reset() {
        rows.clear()
        Probes.reset()
    }

    private fun publish(
        key: String = Probes.newKey(),
        note: String = "",
    ): String = key.also { tx.write { events.publish(ProbeEvent(it, note)) } }

    /** A row for `probe-a` only. */
    private fun probeRow(
        key: String = Probes.newKey(),
        attempts: Int = 0,
    ) = rows.add(payload = """{"key":"$key"}""", attempts = attempts)

    /** A relay of its own, so a test can stop it, watch its log or give it a database that is busy. */
    private fun relay(transactions: Transactions = tx) = OutboxRelay(transactions, store, registry, tracer, logger)

    private fun row(
        key: String,
        handler: String,
    ): OutboxEntity = rows.ofKey(key).single { it.handler == handler }

    /** Counts its writes, and fails with [DatabaseBusyException] from the write number [busyFrom] on. */
    private inner class CountingTransactions(
        private val busyFrom: Int = Int.MAX_VALUE,
    ) : Transactions {
        val writes = AtomicInteger()

        override fun <T> write(block: () -> T): T =
            if (writes.incrementAndGet() >=
                busyFrom
            ) {
                throw DatabaseBusyException()
            } else {
                tx.write(block)
            }

        override fun <T> read(block: () -> T): T = tx.read(block)
    }

    /** A handler that signals when it starts and then waits to be released. */
    private class Blocked(
        key: String,
        deliveries: Int = 1,
    ) {
        val started = CountDownLatch(deliveries)

        /** Reaches zero only if one delivery more than expected starts. */
        val oneTooMany = CountDownLatch(deliveries + 1)
        val release = CountDownLatch(1)
        val running = AtomicInteger()
        val mostAtOnce = AtomicInteger()

        init {
            Probes.script(key) {
                mostAtOnce.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                started.countDown()
                oneTooMany.countDown()
                try {
                    check(release.await(10, TimeUnit.SECONDS)) { "never released" }
                } finally {
                    running.decrementAndGet()
                }
            }
        }

        fun awaitStarted() = assertTrue(started.await(5, TimeUnit.SECONDS), "the blocked deliveries never started")
    }

    /**
     * Waits until only the stuck delivery has a slot. The round that started it may still be looking
     * for more: a row the test then makes due must not be taken by it.
     */
    private fun OutboxRelay.onlyTheBlockedDeliveryIsLeft() =
        assertTrue(awaitSlots(atMost = 1, System.nanoTime() + Duration.ofSeconds(5).toNanos()), "more than one slot still taken")

    @Test
    fun `one row per handler, and only the failed one is retried`() {
        val key = Probes.newKey()
        Probes.script(key) { if (it.handler == "probe-b" && it.delivery.attempt == 1) error("b is down") }
        publish(key)

        assertEquals(2, relay.runOnce())

        assertEquals(OutboxStatus.SENT, row(key, "probe-a").status)
        assertEquals(OutboxStatus.PENDING, row(key, "probe-b").status)

        rows.expire(checkNotNull(row(key, "probe-b").id))
        assertEquals(1, relay.runOnce())

        assertEquals(OutboxStatus.SENT, row(key, "probe-b").status)
        assertEquals(
            listOf("probe-a 1", "probe-b 1", "probe-b 2"),
            Probes.of(key).map { "${it.handler} ${it.delivery.attempt}" }.sorted(),
        )
    }

    @Test
    fun `a delivered row is marked SENT and not delivered again`() {
        val before = rows.now()
        val key = publish()

        assertEquals(2, relay.runOnce())
        assertEquals(0, relay.runOnce())

        val delivered = Probes.of(key)
        assertEquals(2, delivered.size)
        rows.ofKey(key).forEach { row ->
            assertEquals(OutboxStatus.SENT, row.status)
            assertEquals(1, row.attempts)
            assertNull(row.lastError)
            assertFalse(checkNotNull(row.sentAt).isBefore(before), "sent_at ${row.sentAt}")
            assertFalse(row.createdAt.isBefore(before), "created_at ${row.createdAt}")
            // The handler gets the row id, which is what an external receiver deduplicates by.
            assertEquals(Delivery(checkNotNull(row.id), 1), delivered.single { it.handler == row.handler }.delivery)
        }
    }

    @Test
    fun `a failing delivery is rescheduled with backoff`() {
        val key = Probes.newKey()
        Probes.script(key) { if (it.handler == "probe-a") error("boom") }
        publish(key)

        val before = rows.now()
        relay.runOnce()
        val after = rows.now()

        val failed = row(key, "probe-a")
        assertEquals(OutboxStatus.PENDING, failed.status)
        assertEquals(1, failed.attempts)
        assertNull(failed.sentAt)
        // 2^1 seconds after the failure, on the database clock.
        assertFalse(failed.nextAttemptAt.isBefore(before.plusSeconds(2)), "too early: ${failed.nextAttemptAt}")
        assertFalse(failed.nextAttemptAt.isAfter(after.plusSeconds(2)), "too late: ${failed.nextAttemptAt}")
        assertEquals(0, relay.runOnce(), "not due yet")
    }

    @Test
    fun `a handler that throws an Error fails its row only`() {
        val key = Probes.newKey()
        Probes.script(key) { if (it.handler == "probe-a") TODO("not written yet") }
        publish(key)

        assertEquals(2, relay.runOnce())

        row(key, "probe-a").let {
            assertEquals(OutboxStatus.PENDING, it.status)
            assertEquals(1, it.attempts)
            assertTrue(it.lastError.orEmpty().startsWith("NotImplementedError at "), it.lastError)
        }
        assertEquals(OutboxStatus.SENT, row(key, "probe-b").status)
    }

    @Test
    fun `the backoff doubles up to five minutes`() {
        assertEquals(listOf(2, 4, 8, 256, 300, 300), listOf(1, 2, 3, 8, 9, 10).map { OutboxRelay.backoffSeconds(it) })
    }

    @Test
    fun `after 10 attempts it is FAILED and others keep flowing`() {
        val key = Probes.newKey()
        Probes.script(key) { if (it.handler == "probe-a") error("always down") }
        publish(key)
        val id = checkNotNull(row(key, "probe-a").id)

        repeat(10) { round ->
            assertEquals(OutboxStatus.PENDING, rows.byId(id).status, "before attempt ${round + 1}")
            rows.expire(id)
            relay.runOnce()
        }

        val failed = rows.byId(id)
        assertEquals(OutboxStatus.FAILED, failed.status)
        assertEquals(10, failed.attempts)
        assertTrue(failed.lastError.orEmpty().startsWith("IllegalStateException at "), failed.lastError)
        assertEquals(10, Probes.of(key).count { it.handler == "probe-a" })

        rows.expire(id)
        val other = publish()
        assertEquals(2, relay.runOnce(), "only the two rows of the new event")

        assertEquals(10, Probes.of(key).count { it.handler == "probe-a" }, "a FAILED row is never delivered again")
        assertEquals(listOf(OutboxStatus.SENT, OutboxStatus.SENT), rows.ofKey(other).map { it.status })
        assertEquals(OutboxStatus.SENT, row(key, "probe-b").status)
    }

    @Test
    fun `an unknown handler or event fails that row only`() {
        val key = Probes.newKey()
        val payload = """{"key":"$key","note":""}"""
        val goneHandler = rows.add(handler = "removed-handler", payload = payload)
        val otherEvent = rows.add(event = "test.renamed", handler = "probe-a", payload = payload)
        val healthy = rows.add(handler = "probe-b", payload = payload)

        assertEquals(3, relay.runOnce())

        assertEquals(OutboxStatus.SENT, rows.byId(healthy).status)
        // An ordinary failed attempt: during a rolling deploy another replica may know the handler.
        rows.byId(goneHandler).let {
            assertEquals(OutboxStatus.PENDING, it.status)
            assertEquals(1, it.attempts)
            assertTrue(it.lastError.orEmpty().startsWith("UnknownHandlerException at EventRegistry.kt:"), it.lastError)
        }
        rows.byId(otherEvent).let {
            assertEquals(OutboxStatus.PENDING, it.status)
            assertTrue(it.lastError.orEmpty().startsWith("EventMismatchException at EventRegistry.kt:"), it.lastError)
        }
        assertEquals(listOf("probe-b"), Probes.of(key).map { it.handler })
    }

    @Test
    fun `an unknown payload field is ignored`() {
        val key = Probes.newKey()
        val id = rows.add(payload = """{"key":"$key","note":"n","added_by_a_newer_version":{"x":1}}""")

        relay.runOnce()

        assertEquals(OutboxStatus.SENT, rows.byId(id).status)
        assertEquals(listOf(ProbeEvent(key, "n")), Probes.of(key).map { it.event })
    }

    @Test
    fun `last_error and the logs say where a delivery failed, never the exception message or the payload`() {
        val key = Probes.newKey()
        val email = uniqueEmail("private")
        // A handler is free to put personal data in its exception: here, the email of the event.
        Probes.script(key) {
            throw IllegalArgumentException("cannot write to ${it.event.note}", RuntimeException("smtp said no to ${it.event.note}"))
        }
        val failing = rows.add(payload = """{"key":"$key","note":"$email"}""")
        val unreadable = rows.add(payload = """{"key":"${Probes.newKey()}","note":{"secret":"$email"}}""")
        val relay = relay()

        assertEquals(2, relay.runOnce())

        val lastError = checkNotNull(rows.byId(failing).lastError)
        // Type, root cause and the first frame of the application: enough to find the line.
        assertTrue(Regex("""IllegalArgumentException cause=RuntimeException at OutboxRelayTest\.kt:\d+""").matches(lastError), lastError)
        assertTrue(
            Regex("""UnreadablePayloadException cause=MismatchedInputException at EventRegistry\.kt:\d+""")
                .matches(rows.byId(unreadable).lastError.orEmpty()),
            rows.byId(unreadable).lastError,
        )
        val warnings = logger.at("warn")
        assertEquals(2, warnings.size)
        val logged = logger.lines.joinToString("\n")
        listOf(email, "cannot write", "smtp said no", key).forEach { assertFalse(logged.contains(it), "'$it' in $logged") }
        assertTrue(logger.lines.all { it.error == null }, "no stack trace: its text carries the messages")
        val attributes = warnings.single { it.attributes["outbox_id"] == failing.toString() }.attributes
        assertEquals("IllegalArgumentException", attributes["error_type"])
        assertEquals("RuntimeException", attributes["root_cause_type"])
        assertTrue(attributes["error_at"].toString().startsWith("OutboxRelayTest.kt:"), "$attributes")
        assertFalse(attributes.containsKey("error_message"))
    }

    @Test
    fun `an expired reservation is picked up again`() {
        val key = Probes.newKey()
        val id = probeRow(key)
        // A relay that reserved the row and died before delivering it.
        val reserved = tx.write { store.reserve(limit = 1, reservationSeconds = 60, maxAttempts = 10) }.single()
        assertEquals(id to 1, reserved.id to reserved.attempt)

        assertEquals(0, relay.runOnce(), "reserved for 60 s: nobody else takes it")
        val reservedUntil = rows.byId(id).nextAttemptAt
        assertTrue(reservedUntil.isAfter(rows.now().plusSeconds(50)), "reserved until $reservedUntil")

        rows.expire(id)
        assertEquals(1, relay.runOnce())

        assertEquals(OutboxStatus.SENT, rows.byId(id).status)
        assertEquals(listOf(2), Probes.of(key).map { it.delivery.attempt })
    }

    @Test
    fun `a reservation that expires on the last attempt ends as FAILED without another delivery`() {
        val key = Probes.newKey()
        val id = probeRow(key, attempts = 10)
        val relay = relay()

        assertEquals(1, relay.runOnce())

        val row = rows.byId(id)
        assertEquals(OutboxStatus.FAILED, row.status)
        assertEquals(10, row.attempts)
        assertEquals("no result recorded for the last attempt", row.lastError)
        assertEquals(emptyList<ProbeDelivery>(), Probes.of(key))
        assertEquals(1, logger.at("error").size)
    }

    @Test
    fun `a relay that finishes late does not overwrite the result of the one that took the row`() {
        val key = Probes.newKey()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        Probes.script(key) {
            when (it.delivery.attempt) {
                1 -> {
                    started.countDown()
                    check(release.await(10, TimeUnit.SECONDS)) { "never released" }
                }
                else -> error("the second attempt fails")
            }
        }
        val id = probeRow(key)
        val late = relay()

        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val slow = executor.submit<Int> { late.runOnce() }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS), "the first delivery never started")
                late.onlyTheBlockedDeliveryIsLeft()
                rows.expire(id) // its reservation runs out while it is still delivering
                assertEquals(1, relay.runOnce())
            } finally {
                release.countDown()
            }
            assertEquals(1, slow.get(5, TimeUnit.SECONDS))
        }

        // The first attempt succeeded, late: the row belongs to the second attempt, and so does its result.
        val row = rows.byId(id)
        assertEquals(OutboxStatus.PENDING, row.status)
        assertEquals(2, row.attempts)
        assertTrue(row.lastError.orEmpty().startsWith("IllegalStateException at "), row.lastError)
        assertNull(row.sentAt)
        assertEquals(1, logger.at("warn").count { it.message.startsWith("Late result ignored") })
    }

    @Test
    fun `two relays never deliver the same reservation`() {
        val keys = List(25) { publish() } // 25 events, two handlers each: 50 rows
        val start = CountDownLatch(1)
        val relays = List(2) { relay() }

        val processed =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val runs =
                    relays.map { relay ->
                        executor.submit<Int> {
                            check(start.await(5, TimeUnit.SECONDS)) { "never started" }
                            // A relay skips the rows the other one has locked at that instant: go on until nothing is due.
                            generateSequence { relay.runOnce() }.takeWhile { it > 0 }.sum()
                        }
                    }
                start.countDown()
                runs.sumOf { it.get(30, TimeUnit.SECONDS) }
            }

        assertEquals(0, relay.runOnce(), "nothing was left due")
        assertEquals(50, processed)
        val deliveries = keys.flatMap { Probes.of(it) }
        assertEquals(50, deliveries.size)
        assertEquals(50, deliveries.map { it.delivery.id }.toSet().size)
        assertTrue(deliveries.all { it.delivery.attempt == 1 })
        assertTrue(keys.flatMap { rows.ofKey(it) }.all { it.status == OutboxStatus.SENT })
    }

    @Test
    fun `a row locked by another transaction does not hold back the rest`() {
        val lockedKey = Probes.newKey()
        val freeKey = Probes.newKey()
        val locked = probeRow(lockedKey) // the older one: a relay that waited for locks would stop here
        val free = probeRow(freeKey)

        rows.whileLocked(locked) {
            assertEquals(1, relay.runOnce())

            assertEquals(OutboxStatus.SENT, rows.byId(free).status)
            assertEquals(1, Probes.of(freeKey).size)
            assertEquals(emptyList<ProbeDelivery>(), Probes.of(lockedKey))
        }

        assertEquals(0, rows.byId(locked).attempts)
        assertEquals(1, relay.runOnce())
        assertEquals(OutboxStatus.SENT, rows.byId(locked).status)
    }

    @Test
    fun `at most 50 deliveries run at once`() {
        val key = Probes.newKey()
        val blocked = Blocked(key, deliveries = 50)
        repeat(70) { probeRow(key) }

        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val run = executor.submit<Int> { relay.runOnce() }
            try {
                blocked.awaitStarted()
                // Bounded: one delivery more, if the limit were not kept, would start within this wait.
                assertFalse(blocked.oneTooMany.await(300, TimeUnit.MILLISECONDS), "one delivery more started")
            } finally {
                blocked.release.countDown()
            }
            assertEquals(70, run.get(10, TimeUnit.SECONDS))
        }

        assertEquals(50, blocked.mostAtOnce.get())
        assertEquals(70, Probes.of(key).size)
    }

    @Test
    fun `rows reserved and recorded together keep their own result`() {
        val good = Probes.newKey()
        val bad = Probes.newKey()
        Probes.script(bad) { error("down") }
        repeat(80) { probeRow(good) }
        repeat(40) { probeRow(bad) }
        val transactions = CountingTransactions()

        assertEquals(120, relay(transactions).runOnce())

        assertTrue(rows.ofKey(good).all { it.status == OutboxStatus.SENT && it.sentAt != null && it.lastError == null })
        assertTrue(rows.ofKey(bad).all { it.status == OutboxStatus.PENDING && it.sentAt == null && it.lastError != null })
        assertTrue((rows.ofKey(good) + rows.ofKey(bad)).all { it.attempts == 1 })
        // One by one it would be 240. How many share each transaction depends on the moment.
        assertTrue(transactions.writes.get() < 120, "${transactions.writes} transactions for 120 rows")
    }

    @Test
    fun `a hung handler takes one slot and the other rows keep flowing, tick after tick`() {
        val hungKey = Probes.newKey()
        val hung = Blocked(hungKey)
        val hungRow = probeRow(hungKey)
        val relay = relay()

        try {
            relay.deliverDue() // a tick: it must come back with the delivery still running
            hung.awaitStarted()

            val keys = List(130) { Probes.newKey() }
            val delivered = CountDownLatch(130)
            keys.forEach { key ->
                Probes.script(key) { delivered.countDown() }
                probeRow(key)
            }
            relay.deliverDue()

            assertTrue(delivered.await(10, TimeUnit.SECONDS), "${delivered.count} of 130 rows not delivered behind a hung handler")
            assertEquals(1L, hung.release.count, "the hung delivery is still running")
            assertEquals(OutboxStatus.PENDING, rows.byId(hungRow).status)
        } finally {
            hung.release.countDown()
        }
        assertTrue(relay.stop(Duration.ofSeconds(5)))
        assertEquals(OutboxStatus.SENT, rows.byId(hungRow).status)
        assertEquals(131L, rows.count())
        assertEquals(0, relay(tx).runOnce(), "everything was delivered and recorded")
    }

    @Test
    fun `an idle tick costs one query`() {
        val transactions = CountingTransactions()
        val relay = relay(transactions)

        relay.deliverDue()

        val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        while (transactions.writes.get() == 0 && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue(relay.awaitIdle(System.nanoTime() + Duration.ofSeconds(5).toNanos()), "the tick's round finished")
        assertEquals(1, transactions.writes.get())
    }

    @Test
    fun `no transaction is active while delivering`() {
        val key = Probes.newKey()
        val opened = AtomicInteger()
        // A handler may open its own transaction: nothing is left to join.
        Probes.script(key) { opened.addAndGet(tx.write { rows.count().toInt().coerceAtLeast(1) }) }
        publish(key)

        relay.runOnce()

        val delivered = Probes.of(key)
        assertEquals(2, delivered.size)
        assertEquals(listOf(Status.STATUS_NO_TRANSACTION, Status.STATUS_NO_TRANSACTION), delivered.map { it.transactionStatus })
        assertTrue(delivered.all { it.virtualThread })
        assertTrue(opened.get() >= 2)
        assertEquals(listOf(OutboxStatus.SENT, OutboxStatus.SENT), rows.ofKey(key).map { it.status })
    }

    @Test
    fun `each delivery has a request context of its own, ended when it finishes`() {
        val key = Probes.newKey()
        repeat(3) { probeRow(key) }

        assertEquals(3, relay.runOnce())

        val scopes = Probes.of(key).map { it.requestScope }
        assertEquals(3, scopes.toSet().size, "a request-scoped bean shared between deliveries: $scopes")
        assertEquals(scopes.toSet(), Probes.endedRequestScopes.toSet())
    }

    @Test
    fun `delivery continues the original trace`() {
        val key = Probes.newKey()
        val span = tracer.spanBuilder("publisher").startSpan()
        span.makeCurrent().use { publish(key) }
        span.end()
        val untraced = publish()

        relay.runOnce()

        val traceId = span.spanContext.traceId
        assertEquals(listOf(traceId, traceId), Probes.of(key).map { it.traceId })
        // Published with no trace: each delivery starts one, so its lines can still be found together.
        val own = Probes.of(untraced).map { it.traceId }
        assertTrue(own.none { it == traceId || it == "0".repeat(32) }, "$own")
    }

    @Test
    fun `a busy database skips the round with a warning`() {
        val key = publish()
        val relay = relay(CountingTransactions(busyFrom = 1))

        assertEquals(0, relay.runOnce())
        assertEquals(0, relay.cleanUp())

        assertEquals(listOf("warn", "warn"), logger.lines.map { it.level })
        assertEquals(emptyList<ProbeDelivery>(), Probes.of(key))
        assertEquals(listOf(0, 0), rows.ofKey(key).map { it.attempts })
    }

    @Test
    fun `a busy database while recording a result leaves the row reserved, with warnings only`() {
        val key = Probes.newKey()
        val id = probeRow(key)
        val relay = relay(CountingTransactions(busyFrom = 2)) // the reservation gets in, nothing after it

        assertEquals(1, relay.runOnce())

        assertEquals(1, Probes.of(key).size)
        assertTrue(logger.lines.all { it.level == "warn" }, "${logger.lines}")
        assertEquals(1, logger.lines.count { it.message.startsWith("Result not recorded") })
        val row = rows.byId(id)
        assertEquals(OutboxStatus.PENDING, row.status)
        assertEquals(1, row.attempts)
        assertTrue(row.nextAttemptAt.isAfter(rows.now().plusSeconds(50)), "still reserved: ${row.nextAttemptAt}")
    }

    @Test
    fun `cleanup deletes what was sent more than 7 days ago, a bounded number per run`() {
        fun sent(daysAgo: Int) = rows.add(payload = """{"key":"cleanup"}""", status = OutboxStatus.SENT, sentDaysAgo = daysAgo)
        val old = sent(daysAgo = 8)
        val recent = sent(daysAgo = 6)
        val failed = rows.add(payload = """{"key":"cleanup"}""", status = OutboxStatus.FAILED, dueInSeconds = -3_000_000)
        val pending = rows.add(payload = """{"key":"cleanup"}""", dueInSeconds = 3_600)

        assertEquals(1, relay.cleanUp())

        assertEquals(setOf(recent, failed, pending), rows.ofKey("cleanup").map { it.id }.toSet())
        assertFalse(rows.ofKey("cleanup").any { it.id == old })

        repeat(5) { sent(daysAgo = 9) }
        assertEquals(3, tx.write { store.deleteSent(olderThanSeconds = 7 * 86_400, limit = 3) })
        assertEquals(2, relay.cleanUp())
    }

    @Test
    fun `a stop that arrives during the reservation rolls it back`() {
        listOf(0, 9).forEach { attempts ->
            rows.clear()
            val key = Probes.newKey()
            val id = probeRow(key, attempts = attempts)
            val dueSince = rows.byId(id).nextAttemptAt
            val reserving = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val relay =
                relay(
                    object : Transactions by tx {
                        // Holds the reservation inside its transaction, before it touches the row.
                        override fun <T> write(block: () -> T): T =
                            tx.write {
                                reserving.countDown()
                                check(resume.await(5, TimeUnit.SECONDS)) { "never resumed" }
                                block()
                            }
                    },
                )

            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val round = executor.submit<Int> { relay.runOnce() }
                try {
                    assertTrue(reserving.await(5, TimeUnit.SECONDS), "the reservation never started")
                    assertFalse(relay.stop(Duration.ofMillis(50)), "the round is still reserving")
                } finally {
                    resume.countDown()
                }
                assertEquals(0, round.get(5, TimeUnit.SECONDS), "no row taken")
            }

            val row = rows.byId(id)
            assertEquals(attempts to OutboxStatus.PENDING, row.attempts to row.status)
            assertEquals(dueSince, row.nextAttemptAt, "still due")
            assertEquals(emptyList<ProbeDelivery>(), Probes.of(key))
        }
        assertTrue(logger.lines.all { it.message.startsWith("Stopping with") }, "a rolled back claim is not a failure: ${logger.lines}")
    }

    @Test
    fun `stopping waits for the running deliveries and never spends an attempt on one that did not start`() {
        val key = Probes.newKey()
        val blocked = Blocked(key)
        val running = probeRow(key)
        val relay = relay()

        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val round = executor.submit<Int> { relay.runOnce() }
            // Due while the relay stops: one fresh, one on its last attempt.
            val fresh: UUID
            val last: UUID
            try {
                blocked.awaitStarted()
                relay.onlyTheBlockedDeliveryIsLeft()
                fresh = probeRow()
                last = probeRow(attempts = 9)
                assertFalse(relay.stop(Duration.ofMillis(50)), "the delivery is still running")
                val stopped = executor.submit<Boolean> { relay.stop(Duration.ofSeconds(5)) }
                blocked.release.countDown()
                assertTrue(stopped.get(5, TimeUnit.SECONDS), "the delivery had finished")
            } finally {
                blocked.release.countDown()
            }
            assertEquals(1, round.get(5, TimeUnit.SECONDS), "it took nothing else after the stop")
            assertEquals(OutboxStatus.SENT, rows.byId(running).status)

            assertEquals(0, relay.runOnce())
            relay.deliverDue()
            assertEquals(0, relay.cleanUp())
            assertTrue(relay.stop(Duration.ofSeconds(5)))
            assertEquals(
                listOf(0 to OutboxStatus.PENDING, 9 to OutboxStatus.PENDING),
                listOf(fresh, last).map { rows.byId(it).let { row -> row.attempts to row.status } },
            )
        }
    }
}
