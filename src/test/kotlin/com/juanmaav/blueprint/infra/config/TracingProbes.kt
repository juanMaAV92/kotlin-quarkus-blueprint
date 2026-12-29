package com.juanmaav.blueprint.infra.config

import com.juanmaav.blueprint.core.port.output.Delivery
import com.juanmaav.blueprint.core.port.output.DomainEvent
import com.juanmaav.blueprint.core.port.output.EventHandler
import com.juanmaav.blueprint.core.port.output.EventName
import com.juanmaav.blueprint.core.port.output.Events
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.infra.client.NotificationClient
import com.juanmaav.blueprint.infra.client.NotificationRequest
import com.juanmaav.platform.concurrent.Parallel
import com.juanmaav.platform.logger.StructuredLogger
import com.juanmaav.platform.saga.StepObserver
import com.juanmaav.platform.saga.saga
import io.opentelemetry.api.trace.Span
import io.smallrye.common.annotation.RunOnVirtualThread
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Singleton
import jakarta.persistence.EntityManager
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.QueryParam
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.util.concurrent.ConcurrentHashMap

@EventName("test.trace.published")
data class TracePublished(
    val fail: Boolean,
    val contact: String = "",
) : DomainEvent

@EventName("test.trace.notified")
data class TraceNotified(
    val fail: Boolean,
    val contact: String = "",
) : DomainEvent

/** Writes, from wherever it is called, one line of our logger and one of a framework logger. */
@ApplicationScoped
class TraceMarks(
    private val logger: StructuredLogger,
) {
    val framework: org.jboss.logging.Logger =
        org.jboss.logging.Logger
            .getLogger(CapturedLogs.PROBE_LOGGER)

    /** The span that was active at each place. */
    val spanIds = ConcurrentHashMap<String, String>()

    fun mark(place: String) {
        spanIds[place] = Span.current().spanContext.spanId
        logger.info("trace_probe", place)
        framework.warn(place)
    }
}

@Singleton
class TracePublishedHandler(
    private val marks: TraceMarks,
    @param:RestClient private val client: NotificationClient,
) : EventHandler<TracePublished> {
    override val name = "trace-published"
    override val event = TracePublished::class

    override fun handle(
        event: TracePublished,
        delivery: Delivery,
    ) {
        marks.mark("outbox")
        client.send(delivery.id.toString(), NotificationRequest("probe", "probe", emptyMap()))
        marks.mark("outbox_after_http")
        check(!event.fail) { "the delivery fails ${event.contact}" }
    }
}

@Singleton
class TraceNotifiedHandler(
    private val marks: TraceMarks,
) : EventHandler<TraceNotified> {
    override val name = "trace-notified"
    override val event = TraceNotified::class

    override fun handle(
        event: TraceNotified,
        delivery: Delivery,
    ) {
        marks.mark("notify")
        check(!event.fail) { "the delivery fails ${event.contact}" }
    }
}

/** Test-only endpoint that goes through every way work changes thread. */
@Path("/test/tracing")
@RunOnVirtualThread
class TracingResource(
    private val marks: TraceMarks,
    private val tx: Transactions,
    private val events: Events,
    private val entityManager: EntityManager,
    private val parallel: Parallel,
    private val observer: StepObserver,
    private val logger: StructuredLogger,
) {
    @POST
    fun run(
        @QueryParam("fail") fail: Boolean,
        @QueryParam("contact") @DefaultValue("") contact: String,
    ) {
        marks.mark("request")
        saga("trace_flow", logger, observer) {
            step("save") {
                marks.mark("step")
                tx.write {
                    marks.mark("transaction")
                    entityManager.createNativeQuery("SELECT 1 AS flow_probe").singleResult
                    events.publish(TracePublished(fail, contact))
                    events.notify(TraceNotified(fail, contact))
                }
            }
            step("fan_out") {
                parallel.both({ marks.mark("parallel") }, { })
            }
        }
        marks.mark("after_steps")
    }
}
