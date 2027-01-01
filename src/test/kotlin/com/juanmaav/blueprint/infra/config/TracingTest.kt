package com.juanmaav.blueprint.infra.config

import com.fasterxml.jackson.databind.JsonNode
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.juanmaav.blueprint.api.jobs.UserStatsJob
import com.juanmaav.blueprint.core.domain.Page
import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.domain.UserNotFoundException
import com.juanmaav.blueprint.core.port.input.ListUsersPort
import com.juanmaav.blueprint.core.port.output.Events
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.fakes.uniqueEmail
import com.juanmaav.blueprint.infra.client.WireMockNotificationResource
import com.juanmaav.blueprint.infra.events.OutboxRelay
import com.juanmaav.blueprint.infra.events.OutboxRows
import com.juanmaav.platform.concurrent.Parallel
import com.juanmaav.platform.logger.StructuredLogger
import com.juanmaav.platform.saga.StepObserver
import com.juanmaav.platform.saga.saga
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.trace.data.SpanData
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

@QuarkusTest
@QuarkusTestResource(WireMockNotificationResource::class, restrictToAnnotatedClass = true)
class TracingTest {
    lateinit var wireMock: WireMockServer

    @Inject
    lateinit var collector: SpanCollector

    @Inject
    lateinit var marks: TraceMarks

    @Inject
    lateinit var events: Events

    @Inject
    lateinit var tx: Transactions

    @Inject
    lateinit var rows: OutboxRows

    @Inject
    lateinit var relay: OutboxRelay

    @Inject
    lateinit var entityManager: EntityManager

    @Inject
    lateinit var tracer: Tracer

    @Inject
    lateinit var observer: StepObserver

    @Inject
    lateinit var parallel: Parallel

    @Inject
    lateinit var job: UserStatsJob

    @Inject
    lateinit var logger: StructuredLogger

    private lateinit var logs: CapturedLogs

    @BeforeEach
    fun reset() {
        wireMock.resetAll()
        wireMock.stubFor(post(urlEqualTo("/notifications")).willReturn(aResponse().withStatus(204)))
        rows.clear()
        collector.clear()
        marks.spanIds.clear()
        logs = CapturedLogs()
    }

    @AfterEach
    fun stopCapturing() {
        logs.close()
    }

    private fun await(
        what: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "never happened: $what. Spans: ${collector.spans.map { it.name }}" }
            Thread.sleep(20)
        }
    }

    private fun span(
        name: String,
        traceId: String,
    ): SpanData {
        await("span '$name'") { collector.spans.any { it.name == name && it.traceId == traceId } }
        return collector.spans.single { it.name == name && it.traceId == traceId }
    }

    private fun childrenOf(parent: SpanData): List<SpanData> = collector.spans.filter { it.parentSpanId == parent.spanId }

    private fun sql(
        parent: SpanData,
        text: String,
    ) = childrenOf(parent).filter { child -> child.kind == SpanKind.CLIENT && child.values().any { text in it } }

    private fun SpanData.values(): List<String> =
        attributes.asMap().values.map { it.toString() } +
            events.flatMap { event ->
                event.attributes
                    .asMap()
                    .values
                    .map { it.toString() }
            } +
            listOfNotNull(status.description, name)

    private fun linesAt(place: String): List<JsonNode> =
        logs.lines.filter { it.path("message").asText() == place && it.path("step").asText() in setOf("trace_probe", "framework") }

    private fun call(fail: Boolean): String =
        given()
            .queryParam("fail", fail)
            .post("/test/tracing")
            .then()
            .statusCode(204)
            .extract()
            .header("X-Trace-Id")

    @Test
    fun `one request keeps its trace through steps, threads, events and outgoing calls`() {
        val traceId = call(fail = false)
        val notify = span("notify trace-notified", traceId)
        relay.runOnce()

        val server = span("POST /test/tracing", traceId)
        val save = span("save", traceId)
        val fanOut = span("fan_out", traceId)
        val outbox = span("outbox trace-published", traceId)
        val http = childrenOf(outbox).single { it.attributes.get(AttributeKey.stringKey("http.request.method")) == "POST" }

        assertEquals(server.spanId, save.parentSpanId)
        assertEquals(server.spanId, fanOut.parentSpanId)
        assertEquals(save.spanId, notify.parentSpanId)
        assertEquals(save.spanId, outbox.parentSpanId)
        assertEquals(SpanKind.CLIENT, http.kind)
        assertEquals(1, sql(save, "flow_probe").size, "the query of the step")
        assertTrue(sql(save, "outbox").isNotEmpty(), "the insert of the event")
        // Results share their transaction, so it is in the trace of none of them.
        assertTrue(sql(outbox, "outbox").isEmpty(), "the record of the delivery")

        val expected =
            mapOf(
                "request" to server,
                "step" to save,
                "transaction" to save,
                "parallel" to fanOut,
                "after_steps" to server,
                "notify" to notify,
                "outbox" to outbox,
                "outbox_after_http" to outbox,
            )
        expected.forEach { (place, active) ->
            assertEquals(active.spanId, marks.spanIds[place], "active span at $place")
            val lines = linesAt(place)
            assertEquals(2, lines.size, "our line and the framework's at $place")
            lines.forEach {
                assertEquals(traceId, it.path("trace_id").asText(), "trace at $place: $it")
                assertEquals(active.spanId, it.path("span_id").asText(), "span at $place: $it")
            }
        }
    }

    @Test
    fun `a delivery that fails logs its error in its own span`() {
        val traceId = call(fail = true)
        val notify = span("notify trace-notified", traceId)
        // Its last attempt, so the relay reports an error and not a retry.
        tx.write { entityManager.createNativeQuery("UPDATE outbox SET attempts = 9").executeUpdate() }
        relay.runOnce()
        val outbox = span("outbox trace-published", traceId)

        mapOf("Notification handler failed" to notify, "Event not delivered: no attempts left" to outbox).forEach { (message, active) ->
            await("the line '$message'") { logs.lines.any { it.path("message").asText() == message } }
            val line = logs.lines.single { it.path("message").asText() == message }
            assertEquals("error", line.path("level").asText())
            assertEquals(traceId, line.path("trace_id").asText(), line.toString())
            assertEquals(active.spanId, line.path("span_id").asText(), line.toString())
            assertEquals(StatusCode.ERROR, active.status.statusCode, active.name)
        }
    }

    @Test
    fun `a delivery given up without a result logs in the trace of whoever published`() {
        val caller = tracer.spanBuilder("publisher").startSpan()
        caller.makeCurrent().use { tx.write { events.publish(TracePublished(fail = false)) } }
        caller.end()
        // As left by a tenth attempt that died before recording anything.
        tx.write { entityManager.createNativeQuery("UPDATE outbox SET attempts = 10").executeUpdate() }

        relay.runOnce()

        val outbox = span("outbox trace-published", caller.spanContext.traceId)
        assertEquals(caller.spanContext.spanId, outbox.parentSpanId)
        assertEquals(StatusCode.ERROR, outbox.status.statusCode)
        val line = logs.lines.single { it.path("message").asText() == "Event not delivered: its last attempt never recorded a result" }
        assertEquals(outbox.traceId to outbox.spanId, line.path("trace_id").asText() to line.path("span_id").asText())
    }

    @Test
    fun `a notification without a caller trace starts its own`() {
        tx.write { events.notify(TraceNotified(fail = false)) }

        await("the notify span") { collector.spans.any { it.name == "notify trace-notified" } }
        val notify = collector.spans.single { it.name == "notify trace-notified" }
        assertTrue(!notify.parentSpanContext.isValid)
        linesAt("notify").also { assertEquals(2, it.size) }.forEach {
            assertEquals(notify.traceId, it.path("trace_id").asText())
            assertEquals(notify.spanId, it.path("span_id").asText())
        }
    }

    @Test
    fun `each run of the stats job has a trace of its own`() {
        val caller = tracer.spanBuilder("caller").startSpan()
        caller.makeCurrent().use {
            job.report()
            job.report()
        }
        caller.end()

        val runs = collector.spans.filter { it.name == "job user-stats" }
        assertEquals(2, runs.map { it.traceId }.toSet().size)
        assertTrue(runs.none { it.parentSpanContext.isValid })
        runs.forEach { run -> assertTrue(sql(run, "users").isNotEmpty(), "the count of the run") }
        val lines = logs.lines.filter { it.path("step").asText() == "user_stats_job" }
        assertEquals(runs.map { it.traceId to it.spanId }, lines.map { it.path("trace_id").asText() to it.path("span_id").asText() })
    }

    @Test
    fun `a failed run of the job logs its error in its span`() {
        val failing =
            object : ListUsersPort {
                override fun execute(
                    page: Int,
                    limit: Int,
                ): Page<User> = error("boom")
            }

        assertNull(UserStatsJob(failing, logger, tracer).report())

        val run = collector.spans.single { it.name == "job user-stats" }
        assertEquals(StatusCode.ERROR, run.status.statusCode)
        val line = logs.lines.single { it.path("message").asText() == "Users total not read" }
        assertEquals(run.traceId to run.spanId, line.path("trace_id").asText() to line.path("span_id").asText())
    }

    @Test
    fun `no log line nor span carries an email written in free text`() {
        val email = "synthetic.person@example.com"
        val masked = "s***@example.com"
        // In the query string of a request served, and of a call made.
        given()
            .queryParam("contact", email)
            .queryParam("password", "synthetic-secret")
            .queryParam("code", "synthetic-secret")
            .get("/users")
            .then()
            .statusCode(200)
        val caller = tracer.spanBuilder("caller").startSpan()
        caller.makeCurrent().use {
            tracer
                .spanBuilder("call")
                .setSpanKind(SpanKind.CLIENT)
                .setAttribute("url.full", "http://mail/send?to=$email&next=%2Fcb%3Ftoken%3Dsynthetic-secret")
                .setAttribute("url.query", "to=$email&access_token=synthetic-secret")
                .setAttribute("url.path", "/send/$email")
                .startSpan()
                .end()
        }
        caller.end()
        // In a message of the framework and in one of ours.
        marks.framework.warn("no mailbox for $email")
        logger.info("privacy", "writing to $email", mapOf("email" to "not-an-address", "to" to email))
        // In the exception of a step, of an outbox delivery and of a notification.
        assertThrows<IllegalStateException> { saga("privacy", logger, observer) { step("explode") { error("bad contact $email") } } }
        val traceId =
            given()
                .queryParam("fail", true)
                .queryParam("contact", email)
                .post("/test/tracing")
                .then()
                .statusCode(204)
                .extract()
                .header("X-Trace-Id")
        val notify = span("notify trace-notified", traceId)
        relay.runOnce()
        val outbox = span("outbox trace-published", traceId)
        await("the server span") { collector.spans.any { it.name == "GET /users" } }
        val served =
            collector.spans
                .single { it.name == "GET /users" }
                .attributes
                .get(AttributeKey.stringKey("url.query"))
        assertTrue(served.orEmpty().contains("s***"), "the query of the request, masked: $served")

        fun SpanData.exceptionMessage() =
            events.single { it.name == "exception" }.attributes.get(AttributeKey.stringKey("exception.message"))

        // Of a delivery, only where it failed: its message may quote the event.
        listOf(outbox, notify).forEach { delivery ->
            assertNull(delivery.exceptionMessage())
            val failure = delivery.events.single { it.name == "exception" }.attributes
            assertEquals("IllegalStateException", failure.get(AttributeKey.stringKey("error_type")))
            assertTrue(delivery.values().none { "the delivery fails" in it }, "${delivery.values()}")
        }
        assertEquals("bad contact $masked", collector.spans.single { it.name == "explode" }.exceptionMessage())
        assertEquals(
            "http://mail/send?to=$masked&next=***",
            collector.spans
                .single { it.name == "call" }
                .attributes
                .get(AttributeKey.stringKey("url.full")),
        )
        val leaks = collector.spans.filter { span -> span.values().any { "synthetic.person" in it } }.map { it.name to it.values() }
        assertTrue(leaks.isEmpty(), "email in spans: $leaks")
        val secrets = collector.spans.filter { span -> span.values().any { "synthetic-secret" in it } }.map { it.name to it.values() }
        assertTrue(secrets.isEmpty(), "credentials in spans: $secrets")

        val lines = logs.lines.map { it.toString() }
        assertTrue(lines.none { "synthetic.person" in it }, "email in logs: ${lines.filter { "synthetic.person" in it }}")
        listOf("no mailbox for $masked", "writing to $masked").forEach { message ->
            assertTrue(logs.lines.any { it.path("message").asText() == message }, message)
        }
        assertEquals(
            "***",
            logs.lines
                .single { it.path("step").asText() == "privacy" && it.has("to") }
                .path("email")
                .asText(),
        )
    }

    @Test
    fun `the email attribute of a line never carries the whole address`() {
        logger.info("privacy", "contact saved", mapOf("email" to "synthetic.person@example.com"))

        val line = logs.lines.single { it.path("step").asText() == "privacy" }
        assertEquals("s***@example.com", line.path("email").asText())
        assertTrue("synthetic.person" !in line.toString(), "address in the line: $line")
    }

    @Test
    fun `a framework line written without a span has no ids, whatever the mdc kept`() {
        val outer = tracer.spanBuilder("outer").startSpan()

        outer.makeCurrent().use {
            Context.root().makeCurrent().use { marks.framework.warn("spanless") }
        }
        outer.end()

        val line = logs.lines.single { it.path("message").asText() == "spanless" }
        assertTrue(!line.has("trace_id") && !line.has("span_id"), line.toString())
    }

    @Test
    fun `parallel tasks keep the parent of the caller`() {
        val parent = tracer.spanBuilder("fan").startSpan()

        val seen =
            parent.makeCurrent().use {
                parallel.map(listOf(1, 2, 3), concurrency = 3) { Span.current().spanContext.spanId }
            }
        parent.end()

        assertEquals(List(3) { parent.spanContext.spanId }, seen)
    }

    @Test
    fun `a query with no parent is not exported`() {
        fun query(alias: String) = tx.read { entityManager.createNativeQuery("SELECT 1 AS $alias").singleResult }

        query("orphan_probe")
        val parent = tracer.spanBuilder("caller").startSpan()
        parent.makeCurrent().use { query("child_probe") }
        parent.end()

        assertEquals(1, sql(span("caller", parent.spanContext.traceId), "child_probe").size)
        assertTrue(collector.spans.none { span -> span.values().any { "orphan_probe" in it } })
        assertTrue(collector.spans.none { it.kind == SpanKind.CLIENT && !it.parentSpanContext.isValid })
    }

    @Test
    fun `a business error does not mark the step, an unexpected one does`() {
        assertThrows<UserNotFoundException> { observer.observe("business") { throw UserNotFoundException("1") } }
        assertThrows<IllegalStateException> { observer.observe("unexpected") { error("boom") } }

        assertEquals(
            StatusCode.UNSET,
            collector.spans
                .single { it.name == "business" }
                .status.statusCode,
        )
        assertEquals(
            StatusCode.ERROR,
            collector.spans
                .single { it.name == "unexpected" }
                .status.statusCode,
        )
    }

    @Test
    fun `no span carries an email, whether the request succeeds or not`() {
        val email = uniqueEmail()
        val body = """{"name":"Ana","email":"$email","age":30}"""

        fun create(status: Int): String =
            given()
                .contentType(ContentType.JSON)
                .body(body)
                .post("/users")
                .then()
                .statusCode(status)
                .extract()
                .header("X-Trace-Id")

        val created = create(201)
        val duplicate = create(409)
        relay.runOnce()

        val delivery = span("outbox welcome-email", created)
        assertNotEquals(created, duplicate)
        val http = childrenOf(delivery).filter { it.attributes.get(AttributeKey.stringKey("http.request.method")) == "POST" }
        assertEquals(1, http.size, "the HTTP call is traced")
        assertTrue(collector.spans.any { span -> span.traceId == duplicate && span.kind == SpanKind.CLIENT }, "the SQL is traced")
        val leaks = collector.spans.filter { span -> span.values().any { email in it } }.map { it.name to it.values() }
        assertTrue(leaks.isEmpty(), "email in spans: $leaks")
    }
}
