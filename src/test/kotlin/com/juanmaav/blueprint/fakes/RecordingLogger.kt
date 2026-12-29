package com.juanmaav.blueprint.fakes

import com.juanmaav.platform.logger.StructuredLogger
import io.opentelemetry.api.trace.Span
import java.util.concurrent.CopyOnWriteArrayList

/** Test fake of [StructuredLogger]: keeps every line instead of writing it. */
class RecordingLogger : StructuredLogger {
    data class Line(
        val level: String,
        val step: String,
        val message: String,
        val attributes: Map<String, Any?>,
        val error: Throwable? = null,
        /** The span that was active when the line was written, and whether it had not ended then. */
        val span: Span = Span.current(),
        val live: Boolean = Span.current().isRecording,
    )

    val lines: MutableList<Line> = CopyOnWriteArrayList()

    fun at(level: String): List<Line> = lines.filter { it.level == level }

    override fun fatal(
        step: String,
        message: String,
        attributes: Map<String, Any?>,
    ) {
        lines.add(Line("fatal", step, message, attributes))
    }

    override fun error(
        step: String,
        message: String,
        error: Throwable?,
        attributes: Map<String, Any?>,
    ) {
        lines.add(Line("error", step, message, attributes, error))
    }

    override fun warn(
        step: String,
        message: String,
        attributes: Map<String, Any?>,
    ) {
        lines.add(Line("warn", step, message, attributes))
    }

    override fun info(
        step: String,
        message: String,
        attributes: Map<String, Any?>,
    ) {
        lines.add(Line("info", step, message, attributes))
    }

    override fun debug(
        step: String,
        message: String,
        attributes: Map<String, Any?>,
    ) {
        lines.add(Line("debug", step, message, attributes))
    }
}
