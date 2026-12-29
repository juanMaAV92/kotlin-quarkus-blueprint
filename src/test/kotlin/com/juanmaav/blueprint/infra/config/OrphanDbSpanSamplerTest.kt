package com.juanmaav.blueprint.infra.config

import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.trace.samplers.SamplingDecision
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class OrphanDbSpanSamplerTest {
    private val traceId = "a".repeat(32)

    private fun parent(flags: TraceFlags) =
        Context.root().with(Span.wrap(SpanContext.createFromRemoteParent(traceId, "b".repeat(16), flags, TraceState.getDefault())))

    private fun decide(
        ratio: Double,
        parent: Context,
        kind: SpanKind,
    ) = OrphanDbSpanSampler(ratio).shouldSample(parent, traceId, "span", kind, Attributes.empty(), emptyList()).decision

    @Test
    fun `only a client span with no parent is dropped whatever the ratio`() {
        assertEquals(SamplingDecision.DROP, decide(1.0, Context.root(), SpanKind.CLIENT))
        listOf(SpanKind.SERVER, SpanKind.CONSUMER, SpanKind.INTERNAL, SpanKind.PRODUCER).forEach {
            assertEquals(SamplingDecision.RECORD_AND_SAMPLE, decide(1.0, Context.root(), it), it.name)
        }
    }

    @Test
    fun `a new trace follows the ratio and a child follows its parent`() {
        assertEquals(SamplingDecision.DROP, decide(0.0, Context.root(), SpanKind.SERVER))
        assertEquals(SamplingDecision.RECORD_AND_SAMPLE, decide(0.0, parent(TraceFlags.getSampled()), SpanKind.CLIENT))
        assertEquals(SamplingDecision.DROP, decide(1.0, parent(TraceFlags.getDefault()), SpanKind.CLIENT))
    }
}
