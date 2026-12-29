package com.juanmaav.blueprint.infra.events

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonMappingException
import com.fasterxml.jackson.databind.ObjectMapper
import com.juanmaav.blueprint.core.port.output.DomainEvent
import com.juanmaav.blueprint.core.port.output.EventHandler
import com.juanmaav.blueprint.core.port.output.EventName
import io.quarkus.arc.All
import io.quarkus.runtime.StartupEvent
import jakarta.enterprise.event.Observes
import jakarta.inject.Singleton

/**
 * Every [EventHandler] of the application, by name and by event class, and the JSON form of the
 * events. Built at startup, which fails when two handlers share a name, an event class has no
 * [EventName], two event classes share one, or a name does not fit its column.
 *
 * Payloads are written and read with the application's `ObjectMapper`, so they follow its naming
 * and modules. Unknown properties are always ignored when reading, whatever the global setting:
 * a stored event may have been written by a newer version of the service.
 */
@Singleton
class EventRegistry(
    @All handlers: @JvmSuppressWildcards List<EventHandler<*>>,
    mapper: ObjectMapper,
) {
    private val writer = mapper.writer()
    private val reader = mapper.reader().without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
    private val byName: Map<String, EventHandler<DomainEvent>>
    private val byEvent: Map<Class<*>, List<EventHandler<DomainEvent>>>

    init {
        @Suppress("UNCHECKED_CAST")
        val all = handlers as List<EventHandler<DomainEvent>>
        val classByEventName = HashMap<String, Class<*>>()
        val names = HashSet<String>()
        all.forEach { handler ->
            val name = handler.name
            check(
                name.isNotBlank() && name.length <= NAME_MAX_LENGTH,
            ) { "event handler name '$name' must have 1 to $NAME_MAX_LENGTH characters" }
            check(names.add(name)) { "duplicate event handler name '$name'" }
            val type = handler.event.java
            val eventName = nameOf(type)
            check(eventName.isNotBlank() && eventName.length <= NAME_MAX_LENGTH) {
                "event name '$eventName' must have 1 to $NAME_MAX_LENGTH characters"
            }
            val other = classByEventName.put(eventName, type)
            check(other == null || other == type) { "event name '$eventName' is used by both ${other?.simpleName} and ${type.simpleName}" }
        }
        byName = all.associateBy { it.name }
        byEvent = all.groupBy { it.event.java }
    }

    /** The bean is created, and so validated, when the application starts and not on first use. */
    @Suppress("UNUSED_PARAMETER")
    fun onStart(
        @Observes event: StartupEvent,
    ) = Unit

    /** The [EventName] of [event]. */
    fun nameOf(event: DomainEvent): String = nameOf(event.javaClass)

    /** The handlers of [event], by its exact class. Fails when there is none. */
    fun handlersOf(event: DomainEvent): List<EventHandler<DomainEvent>> =
        checkNotNull(byEvent[event.javaClass]) { "no handler for event ${event.javaClass.simpleName}" }

    /**
     * The handler stored as [handlerName], for an event stored as [eventName]. Fails when this
     * version of the service has no such handler, or it handles another event.
     */
    fun handler(
        handlerName: String,
        eventName: String,
    ): EventHandler<DomainEvent> {
        val handler = byName[handlerName] ?: throw UnknownHandlerException("no handler named '$handlerName'")
        val handled = nameOf(handler.event.java)
        if (handled != eventName) throw EventMismatchException("handler '$handlerName' handles '$handled', not '$eventName'")
        return handler
    }

    fun serialize(event: DomainEvent): String = writer.writeValueAsString(event)

    /**
     * Reads [payload] as the event class of [handler]. On failure the message names the class, the
     * kind of error and the field, never the content.
     */
    fun deserialize(
        handler: EventHandler<DomainEvent>,
        payload: String,
    ): DomainEvent =
        try {
            reader.forType(handler.event.java).readValue(payload)
        } catch (e: JsonProcessingException) {
            val field = (e as? JsonMappingException)?.path?.joinToString(".") { it.fieldName ?: "[${it.index}]" }.orEmpty()
            val where = if (field.isEmpty()) "" else " at $field"
            throw UnreadablePayloadException(
                "the payload cannot be read as ${handler.event.java.simpleName} (${e.javaClass.simpleName}$where)",
                e,
            )
        }

    private fun nameOf(type: Class<*>): String =
        checkNotNull(type.getAnnotation(EventName::class.java)) { "${type.simpleName} has no @EventName" }.value

    private companion object {
        /** Size of the `event` and `handler` columns. */
        const val NAME_MAX_LENGTH = 100
    }
}

/**
 * Why a stored event cannot be handed to a handler. The type is what ends up in `last_error`:
 * the handler and event names are already in the row.
 */
class UnknownHandlerException(
    message: String,
) : IllegalStateException(message)

class EventMismatchException(
    message: String,
) : IllegalStateException(message)

class UnreadablePayloadException(
    message: String,
    cause: Throwable,
) : IllegalStateException(message, cause)
