package com.juanmaav.blueprint.infra.config

import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.platform.concurrent.Parallel
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.Tracer
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicInteger

@QuarkusTest
class ConcurrencyConfigTest {
    @Inject
    lateinit var parallel: Parallel

    @Inject
    lateinit var tx: Transactions

    @Inject
    lateinit var tracer: Tracer

    private fun traceOfThisThread(): String = "${Span.current().spanContext.traceId} virtual=${Thread.currentThread().isVirtual}"

    @Test
    fun `parallel tasks keep the trace of the caller`() {
        val span = tracer.spanBuilder("caller").startSpan()

        val (a, b) = span.makeCurrent().use { parallel.both(::traceOfThisThread, ::traceOfThisThread) }
        val mapped = span.makeCurrent().use { parallel.map(listOf(1, 2, 3), concurrency = 2) { traceOfThisThread() } }
        span.end()

        val expected = "${span.spanContext.traceId} virtual=true"
        assertEquals(List(5) { expected }, listOf(a, b) + mapped)
    }

    @Test
    fun `Parallel inside a transaction fails before any task starts`() {
        val started = AtomicInteger()

        val inWrite =
            assertThrows<IllegalStateException> { tx.write { parallel.both({ started.incrementAndGet() }, { started.incrementAndGet() }) } }
        val inRead =
            assertThrows<IllegalStateException> { tx.read { parallel.map(listOf(1, 2), concurrency = 2) { started.incrementAndGet() } } }

        assertEquals("Parallel inside a transaction: move it out", inWrite.message)
        assertEquals("Parallel inside a transaction: move it out", inRead.message)
        assertEquals(0, started.get())
    }

    @Test
    fun `Parallel works right after a transaction, and each task may open its own`() {
        tx.write { "done" }

        val results = parallel.map(listOf(1, 2, 3), concurrency = 3) { n -> tx.read { n * 2 } }

        assertEquals(listOf(2, 4, 6), results)
        assertTrue(parallel.both({ 1 }, { 2 }) == (1 to 2))
    }
}
