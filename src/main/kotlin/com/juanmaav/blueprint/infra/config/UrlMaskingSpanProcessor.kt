package com.juanmaav.blueprint.infra.config

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.trace.ReadWriteSpan
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SpanProcessor
import jakarta.enterprise.context.ApplicationScoped

/**
 * Hides the credentials and the emails in the URL of a span, incoming or outgoing, as in the log
 * lines: a query string carries whatever the client sent. The HTTP instrumentations set these attributes when the span starts.
 */
@ApplicationScoped
class UrlMaskingSpanProcessor : SpanProcessor {
    override fun onStart(
        parentContext: Context,
        span: ReadWriteSpan,
    ) {
        MASKS.forEach { (key, mask) ->
            val value = span.getAttribute(key) ?: return@forEach
            val masked = mask(value)
            if (masked != value) span.setAttribute(key, masked)
        }
    }

    override fun isStartRequired() = true

    override fun onEnd(span: ReadableSpan) = Unit

    override fun isEndRequired() = false

    private companion object {
        val MASKS =
            mapOf<AttributeKey<String>, (String) -> String>(
                AttributeKey.stringKey("url.full") to ::maskUrl,
                AttributeKey.stringKey("url.query") to ::maskQuery,
                AttributeKey.stringKey("url.path") to ::maskEncodedEmails,
            )
    }
}
