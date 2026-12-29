package com.juanmaav.blueprint.infra.events

import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.fakes.RecordingLogger
import io.opentelemetry.api.trace.Tracer
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import jakarta.transaction.TransactionSynchronizationRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@QuarkusTest
class ShutdownTest {
    @Inject
    lateinit var tx: Transactions

    @Inject
    lateinit var transactions: TransactionSynchronizationRegistry

    @Inject
    lateinit var registry: EventRegistry

    @Inject
    lateinit var store: OutboxStore

    @Inject
    lateinit var tracer: Tracer

    @Inject
    lateinit var rows: OutboxRows

    private val logger = RecordingLogger()

    @BeforeEach
    fun reset() {
        rows.clear()
        Probes.reset()
    }

    @Test
    fun `stopping closes both paths first and gives them one deadline between the two`() {
        val relay = OutboxRelay(tx, store, registry, tracer, logger)
        val dispatcher = AfterCommitDispatcher(transactions, logger, tracer)
        val bus = DefaultEvents(tx, transactions, registry, store, dispatcher, relay)
        val key = Probes.newKey()
        // One published delivery and two notified ones, all hanging.
        val started = CountDownLatch(3)
        val release = CountDownLatch(1)
        Probes.script(key) {
            started.countDown()
            check(release.await(10, TimeUnit.SECONDS)) { "never released" }
        }
        val published = rows.add(payload = """{"key":"$key"}""")

        try {
            relay.deliverDue()
            bus.notify(ProbeEvent(key))
            assertTrue(started.await(5, TimeUnit.SECONDS), "the three deliveries never started")
            // The worker that a worker starts when it takes a row has found nothing and left: it cannot take the next row.
            assertTrue(relay.awaitWorkers(atMost = 1, System.nanoTime() + Duration.ofSeconds(5).toNanos()))
            val waiting = rows.add(payload = """{"key":"${Probes.newKey()}"}""")

            val before = System.nanoTime()
            assertFalse(bus.stop(Duration.ofSeconds(1)), "deliveries are still running on both paths")
            val waited = Duration.ofNanos(System.nanoTime() - before)

            // One second for both, not one each.
            assertTrue(waited >= Duration.ofMillis(990) && waited < Duration.ofMillis(1_800), "waited $waited")
            // Admission is closed on both, although neither became idle.
            assertEquals(0, relay.runOnce())
            assertEquals(0, rows.byId(waiting).attempts)
            bus.notify(ProbeEvent(key))
        } finally {
            release.countDown()
        }

        assertTrue(bus.stop(Duration.ofSeconds(5)), "everything that was running finished")
        // The stop also waited for these to be written.
        assertEquals(2, logger.at("warn").count { it.message.startsWith("Notification dropped") }, "one per handler")
        assertEquals(OutboxStatus.SENT, rows.byId(published).status)
        assertEquals(3, Probes.of(key).size)
    }
}
