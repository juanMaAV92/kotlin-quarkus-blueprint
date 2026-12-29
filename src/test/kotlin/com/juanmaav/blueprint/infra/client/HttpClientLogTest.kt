package com.juanmaav.blueprint.infra.client

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.tomakehurst.wiremock.client.WireMock
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.anyUrl
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.equalToJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.http.Fault
import com.juanmaav.blueprint.fakes.uniqueEmail
import com.juanmaav.blueprint.infra.config.CapturedLogs
import com.juanmaav.blueprint.infra.config.await
import com.juanmaav.blueprint.infra.events.OutboxRelay
import com.juanmaav.platform.concurrent.Parallel
import com.juanmaav.platform.exception.HttpException
import com.juanmaav.platform.logger.threadLabel
import io.opentelemetry.api.trace.Tracer
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import jakarta.inject.Inject
import org.eclipse.microprofile.config.ConfigProvider
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

private const val STEP = "http.client"

private fun createUser(): Pair<String, String> {
    val response =
        given().contentType(ContentType.JSON).body("""{"name":"Log","email":"${uniqueEmail()}","age":30}""").post("/users")
    response.then().statusCode(201)
    return response.path<String>("id") to response.header("X-Trace-Id")
}

/** The server of a client of the application, which [WireMockAccountResource] and the like start. */
private fun server(client: String): String = ConfigProvider.getConfig().getValue("quarkus.rest-client.$client.url", String::class.java)

private fun admin(client: String) = WireMock(URI(server(client)).port)

private fun switchesOn(vararg clients: String) = clients.associate { "app.http-log.clients.$it.enabled" to "true" }

class ClientLogProfile : QuarkusTestProfile {
    override fun getConfigOverrides() = switchesOn("account", "notification", "probe")
}

@QuarkusTest
@TestProfile(ClientLogProfile::class)
@QuarkusTestResource(WireMockAccountResource::class, restrictToAnnotatedClass = true)
@QuarkusTestResource(WireMockNotificationResource::class, restrictToAnnotatedClass = true)
class HttpClientLogTest {
    @Inject
    @field:RestClient
    lateinit var accounts: AccountClient

    @Inject
    lateinit var tracer: Tracer

    @Inject
    lateinit var parallel: Parallel

    @Inject
    lateinit var relay: OutboxRelay

    private lateinit var logs: CapturedLogs

    @BeforeEach
    fun capture() {
        logs = CapturedLogs()
    }

    @AfterEach
    fun release() = logs.close()

    /** Runs [call] inside a new span and returns its trace id. */
    private fun traced(call: () -> Unit): String {
        val span = tracer.spanBuilder("test").startSpan()
        try {
            span.makeCurrent().use { call() }
        } finally {
            span.end()
        }
        return span.spanContext.traceId
    }

    private fun lineOf(traceId: String): JsonNode = logs.await(STEP) { it.path("trace_id").asText() == traceId }.single()

    private fun assertLine(
        line: JsonNode,
        route: String,
        status: Int?,
        level: String,
    ) {
        assertEquals("POST", line.path("method").asText(), "$line")
        assertEquals(route, line.path("route").asText(), "$line")
        assertEquals("localhost", line.path("client").asText(), "$line")
        assertEquals(level, line.path("level").asText(), "$line")
        if (status == null) assertFalse(line.has("status"), "$line") else assertEquals(status, line.path("status").asInt(), "$line")
        assertTrue(line.path("duration_ms").isIntegralNumber, "$line")
        listOf("thread", "span_id").forEach { assertTrue(line.path(it).asText().isNotEmpty(), "no $it: $line") }
        assertTrue(line.properties().none { it.value.isContainerNode }, "nested: $line")
    }

    @Test
    fun `a call that gets an answer, good or bad, leaves one line`() {
        val probe = probeClient(server("account"))
        admin("account").register(post(anyUrl()).willReturn(aResponse().withStatus(200)))
        val ok = traced { probe.send("ana@x.com", mapOf("password" to "p4ss")) }
        admin("account").register(post(anyUrl()).willReturn(aResponse().withStatus(500)))
        val failed = traced { assertThrows<HttpException> { probe.send("ana@x.com", emptyMap()) } }

        val line = lineOf(ok)
        assertLine(line, "/probe/{who}", 200, "info")
        assertEquals("POST /probe/{who} 200", line.path("message").asText())
        val headers =
            line
                .path("headers")
                .asText()
                .split("; ")
                .toSet()
        assertEquals(setOf("content-type=application/json", "user-agent=Quarkus REST Client"), headers, "$line")
        assertFalse(line.has("error_type"), "$line")
        assertFalse(line.toString().contains("ana@") || line.toString().contains("p4ss"), "$line")
        assertFalse(line.has("request_body") || line.has("response_body"), "$line")
        assertLine(lineOf(failed), "/probe/{who}", 500, "error")
    }

    @Test
    fun `a call with no answer leaves a line with the type of the error`() {
        admin("account").register(post(urlEqualTo("/accounts")).willReturn(aResponse().withStatus(201).withFixedDelay(2000)))
        val timedOut = traced { assertThrows<Exception> { accounts.create("key", AccountRequest("ana@x.com")) } }
        admin("account").register(post(urlEqualTo("/accounts")).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)))
        val reset = traced { assertThrows<Exception> { accounts.create("key", AccountRequest("ana@x.com")) } }
        val refused = traced { assertThrows<Exception> { probeClient("http://localhost:1").send("a", emptyMap()) } }

        for ((trace, route) in listOf(timedOut to "/accounts", reset to "/accounts", refused to "/probe/{who}")) {
            val line = lineOf(trace)
            assertLine(line, route, null, "error")
            assertTrue(line.path("error_type").asText().isNotEmpty(), "$line")
            assertFalse(line.has("stack_trace") || line.has("error_message"), "$line")
        }
    }

    @Test
    fun `a call of a saga step is in the trace of the incoming request`() {
        admin("account").register(post(urlEqualTo("/accounts")).willReturn(aResponse().withStatus(500)))
        val (id, _) = createUser()

        val response = given().post("/users/$id/account")
        response.then().statusCode(503)
        val trace = response.header("X-Trace-Id")

        // The call that creates the account is tried twice.
        val calls = logs.await(STEP, count = 2) { it.path("trace_id").asText() == trace && it.path("method").asText() == "POST" }
        // Those of the other steps of the request, written by its own thread.
        val own = logs.lines.filter { it.path("trace_id").asText() == trace && !it.path("step").asText().startsWith("http.") }
        val thread = own.map { it.path("thread").asText() }.toSet().single()
        calls.forEach { assertEquals(thread, it.path("thread").asText(), "$it") }
        val incoming = logs.await("http.server") { it.path("trace_id").asText() == trace }.single()
        assertEquals(thread, incoming.path("thread").asText(), "$incoming")
    }

    @Test
    fun `calls from Parallel keep the trace of the caller`() {
        val probe = probeClient(server("account"))
        admin("account").register(post(anyUrl()).willReturn(aResponse().withStatus(200)))

        val threads = ConcurrentHashMap.newKeySet<String>()

        fun send(who: String) {
            threads.add(threadLabel())
            probe.send(who, emptyMap())
        }
        val trace = traced { parallel.both({ send("a") }, { send("b") }) }

        val lines = logs.await(STEP, count = 2) { it.path("trace_id").asText() == trace }
        assertEquals(2, threads.size)
        assertEquals(threads, lines.map { it.path("thread").asText() }.toSet())
    }

    @Test
    fun `a call from a publish handler keeps the trace of the request that published`() {
        admin("notification").register(post(anyUrl()).willReturn(aResponse().withStatus(204)))
        val (_, trace) = createUser()

        do {
            val delivered = relay.runOnce()
        } while (delivered > 0)

        val line = logs.await(STEP) { it.path("trace_id").asText() == trace }.single()
        assertEquals("/notifications", line.path("route").asText(), "$line")
        assertTrue(line.path("thread").asText().startsWith("outbox-"), "$line")
    }
}

/** The clients as they come: not logged. */
@QuarkusTest
@QuarkusTestResource(WireMockAccountResource::class, restrictToAnnotatedClass = true)
class HttpClientLogOffTest {
    @Inject
    @field:RestClient
    lateinit var accounts: AccountClient

    @Inject
    lateinit var tracer: Tracer

    @Test
    fun `by default a call leaves no line and still carries the trace`() {
        admin("account").register(post(urlEqualTo("/accounts")).willReturn(aResponse().withStatus(500)))
        CapturedLogs().use { logs ->
            val span = tracer.spanBuilder("test").startSpan()
            span.makeCurrent().use { assertThrows<HttpException> { accounts.create("off", AccountRequest("ana@x.com")) } }
            span.end()
            Thread.sleep(500)

            assertTrue(logs.lines.none { it.path("step").asText() == STEP }, "${logs.lines}")
            val call = postRequestedFor(urlEqualTo("/accounts")).withHeader("Idempotency-Key", equalTo("off"))
            val parent = admin("account").find(call).single().getHeader("traceparent")
            assertTrue(span.spanContext.traceId in parent, parent)
        }
    }
}

class OneClientProfile : QuarkusTestProfile {
    override fun getConfigOverrides() = switchesOn("account")
}

@QuarkusTest
@TestProfile(OneClientProfile::class)
@QuarkusTestResource(WireMockAccountResource::class, restrictToAnnotatedClass = true)
@QuarkusTestResource(WireMockNotificationResource::class, restrictToAnnotatedClass = true)
class HttpClientLogOneClientTest {
    @Inject
    @field:RestClient
    lateinit var accounts: AccountClient

    @Inject
    @field:RestClient
    lateinit var notifications: NotificationClient

    @Test
    fun `only the client that is on has lines`() {
        admin("account").register(post(anyUrl()).willReturn(aResponse().withStatus(204)))
        admin("notification").register(post(anyUrl()).willReturn(aResponse().withStatus(204)))
        CapturedLogs().use { logs ->
            notifications.send("key", NotificationRequest("probe", "probe", emptyMap()))
            accounts.create("key", AccountRequest("ana@x.com"))

            assertEquals(
                "/accounts",
                logs
                    .await(STEP)
                    .single()
                    .path("route")
                    .asText(),
            )
        }
    }
}

class OnlyClientsProfile : QuarkusTestProfile {
    override fun getConfigOverrides() = mapOf("app.http-log.enabled" to "false") + switchesOn("account")
}

@QuarkusTest
@TestProfile(OnlyClientsProfile::class)
@QuarkusTestResource(WireMockAccountResource::class, restrictToAnnotatedClass = true)
class HttpClientLogWithoutIncomingTest {
    @Test
    fun `with incoming requests off a client that is on is still logged`() {
        admin("account").register(post(anyUrl()).willReturn(aResponse().withStatus(500)))
        val (id, _) = createUser()
        CapturedLogs().use { logs ->
            given().post("/users/$id/account").then().statusCode(503)

            // Two attempts at creating the account.
            logs.await(STEP, count = 2) { it.path("method").asText() == "POST" }
            assertTrue(logs.lines.none { it.path("step").asText() == "http.server" }, "${logs.lines}")
        }
    }
}

class ClientErrorBodyProfile : QuarkusTestProfile {
    override fun getConfigOverrides() = mapOf("app.http-log.error-body" to "true") + switchesOn("account", "probe")
}

@QuarkusTest
@TestProfile(ClientErrorBodyProfile::class)
@QuarkusTestResource(WireMockAccountResource::class, restrictToAnnotatedClass = true)
class HttpClientLogBodyTest {
    private lateinit var logs: CapturedLogs

    @BeforeEach
    fun capture() {
        logs = CapturedLogs()
    }

    @AfterEach
    fun release() = logs.close()

    private fun line(): JsonNode = logs.await(STEP).single()

    @Test
    fun `both bodies of a refused call are written masked, and the answer is still readable`() {
        val answer = """{"error":"taken","email":"bob@x.com","token":"t1"}"""
        admin("account").register(
            post(anyUrl()).willReturn(aResponse().withStatus(409).withHeader("Content-Type", "application/json").withBody(answer)),
        )

        val error =
            assertThrows<ProbeFailure> {
                probeClient(server("account")).send("a", mapOf("email" to "ana@x.com", "password" to "p4ss"))
            }

        // What is logged is a copy: the call itself carries the body as it was.
        admin("account").verifyThat(
            postRequestedFor(urlEqualTo("/probe/a")).withRequestBody(equalToJson("""{"email":"ana@x.com","password":"p4ss"}""")),
        )
        // The mapper of the client read the whole answer.
        assertEquals(answer, error.message)
        val line = line()
        val mapper = ObjectMapper()
        assertEquals("""{"email":"a***@x.com","password":"***"}""", line.path("request_body").asText(), "$line")
        assertEquals(
            mapper.readTree("""{"error":"taken","email":"b***@x.com","token":"***"}"""),
            mapper.readTree(line.path("response_body").asText()),
            "$line",
        )
    }

    @Test
    fun `an answer that is not JSON is only its type and size`() {
        admin("account").register(
            post(anyUrl()).willReturn(aResponse().withStatus(502).withHeader("Content-Type", "text/html").withBody("<p>ana@x.com</p>")),
        )

        assertThrows<ProbeFailure> { probeClient(server("account")).send("a", emptyMap()) }

        assertEquals("<text/html, 16 bytes>", line().path("response_body").asText())
    }

    @Test
    fun `an accepted call has no body`() {
        admin("account").register(post(anyUrl()).willReturn(aResponse().withStatus(200)))

        probeClient(server("account")).send("a", mapOf("email" to "ana@x.com"))

        val line = line()
        assertFalse(line.has("request_body") || line.has("response_body"), "$line")
    }
}
