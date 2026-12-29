package com.juanmaav.blueprint.infra.events

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.juanmaav.blueprint.core.port.output.Delivery
import com.juanmaav.blueprint.core.port.output.DomainEvent
import com.juanmaav.blueprint.core.port.output.EventHandler
import com.juanmaav.blueprint.core.port.output.EventName
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.reflect.KClass

class EventRegistryTest {
    @EventName("test.named")
    private data class Named(
        val key: String,
        val amount: Int = 0,
    ) : DomainEvent

    @EventName("test.named")
    private data class SameName(
        val key: String,
    ) : DomainEvent

    private data class Unnamed(
        val key: String,
    ) : DomainEvent

    @EventName("test.unhandled")
    private data class Unhandled(
        val key: String,
    ) : DomainEvent

    private class Handler<E : DomainEvent>(
        override val name: String,
        override val event: KClass<E>,
    ) : EventHandler<E> {
        override fun handle(
            event: E,
            delivery: Delivery,
        ) = Unit
    }

    // Stricter than the application's: the registry must not depend on the global setting.
    private val strictMapper = ObjectMapper().registerKotlinModule().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    private fun registry(vararg handlers: EventHandler<*>) = EventRegistry(handlers.toList(), strictMapper)

    @Test
    fun `duplicate handler names stop the startup`() {
        val e = assertThrows<IllegalStateException> { registry(Handler("audit", Named::class), Handler("audit", Named::class)) }

        assertEquals("duplicate event handler name 'audit'", e.message)
    }

    @Test
    fun `an event class without EventName stops the startup`() {
        val e = assertThrows<IllegalStateException> { registry(Handler("audit", Unnamed::class)) }

        assertEquals("Unnamed has no @EventName", e.message)
    }

    @Test
    fun `two event classes with one name stop the startup`() {
        val e = assertThrows<IllegalStateException> { registry(Handler("a", Named::class), Handler("b", SameName::class)) }

        assertEquals("event name 'test.named' is used by both Named and SameName", e.message)
    }

    @Test
    fun `a name longer than its column stops the startup`() {
        assertThrows<IllegalStateException> { registry(Handler("h".repeat(101), Named::class)) }
    }

    @Test
    fun `publishing an event with no handler fails`() {
        val registry = registry(Handler("audit", Named::class))

        val e = assertThrows<IllegalStateException> { registry.handlersOf(Unhandled("k")) }

        assertEquals("no handler for event Unhandled", e.message)
    }

    @Test
    fun `an event goes to every handler of its class`() {
        val registry = registry(Handler("a", Named::class), Handler("b", Named::class), Handler("c", Unhandled::class))

        assertEquals(listOf("a", "b"), registry.handlersOf(Named("k")).map { it.name })
        assertEquals("test.named", registry.nameOf(Named("k")))
    }

    @Test
    fun `an unknown payload field is ignored`() {
        val registry = registry(Handler("audit", Named::class))
        val handler = registry.handler("audit", "test.named")

        val event = registry.deserialize(handler, """{"key":"k","amount":3,"added_by_a_newer_version":true}""")

        assertEquals(Named("k", 3), event)
    }

    @Test
    fun `what is serialized can be read back`() {
        val registry = registry(Handler("audit", Named::class))

        val payload = registry.serialize(Named("k", 7))

        assertEquals(Named("k", 7), registry.deserialize(registry.handler("audit", "test.named"), payload))
    }

    @Test
    fun `an unreadable payload fails without quoting it`() {
        val registry = registry(Handler("audit", Named::class))
        val handler = registry.handler("audit", "test.named")

        val e = assertThrows<IllegalStateException> { registry.deserialize(handler, """{"key":"k","amount":"s3cr3t"}""") }

        assertFalse(e.message.orEmpty().contains("s3cr3t"), e.message)
        assertEquals("the payload cannot be read as Named (InvalidFormatException at amount)", e.message)
    }

    @Test
    fun `an unknown handler, or one for another event, is rejected`() {
        val registry = registry(Handler("audit", Named::class))

        val unknown = assertThrows<IllegalStateException> { registry.handler("gone", "test.named") }
        val mismatch = assertThrows<IllegalStateException> { registry.handler("audit", "test.other") }

        assertEquals("no handler named 'gone'", unknown.message)
        assertEquals("handler 'audit' handles 'test.named', not 'test.other'", mismatch.message)
    }
}
