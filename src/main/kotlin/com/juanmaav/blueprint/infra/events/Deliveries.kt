package com.juanmaav.blueprint.infra.events

import com.juanmaav.platform.exception.HttpException
import com.juanmaav.platform.exception.PlatformException
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.StatusCode
import io.quarkus.arc.Arc

/**
 * Runs one delivery in a request context of its own, as an HTTP request has: request-scoped beans
 * a handler uses are created for that delivery and destroyed when it ends, never shared with
 * another one.
 */
internal inline fun inRequestContext(delivery: () -> Unit) {
    val context = Arc.container().requestContext()
    // Not expected on the bus's own threads; if one is active, it belongs to whoever activated it.
    if (context.isActive) return delivery()
    context.activate()
    try {
        delivery()
    } finally {
        context.terminate()
    }
}

/**
 * What `last_error` and a log line may say about a failed delivery: the exception type, the code
 * of a [PlatformException], the status of an [HttpException], the type of the root cause, and the
 * first frame of the application (`File.kt:line`) in the stack.
 *
 * Never the message, nor the stack trace text, which repeats it: a handler is free to put
 * personal data of the event there.
 */
internal fun failureAttributes(e: Throwable): Map<String, Any> {
    val rootCause = generateSequence(e) { it.cause.takeIf { cause -> cause !== it } }.take(MAX_CAUSES).last()
    val frame = e.stackTrace.firstOrNull { it.className.startsWith(APPLICATION_PACKAGE) && it.fileName != null }
    return buildMap {
        put("error_type", e.javaClass.simpleName)
        if (e is PlatformException) put("error_code", e.code)
        if (e is HttpException) put("http_status", e.httpStatus)
        if (rootCause !== e) put("root_cause_type", rootCause.javaClass.simpleName)
        if (frame != null) put("error_at", "${frame.fileName}:${frame.lineNumber}")
    }
}

/**
 * Records in the span of a delivery what [failureAttributes] allows. Not the exception itself: its
 * message, or that of its cause, may quote the stored event.
 */
internal fun Span.recordFailure(e: Throwable) {
    setStatus(StatusCode.ERROR)
    val attributes = Attributes.builder().put("exception.type", e.javaClass.name)
    failureAttributes(e).forEach { (name, value) -> attributes.put(name, value.toString()) }
    addEvent("exception", attributes.build())
}

/** [failureAttributes] as one line, cut to the size of `last_error`. */
internal fun describeFailure(e: Throwable): String {
    val attributes = failureAttributes(e)
    return listOfNotNull(
        attributes["error_type"],
        attributes["error_code"]?.let { "code=$it" },
        attributes["http_status"]?.let { "status=$it" },
        attributes["root_cause_type"]?.let { "cause=$it" },
        attributes["error_at"]?.let { "at $it" },
    ).joinToString(" ").take(OutboxStore.LAST_ERROR_MAX_LENGTH)
}

private const val MAX_CAUSES = 50

/** The root package of the application: this one is `<root>.infra.events`. */
private val APPLICATION_PACKAGE = EventRegistry::class.java.packageName.removeSuffix("infra.events")
