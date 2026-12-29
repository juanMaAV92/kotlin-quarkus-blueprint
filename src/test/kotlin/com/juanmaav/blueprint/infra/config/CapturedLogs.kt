package com.juanmaav.blueprint.infra.config

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.juanmaav.platform.logger.JsonStructuredLogger
import org.jboss.logmanager.ExtLogRecord
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * The lines the app writes while this is open, formatted by [ContractFormatter] on the thread that
 * logs them, as the console handlers do. What the probes write through [PROBE_LOGGER] is only
 * captured: those warnings are expected and stay out of the output of the tests.
 */
class CapturedLogs :
    Handler(),
    AutoCloseable {
    private val formatter = ContractFormatter("test")
    private val mapper = ObjectMapper()
    private val written = CopyOnWriteArrayList<String>()

    // The structured category does not reach the root handlers.
    private val probes = Logger.getLogger(PROBE_LOGGER)
    private val loggers = listOf(Logger.getLogger(""), Logger.getLogger(JsonStructuredLogger.CATEGORY), probes)

    init {
        probes.useParentHandlers = false
        loggers.forEach { it.addHandler(this) }
    }

    val lines: List<JsonNode> get() = written.map { mapper.readTree(it) }

    override fun publish(record: LogRecord) {
        written.add(formatter.format(record as ExtLogRecord))
    }

    override fun flush() = Unit

    override fun close() {
        loggers.forEach { it.removeHandler(this) }
        probes.useParentHandlers = true
    }

    companion object {
        const val PROBE_LOGGER = "io.quarkus.test.tracing"
    }
}
