package com.juanmaav.blueprint.infra.config

import com.juanmaav.platform.exception.ErrorKind
import com.juanmaav.platform.exception.PlatformException
import com.juanmaav.platform.saga.StepObserver
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import jakarta.enterprise.context.ApplicationScoped

/**
 * One span per saga step, named after it. A business error (not found, conflict, invalid...) is an
 * expected outcome and leaves the span unmarked. A timeout, an unavailable dependency, an internal
 * error and anything unexpected mark it as error.
 */
@ApplicationScoped
class OtelStepObserver(
    private val tracer: Tracer,
) : StepObserver {
    override fun observe(
        name: String,
        block: () -> Unit,
    ) {
        val span = tracer.spanBuilder(name).startSpan()
        try {
            span.makeCurrent().use { block() }
        } catch (e: Throwable) {
            if (e !is PlatformException || e.kind in FAILURES) {
                span.recordMasked(e)
                span.setStatus(StatusCode.ERROR)
            }
            throw e
        } finally {
            span.end()
        }
    }

    private companion object {
        val FAILURES = setOf(ErrorKind.TIMEOUT, ErrorKind.UNAVAILABLE, ErrorKind.INTERNAL)
    }
}
