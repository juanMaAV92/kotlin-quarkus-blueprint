package com.juanmaav.blueprint.infra.config

import com.juanmaav.blueprint.fakes.RecordingLogger
import com.juanmaav.platform.logger.StructuredLogger
import io.opentelemetry.context.Context
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class HttpLogWriterTest {
    private val release = CountDownLatch(1)
    private val written = AtomicInteger()
    private val recorded = RecordingLogger()
    private val warnings = ConcurrentLinkedQueue<Map<String, Any?>>()

    /** An output that takes no line until [release]. */
    private val stuck =
        object : StructuredLogger by recorded {
            override fun info(
                step: String,
                message: String,
                attributes: Map<String, Any?>,
            ) {
                release.await()
                written.incrementAndGet()
            }

            override fun warn(
                step: String,
                message: String,
                attributes: Map<String, Any?>,
            ) {
                release.await()
                warnings.add(attributes)
            }
        }

    private val writer = HttpLogWriter(stuck, mock<HttpLogConfig> { on { headers() }.thenReturn(emptyList()) })

    private fun write(
        times: Int,
        bodyBytes: Int = 0,
    ) = repeat(times) {
        writer.write("http.server", Context.root(), "caller", bodyBytes) { HttpExchangeLine("GET", "/", 200, 1, null, null) }
    }

    private fun await(condition: () -> Boolean) =
        assertTimeoutPreemptively(Duration.ofSeconds(10)) { while (!condition()) Thread.sleep(10) }

    @Test
    fun `with the output stuck the pending lines stop at the limit, and the dropped ones are told once`() {
        // Nobody waits, however stuck the output is.
        assertTimeoutPreemptively(Duration.ofSeconds(10)) { write(MAX_PENDING_LINES + 250) }
        assertEquals(MAX_PENDING_LINES, writer.pendingLines())

        release.countDown()
        await { writer.pendingLines() == 0 && warnings.isNotEmpty() }

        assertEquals(MAX_PENDING_LINES, written.get())
        assertEquals(mapOf("dropped" to 250L), warnings.single())
        // With room again, lines are taken as before.
        write(1)
        await { written.get() == MAX_PENDING_LINES + 1 }
    }

    @Test
    fun `a line with bodies takes the room of many`() {
        val bodyBytes = 64 * 1024
        assertTimeoutPreemptively(Duration.ofSeconds(10)) { write(MAX_PENDING_LINES, bodyBytes) }

        val kept = writer.pendingLines()
        assertTrue(kept.toLong() * bodyBytes <= MAX_PENDING_LINES.toLong() * HELD_BYTES_PER_PLACE, "$kept lines kept")

        // All the room comes back.
        release.countDown()
        await { writer.pendingLines() == 0 && written.get() == kept }
        write(1, bodyBytes)
        await { written.get() == kept + 1 }
    }

    @Test
    fun `telling that a line failed never waits for the output either`() {
        assertTimeoutPreemptively(Duration.ofSeconds(5)) { writer.lost(IllegalStateException("quotes the request")) }

        release.countDown()
        await { warnings.isNotEmpty() }
        assertEquals(mapOf("error_type" to "IllegalStateException"), warnings.single())
    }
}
