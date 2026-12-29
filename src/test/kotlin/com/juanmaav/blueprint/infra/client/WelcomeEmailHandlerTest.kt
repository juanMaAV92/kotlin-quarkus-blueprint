package com.juanmaav.blueprint.infra.client

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.equalToJson
import com.github.tomakehurst.wiremock.client.WireMock.matching
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.juanmaav.blueprint.core.domain.UserCreated
import com.juanmaav.blueprint.core.port.output.Events
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.fakes.uniqueEmail
import com.juanmaav.blueprint.infra.events.OutboxEntity
import com.juanmaav.blueprint.infra.events.OutboxRelay
import com.juanmaav.blueprint.infra.events.OutboxRows
import com.juanmaav.blueprint.infra.events.OutboxStatus
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.Tracer
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID

@QuarkusTest
@QuarkusTestResource(WireMockNotificationResource::class, restrictToAnnotatedClass = true)
class WelcomeEmailHandlerTest {
    lateinit var wireMock: WireMockServer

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
        wireMock.resetAll()
        rows.clear()
    }

    private fun publishUserCreated(email: String): OutboxEntity {
        val id = UUID.randomUUID().toString()
        tx.write { events.publish(UserCreated(id = id, name = "Ana", email = email)) }
        return welcomeRow(id)
    }

    private fun welcomeRow(userId: String): OutboxEntity = rows.withPayload("id", userId).single { it.handler == "welcome-email" }

    @Test
    fun `sends the welcome email with the outbox row id as Idempotency-Key`() {
        wireMock.stubFor(post(urlEqualTo("/notifications")).willReturn(aResponse().withStatus(204)))
        val email = uniqueEmail()

        val row = publishUserCreated(email)
        relay.runOnce()

        wireMock.verify(
            1,
            postRequestedFor(urlEqualTo("/notifications"))
                .withHeader("Idempotency-Key", equalTo(row.id.toString()))
                .withRequestBody(equalToJson("""{"template":"welcome","recipient":"$email","data":{"name":"Ana"}}""")),
        )
        assertEquals(OutboxStatus.SENT, rows.byId(checkNotNull(row.id)).status)
    }

    @Test
    fun `the call to the notification service continues the trace of whoever published`() {
        wireMock.stubFor(post(urlEqualTo("/notifications")).willReturn(aResponse().withStatus(204)))
        val span = tracer.spanBuilder("publisher").startSpan()

        span.makeCurrent().use { publishUserCreated(uniqueEmail()) }
        span.end()
        relay.runOnce()

        wireMock.verify(
            1,
            postRequestedFor(
                urlEqualTo("/notifications"),
            ).withHeader("traceparent", matching("00-${span.spanContext.traceId}-[0-9a-f]{16}-[0-9a-f]{2}")),
        )
    }

    @Test
    fun `successive calls under different traces carry each their own traceparent`() {
        wireMock.stubFor(post(urlEqualTo("/notifications")).willReturn(aResponse().withStatus(204)))

        fun publishedUnder(span: Span?): OutboxEntity =
            if (span ==
                null
            ) {
                publishUserCreated(uniqueEmail())
            } else {
                span.makeCurrent().use { publishUserCreated(uniqueEmail()) }.also { span.end() }
            }

        // Several rounds, so the client's threads are reused after a delivery of another trace.
        val calls =
            List(4) {
                val first = tracer.spanBuilder("first").startSpan()
                val second = tracer.spanBuilder("second").startSpan()
                val rows = listOf(first to publishedUnder(first), second to publishedUnder(second), null to publishedUnder(null))
                relay.runOnce()
                rows
            }.flatten()

        val traceIds = calls.mapNotNull { it.first?.spanContext?.traceId }
        assertEquals(8, traceIds.toSet().size)
        calls.forEach { (span, row) ->
            val request =
                wireMock
                    .findAll(postRequestedFor(urlEqualTo("/notifications")).withHeader("Idempotency-Key", equalTo(row.id.toString())))
                    .single()
            val traceId = request.getHeader("traceparent").split("-")[1]
            if (span != null) {
                assertEquals(span.spanContext.traceId, traceId)
            } else {
                assertFalse(traceId in traceIds, "a delivery published with no trace got the trace of another one")
            }
        }
    }

    @Test
    fun `a 503 is not retried by the handler, and the next attempt repeats the same Idempotency-Key`() {
        wireMock.stubFor(post(urlEqualTo("/notifications")).willReturn(aResponse().withStatus(503)))
        val id = checkNotNull(publishUserCreated(uniqueEmail()).id)

        relay.runOnce()

        wireMock.verify(1, postRequestedFor(urlEqualTo("/notifications")))
        rows.byId(id).let {
            assertEquals(OutboxStatus.PENDING, it.status)
            assertEquals(1, it.attempts)
            // The status and the code, not the message.
            assertTrue(
                Regex("""HttpException code=DOWNSTREAM_ERROR status=503 at \w+\.kt:\d+""").matches(it.lastError.orEmpty()),
                it.lastError,
            )
        }

        wireMock.stubFor(post(urlEqualTo("/notifications")).willReturn(aResponse().withStatus(204)))
        rows.expire(id)
        relay.runOnce()

        wireMock.verify(2, postRequestedFor(urlEqualTo("/notifications")).withHeader("Idempotency-Key", equalTo(id.toString())))
        assertEquals(OutboxStatus.SENT, rows.byId(id).status)
    }
}
