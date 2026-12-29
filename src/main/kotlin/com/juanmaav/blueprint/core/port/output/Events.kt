package com.juanmaav.blueprint.core.port.output

import java.util.UUID
import kotlin.reflect.KClass

/** Something that happened in the domain and that other parts of the service react to. */
interface DomainEvent

/**
 * The stable name an event is stored under. It does not depend on the class, so the class can be
 * renamed or moved while events of it are still waiting to be delivered.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class EventName(
    val value: String,
)

/**
 * The event bus. Every [EventHandler] of the event's class gets it, never on the caller's thread.
 * An event class nobody handles is a programming error: both functions fail with
 * [IllegalStateException].
 *
 * | | Guarantee | Use it for |
 * |---|---|---|
 * | [publish] | Stored with the transaction, delivered **at least once**, retried | Audit, emails, starting something |
 * | [notify] | In memory, after the commit. **May be lost**, never retried | Refreshing a screen, clearing a cache |
 *
 * If the transaction rolls back, neither is delivered.
 */
interface Events {
    /**
     * Durable: the event is saved in the caller's transaction, one copy per handler, and each
     * handler gets it about a second after the commit. A handler that fails is retried on its own.
     * Must be called inside `Transactions.write`; anywhere else it fails with [IllegalStateException].
     */
    fun publish(event: DomainEvent)

    /**
     * In memory: handlers run once the outermost transaction commits, or right away when there is
     * none. The event is lost if the service stops first, if a handler fails, or if too many
     * deliveries are already running.
     */
    fun notify(event: DomainEvent)
}

/**
 * One call to a handler. For a published event, [id] is the same on every attempt of that event
 * for that handler: send it as the idempotency key to whoever must not act twice. [attempt]
 * starts at 1.
 */
data class Delivery(
    val id: UUID,
    val attempt: Int,
)

/**
 * Reacts to the events of one class. Implementations are beans, found at startup.
 *
 * [handle] runs on a virtual thread with no transaction active and a request context of its own:
 * it may call other services, and open its own transaction with [Transactions]. For a published
 * event, throwing means "try again later": do not retry inside, and expect the same event more
 * than once. Give every remote call a timeout well under a minute: past that, the event is handed
 * to the handler again while the first call is still running.
 *
 * What a failure leaves in the logs and in the outbox is the exception type, never its message.
 */
interface EventHandler<E : DomainEvent> {
    /**
     * Stable and unique: it identifies this handler's copy of each stored event. Renaming it
     * orphans the copies still waiting under the old name.
     */
    val name: String

    val event: KClass<E>

    fun handle(
        event: E,
        delivery: Delivery,
    )
}
