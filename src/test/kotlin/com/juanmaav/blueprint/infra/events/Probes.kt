package com.juanmaav.blueprint.infra.events

import com.juanmaav.blueprint.core.port.output.Delivery
import com.juanmaav.blueprint.core.port.output.DomainEvent
import com.juanmaav.blueprint.core.port.output.EventHandler
import com.juanmaav.blueprint.core.port.output.EventName
import io.opentelemetry.api.trace.Span
import jakarta.annotation.PreDestroy
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.context.Initialized
import jakarta.enterprise.context.RequestScoped
import jakarta.enterprise.event.Observes
import jakarta.inject.Singleton
import jakarta.transaction.TransactionSynchronizationRegistry
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/** Test-only event with two handlers, `probe-a` and `probe-b`. [key] tells one test's events from another's. */
@EventName("test.probe")
data class ProbeEvent(
    val key: String,
    val note: String = "",
) : DomainEvent

/** Test-only event nobody handles. */
@EventName("test.orphan")
data class OrphanEvent(
    val key: String,
) : DomainEvent

/** What a probe handler saw when it was called. */
data class ProbeDelivery(
    val handler: String,
    val event: ProbeEvent,
    val delivery: Delivery,
    val traceId: String,
    val transactionStatus: Int,
    val virtualThread: Boolean,
    /** Identity of the request-scoped bean the handler got: one per request context. */
    val requestScope: UUID,
)

/** Test-only request-scoped bean: tells whether a delivery had a request context of its own, and when it ended. */
@RequestScoped
class DeliveryScoped {
    val id: UUID = UUID.randomUUID()

    @PreDestroy
    fun destroyed() {
        Probes.endedRequestScopes.add(id)
        Probes.onRequestScopeEnd?.invoke()
    }
}

/** Records every delivery to the probe handlers and runs the script a test set for that key, if any. */
object Probes {
    private val deliveries = ConcurrentLinkedQueue<ProbeDelivery>()
    private val scripts = ConcurrentHashMap<String, (ProbeDelivery) -> Unit>()

    /** Request contexts of deliveries that were terminated. */
    val endedRequestScopes: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    /** Run when a request context starts, on the thread starting it. */
    @Volatile
    var onRequestContext: (() -> Unit)? = null

    /** Run when the request context of a delivery ends, on the thread ending it. */
    @Volatile
    var onRequestScopeEnd: (() -> Unit)? = null

    fun newKey(): String = UUID.randomUUID().toString()

    /** What both handlers do with the events of [key], after the delivery is recorded. */
    fun script(
        key: String,
        body: (ProbeDelivery) -> Unit,
    ) {
        scripts[key] = body
    }

    fun of(key: String): List<ProbeDelivery> = deliveries.filter { it.event.key == key }

    fun reset() {
        deliveries.clear()
        scripts.clear()
        endedRequestScopes.clear()
        onRequestContext = null
        onRequestScopeEnd = null
    }

    fun handle(delivery: ProbeDelivery) {
        deliveries.add(delivery)
        scripts[delivery.event.key]?.invoke(delivery)
    }
}

/** Lets a test act between the start of a delivery's request context and the call to its handler. */
@ApplicationScoped
class RequestContextProbe {
    fun started(
        @Observes @Initialized(RequestScoped::class) event: Any,
    ) {
        Probes.onRequestContext?.invoke()
    }
}

abstract class ProbeHandler(
    override val name: String,
    private val transactions: TransactionSynchronizationRegistry,
    private val scoped: DeliveryScoped,
) : EventHandler<ProbeEvent> {
    override val event = ProbeEvent::class

    override fun handle(
        event: ProbeEvent,
        delivery: Delivery,
    ) {
        Probes.handle(
            ProbeDelivery(
                handler = name,
                event = event,
                delivery = delivery,
                traceId = Span.current().spanContext.traceId,
                transactionStatus = transactions.transactionStatus,
                virtualThread = Thread.currentThread().isVirtual,
                requestScope = scoped.id,
            ),
        )
    }
}

@Singleton
class ProbeHandlerA(
    transactions: TransactionSynchronizationRegistry,
    scoped: DeliveryScoped,
) : ProbeHandler("probe-a", transactions, scoped)

@Singleton
class ProbeHandlerB(
    transactions: TransactionSynchronizationRegistry,
    scoped: DeliveryScoped,
) : ProbeHandler("probe-b", transactions, scoped)
