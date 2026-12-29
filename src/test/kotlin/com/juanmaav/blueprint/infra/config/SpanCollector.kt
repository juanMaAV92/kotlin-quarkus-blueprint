package com.juanmaav.blueprint.infra.config

import io.opentelemetry.context.Context
import io.opentelemetry.sdk.trace.ReadWriteSpan
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SpanProcessor
import io.opentelemetry.sdk.trace.data.SpanData
import jakarta.enterprise.context.ApplicationScoped
import java.util.concurrent.ConcurrentLinkedQueue

/** Test-only in-memory exporter: every span the SDK sampled, as soon as it ends. */
@ApplicationScoped
class SpanCollector : SpanProcessor {
    private val ended = ConcurrentLinkedQueue<SpanData>()

    val spans: List<SpanData> get() = ended.toList()

    fun clear() = ended.clear()

    override fun onStart(
        parentContext: Context,
        span: ReadWriteSpan,
    ) = Unit

    override fun isStartRequired() = false

    override fun onEnd(span: ReadableSpan) {
        ended.add(span.toSpanData())
    }

    override fun isEndRequired() = true
}
