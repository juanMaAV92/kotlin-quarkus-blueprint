package com.juanmaav.blueprint.infra.events

import com.juanmaav.blueprint.core.port.output.Events
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.fakes.uniqueEmail
import io.opentelemetry.api.trace.Tracer
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

@QuarkusTest
class PublishTest {
    @Inject
    lateinit var events: Events

    @Inject
    lateinit var tx: Transactions

    @Inject
    lateinit var rows: OutboxRows

    @Inject
    lateinit var relay: OutboxRelay

    @Inject
    lateinit var tracer: Tracer

    @BeforeEach
    fun reset() {
        rows.clear()
        Probes.reset()
    }

    @Test
    fun `publish stores one pending row per handler`() {
        val key = Probes.newKey()

        tx.write { events.publish(ProbeEvent(key, "hello")) }

        val stored = rows.ofKey(key)
        assertEquals(listOf("probe-a", "probe-b"), stored.map { it.handler })
        stored.forEach { row ->
            assertEquals("test.probe", row.event)
            assertEquals(OutboxStatus.PENDING, row.status)
            assertEquals(0, row.attempts)
            assertNull(row.sentAt)
            assertNull(row.lastError)
            assertTrue(row.payload.contains("\"note\""), row.payload)
        }
        assertEquals(emptyList<ProbeDelivery>(), Probes.of(key), "nothing is delivered by publishing")
    }

    @Test
    fun `a rolled back transaction leaves no row`() {
        val key = Probes.newKey()

        assertThrows<IllegalStateException> {
            tx.write {
                events.publish(ProbeEvent(key))
                error("the use case fails")
            }
        }

        assertEquals(emptyList<OutboxEntity>(), rows.ofKey(key))
    }

    @Test
    fun `publish outside a transaction fails`() {
        val key = Probes.newKey()

        val e = assertThrows<IllegalStateException> { events.publish(ProbeEvent(key)) }

        assertEquals("publish outside a transaction: call it inside Transactions.write", e.message)
        assertEquals(emptyList<OutboxEntity>(), rows.ofKey(key))
    }

    @Test
    fun `publish inside a read transaction fails`() {
        val key = Probes.newKey()

        val e = assertThrows<IllegalStateException> { tx.read { events.publish(ProbeEvent(key)) } }

        assertEquals("write inside a read transaction", e.message)
        assertEquals(emptyList<OutboxEntity>(), rows.ofKey(key))
    }

    @Test
    fun `publishing an event with no handler fails`() {
        val e = assertThrows<IllegalStateException> { tx.write { events.publish(OrphanEvent("k")) } }

        assertEquals("no handler for event OrphanEvent", e.message)
        assertEquals(0L, rows.count())
    }

    @Test
    fun `the row keeps the trace of the publisher`() {
        val key = Probes.newKey()
        val span = tracer.spanBuilder("publisher").startSpan()

        span.makeCurrent().use { tx.write { events.publish(ProbeEvent(key)) } }
        span.end()

        // W3C form: version, trace id, span id, flags.
        val expected = "00-${span.spanContext.traceId}-${span.spanContext.spanId}"
        assertEquals(listOf(expected, expected), rows.ofKey(key).map { it.traceparent?.substringBeforeLast("-") })
    }

    @Test
    fun `creating a user succeeds with the notification service down`() {
        val email = uniqueEmail()

        val id =
            given()
                .contentType(ContentType.JSON)
                .body("""{"name":"Ana","email":"$email","age":30}""")
                .post("/users")
                .then()
                .statusCode(201)
                .extract()
                .path<String>("id")

        val stored = rows.withPayload("id", id)
        assertEquals(listOf("audit-user-created", "welcome-email"), stored.map { it.handler })
        assertEquals(listOf("user.created", "user.created"), stored.map { it.event })
        assertEquals(listOf(OutboxStatus.PENDING, OutboxStatus.PENDING), stored.map { it.status })

        // The notification service of the tests refuses connections: only that handler's row stays pending.
        assertEquals(2, relay.runOnce())

        val (audit, welcome) = rows.withPayload("id", id)
        assertEquals(OutboxStatus.SENT, audit.status)
        assertEquals(OutboxStatus.PENDING, welcome.status)
        assertEquals(1, welcome.attempts)
    }

    @Test
    fun `editing a user publishes its new version`() {
        val email = uniqueEmail()
        val id =
            given()
                .contentType(ContentType.JSON)
                .body("""{"name":"Ana","email":"$email","age":30}""")
                .post("/users")
                .then()
                .statusCode(201)
                .extract()
                .path<String>("id")

        given()
            .contentType(ContentType.JSON)
            .body("""{"name":"Ana María","email":"$email","age":31}""")
            .put("/users/$id")
            .then()
            .statusCode(200)

        val updated = rows.withPayload("id", id).single { it.event == "user.updated" }
        assertEquals("audit-user-updated", updated.handler)
        assertTrue(updated.payload.contains("\"version\": 1") || updated.payload.contains("\"version\":1"), updated.payload)
    }
}
