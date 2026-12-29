package com.juanmaav.blueprint.infra.config

import com.juanmaav.platform.logger.JsonStructuredLogger
import io.opentelemetry.api.trace.Span
import io.quarkus.runtime.logging.LogCleanupFilter
import org.jboss.logmanager.ExtFormatter
import org.jboss.logmanager.ExtLogRecord
import org.jboss.logmanager.Level

/**
 * Writes every record of the framework with the contract of our logger. Our own lines, those of the
 * [JsonStructuredLogger.CATEGORY] category, are already written that way and are printed as they are.
 * Emails are masked (see [PersonalDataRedactor]).
 *
 * The trace is that of the span current on the thread that formats, not the MDC, which keeps the ids
 * of a span after a context without one is attached. So the handler must format on the thread that
 * logs: behind an asynchronous one (`quarkus.log.console.async`), framework lines would lose their ids.
 * The handler of the `structured` category is asynchronous: its lines are written before queueing.
 */
class ContractFormatter(
    service: String,
    instance: String = instanceName(),
) : ExtFormatter() {
    private val contract = JsonStructuredLogger(service, redactor = PersonalDataRedactor, instance = instance)

    override fun format(record: ExtLogRecord): String {
        if (record.loggerName == JsonStructuredLogger.CATEGORY) {
            // While stopping, Quarkus adds this to the errors: after the JSON, nothing could parse the line.
            return messageOf(record).removeSuffix(LogCleanupFilter.SHUTDOWN_MESSAGE) + "\n"
        }
        val span = Span.current().spanContext.takeIf { it.isValid }
        return contract.contractLine(
            level = levelOf(record.level.intValue()),
            step = "framework",
            message = maskEmails(messageOf(record)),
            loggerName = record.loggerName.orEmpty(),
            threadName = record.threadName.orEmpty(),
            threadId = record.longThreadID,
            traceId = span?.traceId,
            spanId = span?.spanId,
            error = record.thrown,
            time = record.instant,
        ) + "\n"
    }

    // Arguments that do not match the template must not cost the line: it is written as it is.
    private fun messageOf(record: ExtLogRecord): String = runCatching { formatMessage(record) }.getOrNull() ?: record.message.orEmpty()

    // By value: java.util.logging and JBoss name the same severities differently.
    private fun levelOf(value: Int): String =
        when {
            value >= Level.FATAL.intValue() -> "fatal"
            value >= Level.ERROR.intValue() -> "error"
            value >= Level.WARN.intValue() -> "warn"
            value >= Level.INFO.intValue() -> "info"
            else -> "debug"
        }
}
