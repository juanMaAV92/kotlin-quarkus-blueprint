package com.juanmaav.blueprint.api.filters

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.juanmaav.blueprint.fakes.uniqueEmail
import com.juanmaav.blueprint.infra.client.WireMockAccountResource
import com.juanmaav.blueprint.infra.config.CapturedLogs
import com.juanmaav.blueprint.infra.config.await
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.Socket
import java.util.UUID

private const val STEP = "http.server"

private fun create(body: String): Response = given().contentType(ContentType.JSON).body(body).post("/users")

private fun user(
    name: String = "Log",
    email: String = uniqueEmail(),
    age: Int = 30,
) = """{"name":"$name","email":"$email","age":$age}"""

@QuarkusTest
@QuarkusTestResource(WireMockAccountResource::class, restrictToAnnotatedClass = true)
class HttpServerLogTest {
    lateinit var wireMock: WireMockServer

    private lateinit var logs: CapturedLogs

    @BeforeEach
    fun capture() {
        logs = CapturedLogs()
    }

    @AfterEach
    fun release() = logs.close()

    /** The only line of the request that got [response]. */
    private fun lineOf(response: Response): JsonNode {
        val trace = response.header("X-Trace-Id")
        return logs.await(STEP) { it.path("trace_id").asText() == trace }.single()
    }

    private fun assertLine(
        line: JsonNode,
        method: String,
        route: String,
        status: Int,
        level: String = "info",
    ) {
        assertEquals(method, line.path("method").asText(), "$line")
        assertEquals(route, line.path("route").asText(), "$line")
        assertEquals(status, line.path("status").asInt(), "$line")
        assertEquals(level, line.path("level").asText(), "$line")
        assertEquals("$method $route $status", line.path("message").asText(), "$line")
        assertTrue(line.path("duration_ms").isIntegralNumber, "$line")
        listOf("thread", "trace_id", "span_id").forEach { assertTrue(line.path(it).asText().isNotEmpty(), "no $it: $line") }
        assertTrue(line.properties().none { it.value.isContainerNode }, "nested: $line")
    }

    @Test
    fun `one line per request with the route template, the query and the allowed headers`() {
        val id =
            create(user())
                .then()
                .statusCode(201)
                .extract()
                .path<String>("id")

        val response =
            given()
                .header("Authorization", "Bearer very-secret")
                .header("User-Agent", "probe/1")
                .get("/users/$id?token=abc&who=ana%40x.com")
        response.then().statusCode(200)

        val line = lineOf(response)
        assertLine(line, "GET", "/users/{id}", 200)
        assertEquals("token=***&who=a***%40x.com", line.path("query").asText(), "$line")
        assertEquals("user-agent=probe/1", line.path("headers").asText(), "$line")
        assertFalse(line.toString().contains("very-secret"), "$line")
        assertFalse(line.toString().contains(id), "the real path: $line")
    }

    @Test
    fun `a request that is not found, rejected or unmatched leaves one line`() {
        val missing = given().get("/users/${UUID.randomUUID()}")
        val invalid = create(user(age = -1))
        val unmatched = given().get("/nothing/ana@x.com")
        val wrongMethod = given().delete("/users")

        assertLine(lineOf(missing), "GET", "/users/{id}", 404)
        assertLine(lineOf(invalid), "POST", "/users", 400)
        assertLine(lineOf(unmatched), "GET", "unmatched", 404)
        assertLine(lineOf(wrongMethod), "DELETE", "unmatched", 405)
    }

    @Test
    fun `a server error is one line at error level, and an overload or a service that is down at warn`() {
        wireMock.stubFor(post(urlEqualTo("/accounts")).willReturn(aResponse().withStatus(500)))
        val id =
            create(user())
                .then()
                .statusCode(201)
                .extract()
                .path<String>("id")

        val unavailable = given().post("/users/$id/account")
        val failed = given().get("/test-errors/boom")

        assertLine(lineOf(unavailable), "POST", "/users/{id}/account", 503, level = "warn")
        assertLine(lineOf(failed), "GET", "/test-errors/boom", 500, level = "error")
    }

    @Test
    fun `a client that leaves before the answer is one line without status`() {
        wireMock.stubFor(post(urlEqualTo("/accounts")).willReturn(aResponse().withStatus(500).withFixedDelay(600)))
        val created = create(user())
        created.then().statusCode(201)
        val id = created.path<String>("id")
        wireMock.resetRequests()

        Socket("localhost", RestAssured.port).use { socket ->
            val request = "POST /users/$id/account HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\n\r\n"
            socket.getOutputStream().write(request.toByteArray())
            // It leaves once the request is being served, which is when its call arrives.
            val deadline = System.nanoTime() + 10_000_000_000
            while (wireMock.findAll(postRequestedFor(urlEqualTo("/accounts"))).isEmpty()) {
                assertTrue(System.nanoTime() < deadline, "the call never arrived")
                Thread.sleep(10)
            }
        }

        val line = logs.await(STEP) { it.path("route").asText() == "/users/{id}/account" }.single()
        assertFalse(line.has("status"), "$line")
        assertEquals("error", line.path("level").asText(), "$line")
        assertTrue(line.path("error_type").asText().isNotEmpty(), "$line")
    }

    @Test
    fun `health checks leave no line`() {
        given().get("/health/ready").then().statusCode(200)
        given().get("/health").then().statusCode(200)
        lineOf(given().get("/users"))

        assertEquals(1, logs.lines.count { it.path("step").asText() == STEP }, "${logs.lines}")
    }

    @Test
    fun `by default no body is written`() {
        val response = create(user(age = -1))
        response.then().statusCode(400)

        assertFalse(lineOf(response).has("request_body"))
    }
}

class ErrorBodyProfile : QuarkusTestProfile {
    override fun getConfigOverrides() = mapOf("app.http-log.error-body" to "true")
}

@QuarkusTest
@TestProfile(ErrorBodyProfile::class)
class HttpServerLogBodyTest {
    private lateinit var logs: CapturedLogs

    @BeforeEach
    fun capture() {
        logs = CapturedLogs()
    }

    @AfterEach
    fun release() = logs.close()

    private fun lineOf(response: Response): JsonNode {
        val trace = response.header("X-Trace-Id")
        return logs.await(STEP) { it.path("trace_id").asText() == trace }.single()
    }

    @Test
    fun `the body of a rejected request is written masked`() {
        val response = create("""{"name":"Ana","email":"ana@test.com","age":-1,"password":"p4ss"}""")
        response.then().statusCode(400)

        val body = ObjectMapper().readTree(lineOf(response).path("request_body").asText())
        assertEquals("a***@test.com", body.path("email").asText())
        assertEquals("***", body.path("password").asText())
        assertEquals("Ana", body.path("name").asText())
    }

    @Test
    fun `the body of an accepted request is not written, and the controller gets all of it`() {
        // Larger than what is copied for the log.
        val name = "n".repeat(90)
        val email = uniqueEmail()
        val padding = " ".repeat(100_000)
        val response = create("""{"name":"$name",$padding"email":"$email","age":30}""")
        response.then().statusCode(201)
        assertEquals(email, response.path<String>("email"))
        assertEquals(name, response.path<String>("name"))

        assertFalse(lineOf(response).has("request_body"))
    }

    @Test
    fun `a body that is too large or not JSON is only its type and size`() {
        val large = user(name = "n".repeat(70_000), age = -1)
        val tooLarge = create(large)
        val malformed = create("""{"password":"p4ss"""")

        assertEquals("<application/json, ${large.toByteArray().size} bytes>", bodyOf(tooLarge))
        assertEquals("<application/json, 18 bytes>", bodyOf(malformed))
    }

    private fun bodyOf(response: Response): String {
        response.then().statusCode(400)
        return lineOf(response).path("request_body").asText()
    }
}

class HttpLogDisabledProfile : QuarkusTestProfile {
    override fun getConfigOverrides() = mapOf("app.http-log.enabled" to "false")
}

@QuarkusTest
@TestProfile(HttpLogDisabledProfile::class)
class HttpLogDisabledTest {
    @Test
    fun `no line when turned off`() {
        CapturedLogs().use { logs ->
            given().get("/users").then().statusCode(200)
            Thread.sleep(500)

            assertTrue(logs.lines.none { it.path("step").asText().startsWith("http.") }, "${logs.lines}")
        }
    }
}
