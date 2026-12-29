package com.juanmaav.blueprint.infra.events

import com.juanmaav.blueprint.core.port.output.DomainEvent
import com.juanmaav.blueprint.core.port.output.Events
import com.juanmaav.blueprint.core.port.output.Transactions
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.Context
import io.quarkus.runtime.ShutdownEvent
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import jakarta.transaction.Status
import jakarta.transaction.TransactionSynchronizationRegistry
import java.time.Duration

/**
 * [Events] over the outbox table ([publish], delivered by [OutboxRelay]) and over
 * [AfterCommitDispatcher] ([notify]).
 *
 * On shutdown it closes admission on both paths first, so nothing new starts on either while the
 * other is waited for, and then gives the deliveries already running 5 s in total to finish.
 * `ShutdownEvent` comes after Quarkus has waited for the HTTP requests in flight, so those can
 * still publish and notify (see `ShutdownSequence`).
 */
@ApplicationScoped
class DefaultEvents(
    private val tx: Transactions,
    private val transactions: TransactionSynchronizationRegistry,
    private val registry: EventRegistry,
    private val store: OutboxStore,
    private val dispatcher: AfterCommitDispatcher,
    private val relay: OutboxRelay,
) : Events {
    override fun publish(event: DomainEvent) {
        val handlers = registry.handlersOf(event)
        check(transactions.transactionStatus != Status.STATUS_NO_TRANSACTION) {
            "publish outside a transaction: call it inside Transactions.write"
        }
        val eventName = registry.nameOf(event)
        val payload = registry.serialize(event)
        val traceparent = currentTraceparent()
        // Joins the caller's transaction, which also rejects a read-only or a doomed one.
        tx.write { store.insert(eventName, handlers.map { it.name }, payload, traceparent) }
    }

    override fun notify(event: DomainEvent) = dispatcher.dispatch(registry.nameOf(event), event, registry.handlersOf(event))

    @Suppress("UNUSED_PARAMETER")
    fun onShutdown(
        @Observes event: ShutdownEvent,
    ) {
        stop(SHUTDOWN_WAIT)
    }

    /**
     * Closes admission on the relay and on `notify`, then waits up to [timeout], shared between
     * the two, for the deliveries that are running. Returns whether all of them finished.
     */
    internal fun stop(timeout: Duration): Boolean {
        relay.closeAdmission()
        dispatcher.closeAdmission()
        val deadline = System.nanoTime() + timeout.toNanos()
        val relayIdle = relay.awaitIdle(deadline)
        val notifyIdle = dispatcher.awaitIdle(deadline)
        return relayIdle && notifyIdle
    }

    /** The caller's trace in W3C form, or null when there is none. */
    private fun currentTraceparent(): String? {
        val carrier = HashMap<String, String>()
        W3CTraceContextPropagator.getInstance().inject(Context.current(), carrier) { target, key, value -> target?.put(key, value) }
        return carrier["traceparent"]
    }

    private companion object {
        val SHUTDOWN_WAIT: Duration = Duration.ofSeconds(5)
    }
}
