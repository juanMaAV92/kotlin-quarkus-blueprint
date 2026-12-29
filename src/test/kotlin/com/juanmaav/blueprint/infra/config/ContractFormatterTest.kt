package com.juanmaav.blueprint.infra.config

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.juanmaav.platform.logger.JsonStructuredLogger
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import io.quarkus.runtime.logging.LogCleanupFilter
import io.quarkus.runtime.logging.LoggingSetupRecorder
import org.jboss.logmanager.ExtLogRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.logging.Level
import org.jboss.logmanager.Level as JBossLevel

class ContractFormatterTest {
    private val formatter = ContractFormatter("orders", instance = "pod-1")
    private val mapper = ObjectMapper()

    private fun record(
        level: Level = Level.INFO,
        message: String = "hello",
        logger: String = "org.hibernate.orm",
        thread: String = "main",
        threadId: Long = 7,
        style: ExtLogRecord.FormatStyle = ExtLogRecord.FormatStyle.NO_FORMAT,
    ) = ExtLogRecord(level, message, style, ContractFormatterTest::class.java.name).also {
        it.loggerName = logger
        it.threadName = thread
        it.setLongThreadID(threadId)
        it.instant = Instant.parse("2026-12-29T10:11:12.345678Z")
    }

    private fun format(record: ExtLogRecord): String = formatter.format(record)

    private fun parse(record: ExtLogRecord): JsonNode {
        val line = format(record)
        assertTrue(line.endsWith("\n") && line.indexOf('\n') == line.length - 1, "one line: $line")
        return mapper.readTree(line)
    }

    @Test
    fun `a framework line carries the fields of the contract`() {
        val node = parse(record())

        assertEquals(
            mapper.readTree(
                """{"time":"2026-12-29T10:11:12.345Z","level":"info","service":"orders","step":"framework","message":"hello",
                "thread":"main","instance":"pod-1","logger":"org.hibernate.orm"}""",
            ),
            node,
        )
    }

    @Test
    fun `every level of the framework maps to one of the contract`() {
        val expected =
            mapOf(
                "warn" to listOf<Level>(Level.WARNING, JBossLevel.WARN),
                "error" to listOf<Level>(Level.SEVERE, JBossLevel.ERROR),
                "fatal" to listOf<Level>(JBossLevel.FATAL),
                "info" to listOf<Level>(Level.INFO, JBossLevel.INFO),
                "debug" to listOf<Level>(Level.FINE, JBossLevel.TRACE, JBossLevel.DEBUG, Level.FINEST),
            )

        expected.forEach { (name, levels) ->
            levels.forEach { assertEquals(name, parse(record(level = it)).path("level").asText(), it.name) }
        }
    }

    @Test
    fun `quotes and line breaks stay inside one JSON line`() {
        val message = "say \"hi\"\nthen\r\n\tleave \\"

        assertEquals(message, parse(record(message = message)).path("message").asText())
    }

    @Test
    fun `parameters of the message are applied`() {
        val record = record(message = "user %s", style = ExtLogRecord.FormatStyle.PRINTF)
        record.parameters = arrayOf<Any>("ana")

        assertEquals("user ana", parse(record).path("message").asText())
    }

    private fun <T> under(
        traceId: String,
        spanId: String,
        block: () -> T,
    ): T {
        val context = SpanContext.create(traceId, spanId, TraceFlags.getSampled(), TraceState.getDefault())
        return Span.wrap(context).makeCurrent().use { block() }
    }

    @Test
    fun `the trace of the current span goes at the root and there is no mdc`() {
        val record = record()
        record.putMdc("sampled", "true")

        val node = under("a".repeat(32), "b".repeat(16)) { parse(record) }

        assertEquals("a".repeat(32), node.path("trace_id").asText())
        assertEquals("b".repeat(16), node.path("span_id").asText())
        assertFalse(node.has("mdc"))
        assertTrue(node.properties().none { it.value.isContainerNode })
    }

    @Test
    fun `ids left in the mdc without a current span are not written`() {
        val record = record()
        record.putMdc("traceId", "a".repeat(32))
        record.putMdc("spanId", "b".repeat(16))

        val node = parse(record)

        assertFalse(node.has("trace_id") || node.has("span_id"), node.toString())
    }

    @Test
    fun `emails are masked in the message and in the exception`() {
        val record = record(level = Level.SEVERE, message = "could not mail ana@x.com")
        record.thrown = IllegalStateException("bad address bob@x.org")

        val line = format(record)

        assertFalse("ana@x.com" in line || "bob@x.org" in line, line)
        assertEquals("could not mail a***@x.com", mapper.readTree(line).path("message").asText())
        assertEquals("bad address b***@x.org", mapper.readTree(line).path("error_message").asText())
    }

    @Test
    fun `a record that cannot be formatted is written with its template, level and trace`() {
        val broken =
            listOf(
                record(Level.WARNING, "count %d of ana@x.com", style = ExtLogRecord.FormatStyle.PRINTF),
                record(Level.WARNING, "count {0,number} of ana@x.com", style = ExtLogRecord.FormatStyle.MESSAGE_FORMAT),
            )
        broken.forEach { it.parameters = arrayOf<Any>("many") }

        broken.forEach { record ->
            val node = under("a".repeat(32), "b".repeat(16)) { parse(record) }

            assertEquals(record.message.replace("ana@x.com", "a***@x.com"), node.path("message").asText())
            assertEquals("warn", node.path("level").asText())
            assertEquals("a".repeat(32), node.path("trace_id").asText())
        }
    }

    @Test
    fun `a line of the structured category is not wrapped again`() {
        val own = """{"time":"2026-12-29T10:11:12.345Z","level":"info","message":"own"}"""

        assertEquals("$own\n", format(record(message = own, logger = JsonStructuredLogger.CATEGORY)))
    }

    @Test
    fun `an error of the structured category while stopping is still JSON`() {
        val stopping = LoggingSetupRecorder.ShutdownNotifier().apply { shutdown { } }
        val record = record(level = JBossLevel.ERROR, message = """{"step":"pay"}""", logger = JsonStructuredLogger.CATEGORY)

        LogCleanupFilter(emptyList(), stopping).isLoggable(record)

        assertEquals("{\"step\":\"pay\"}\n", format(record))
    }

    @Test
    fun `an unnamed virtual thread is told apart by its id`() {
        assertEquals("virtual-42", parse(record(thread = "", threadId = 42)).path("thread").asText())
    }

    @Test
    fun `an exception adds its type, message and stack trace`() {
        val record = record(level = Level.SEVERE)
        record.thrown = IllegalStateException("broken")

        val node = parse(record)

        assertEquals("IllegalStateException", node.path("error_type").asText())
        assertEquals("broken", node.path("error_message").asText())
        assertTrue(node.path("stack_trace").asText().startsWith("java.lang.IllegalStateException: broken\n"))
    }

    @Test
    fun `a huge stack trace is cut to fit in one line of 15000 bytes`() {
        val record = record(level = Level.SEVERE)
        record.thrown =
            object : RuntimeException("boom") {
                override fun toString() = "ñ".repeat(40_000)
            }

        val line = format(record)

        assertTrue(line.trimEnd('\n').toByteArray().size <= 15_000)
        assertTrue(
            mapper
                .readTree(line)
                .path("stack_trace")
                .asText()
                .endsWith("… [truncated]"),
        )
    }
}
