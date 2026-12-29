package com.juanmaav.blueprint.infra.config

import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.trace.data.LinkData
import io.opentelemetry.sdk.trace.samplers.Sampler
import io.opentelemetry.sdk.trace.samplers.SamplingResult
import jakarta.inject.Singleton
import org.eclipse.microprofile.config.inject.ConfigProperty

/**
 * Drops the outgoing calls that belong to nothing: a `CLIENT` span with no parent, such as the
 * queries of the startup or the one the outbox relay makes every second to look for work. Each
 * would be a trace of a single span.
 *
 * Everything else follows its parent, and a new trace is sampled with the ratio `app.tracing.ratio`.
 * Quarkus uses this bean instead of the sampler of `quarkus.otel.traces.sampler`.
 */
@Singleton
class OrphanDbSpanSampler(
    @ConfigProperty(name = "app.tracing.ratio", defaultValue = "1.0") ratio: Double,
) : Sampler {
    private val delegate = Sampler.parentBased(Sampler.traceIdRatioBased(ratio))

    override fun shouldSample(
        parentContext: Context,
        traceId: String,
        name: String,
        spanKind: SpanKind,
        attributes: Attributes,
        parentLinks: List<LinkData>,
    ): SamplingResult =
        if (spanKind == SpanKind.CLIENT && !Span.fromContext(parentContext).spanContext.isValid) {
            SamplingResult.drop()
        } else {
            delegate.shouldSample(parentContext, traceId, name, spanKind, attributes, parentLinks)
        }

    override fun getDescription(): String = "OrphanDbSpanSampler{${delegate.description}}"
}
