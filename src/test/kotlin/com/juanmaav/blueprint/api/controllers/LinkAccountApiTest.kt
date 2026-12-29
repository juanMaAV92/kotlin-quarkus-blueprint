package com.juanmaav.blueprint.api.controllers

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.anyUrl
import com.github.tomakehurst.wiremock.client.WireMock.delete
import com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.equalToJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.github.tomakehurst.wiremock.stubbing.Scenario
import com.juanmaav.blueprint.core.port.output.Accounts
import com.juanmaav.blueprint.fakes.uniqueEmail
import com.juanmaav.blueprint.infra.client.WireMockAccountResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import jakarta.inject.Inject
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import java.util.logging.SimpleFormatter

private fun createUser(email: String = uniqueEmail()): String =
    given()
        .contentType(ContentType.JSON)
        .body("""{"name":"Ana","email":"$email","age":30}""")
        .post("/users")
        .then()
        .statusCode(201)
        .extract()
        .path("id")

private fun link(id: String): Response = given().post("/users/$id/account")

/** Every line logged while [block] runs, with its stack trace, from our logger and the framework's. */
private fun capturingLogs(block: () -> Unit): List<String> {
    val lines = CopyOnWriteArrayList<String>()
    val handler =
        object : Handler() {
            override fun publish(record: LogRecord) {
                lines.add(SimpleFormatter().formatMessage(record) + record.thrown?.stackTraceToString().orEmpty())
            }

            override fun flush() = Unit

            override fun close() = Unit
        }
    // "structured" does not pass its lines to the root logger.
    val loggers = listOf(Logger.getLogger(""), Logger.getLogger("structured"))
    loggers.forEach { it.addHandler(handler) }
    try {
        block()
    } finally {
        loggers.forEach { it.removeHandler(handler) }
    }
    return lines
}

private fun storedAccountId(id: String): String? = given().get("/users/$id").jsonPath().getString("account_id")

@QuarkusTest
@QuarkusTestResource(WireMockAccountResource::class, restrictToAnnotatedClass = true)
class LinkAccountApiTest {
    lateinit var wireMock: WireMockServer

    @Inject
    lateinit var accounts: Accounts

    @BeforeEach
    fun reset() {
        wireMock.resetAll()
        stubCreate()
        stubDelete(204)
    }

    private fun created() = aResponse().withStatus(201).withHeader("Content-Type", "application/json")

    private fun accountFromKey() = created().withBody("""{"id":"acc-{{request.headers.Idempotency-Key}}"}""")

    private fun stubCreate() = wireMock.stubFor(post(urlEqualTo("/accounts")).willReturn(accountFromKey()))

    private fun stubCreateStatus(status: Int) = wireMock.stubFor(post(urlEqualTo("/accounts")).willReturn(aResponse().withStatus(status)))

    private fun stubDelete(status: Int) =
        wireMock.stubFor(delete(urlPathMatching("/accounts/.+")).willReturn(aResponse().withStatus(status)))

    private fun createKeys(): List<String> =
        wireMock.findAll(postRequestedFor(urlEqualTo("/accounts"))).map { it.getHeader("Idempotency-Key") }

    private fun deletedKeys(): List<String> = wireMock.findAll(deleteRequestedFor(anyUrl())).map { it.url.substringAfterLast('/') }

    /** Two attempts, all with one key, and that key deleted. */
    private fun assertRetriedThenDeleted() {
        val keys = createKeys()
        assertEquals(2, keys.size)
        assertEquals(1, keys.toSet().size)
        assertEquals(listOf(keys.first()), deletedKeys())
    }

    @Test
    fun `links the account once and returns the user`() {
        val email = uniqueEmail()
        val id = createUser(email)
        given().get("/users/$id").then().body("account_id", nullValue())

        val first = link(id)

        first
            .then()
            .statusCode(200)
            .body("id", equalTo(id))
            .body("version", equalTo(1))
        val accountId = "acc-${createKeys().single()}"
        assertEquals(accountId, first.jsonPath().getString("account_id"))
        wireMock.verify(postRequestedFor(urlEqualTo("/accounts")).withRequestBody(equalToJson("""{"email":"$email"}""")))

        link(id)
            .then()
            .statusCode(200)
            .body("account_id", equalTo(accountId))
            .body("version", equalTo(1))
        assertEquals(1, createKeys().size)
        assertEquals(emptyList<String>(), deletedKeys())
    }

    @Test
    fun `an unknown user is 404 without calling the account service`() {
        link(UUID.randomUUID().toString()).then().statusCode(404).body("code", equalTo("USER_NOT_FOUND"))

        assertEquals(emptyList<String>(), createKeys())
    }

    @Test
    fun `a 500 from the account service is retried, then 503`() {
        stubCreateStatus(500)
        val id = createUser()

        link(id).then().statusCode(503).body("code", equalTo("ACCOUNT_SERVICE_UNAVAILABLE"))

        assertRetriedThenDeleted()
        assertEquals(null, storedAccountId(id))
    }

    @Test
    fun `a slow account service is retried, then 504`() {
        wireMock.stubFor(post(urlEqualTo("/accounts")).willReturn(accountFromKey().withFixedDelay(2_000)))
        val id = createUser()

        link(id).then().statusCode(504).body("code", equalTo("ACCOUNT_SERVICE_TIMEOUT"))

        assertRetriedThenDeleted()
    }

    @Test
    fun `a rejection is 503 and is not retried`() {
        stubCreateStatus(400)
        stubDelete(404)

        link(createUser()).then().statusCode(503).body("code", equalTo("ACCOUNT_SERVICE_UNAVAILABLE"))

        assertEquals(1, createKeys().size)
        assertEquals(1, deletedKeys().size)
    }

    @Test
    fun `a response that cannot be read is 503`() {
        wireMock.stubFor(post(urlEqualTo("/accounts")).willReturn(created().withBody("not json")))

        link(createUser()).then().statusCode(503).body("code", equalTo("ACCOUNT_SERVICE_UNAVAILABLE"))

        assertEquals(1, deletedKeys().size)
    }

    @Test
    fun `an id that is null, blank or too long is 503, and the account is deleted by its key`() {
        listOf("null", "\"\"", "\"   \"", "\"${"a".repeat(65)}\"").forEach { id ->
            wireMock.resetRequests()
            wireMock.stubFor(post(urlEqualTo("/accounts")).willReturn(created().withBody("""{"id":$id}""")))
            val user = createUser()

            link(user).then().statusCode(503).body("code", equalTo("ACCOUNT_SERVICE_UNAVAILABLE"))

            assertEquals(createKeys(), deletedKeys(), "one create, not retried, and its delete for id $id")
            assertEquals(null, storedAccountId(user))
        }
    }

    @Test
    fun `an unreadable answer that echoes the email leaves it out of the logs`() {
        // Alphanumeric, so a parser that quotes the offending token quotes all of it.
        val marker = "leakprobe" + UUID.randomUUID().toString().replace("-", "")
        val id = createUser("$marker@test.com")
        val echoes =
            listOf(
                """{"id": {{jsonPath request.body '$.email'}} }""",
                """{"id":"x", "{{jsonPath request.body '$.email'}}" }""",
            )

        val lines =
            capturingLogs {
                echoes.forEach { body ->
                    wireMock.stubFor(post(urlEqualTo("/accounts")).willReturn(created().withBody(body)))
                    link(id).then().statusCode(503)
                }
            }

        assertEquals(2, lines.count { "Saga failed" in it }, "the capture must see the failures")
        assertEquals(emptyList<String>(), lines.filter { marker in it })
    }

    @Test
    fun `deleting is retried, and deleting what does not exist is not an error`() {
        val key = UUID.randomUUID()
        wireMock.stubFor(
            delete(urlPathMatching("/accounts/.+"))
                .inScenario("flaky")
                .whenScenarioStateIs(Scenario.STARTED)
                .willSetStateTo("recovered")
                .willReturn(aResponse().withStatus(503)),
        )
        wireMock.stubFor(
            delete(urlPathMatching("/accounts/.+"))
                .inScenario("flaky")
                .whenScenarioStateIs("recovered")
                .willReturn(aResponse().withStatus(404)),
        )

        accounts.deleteByKey(key)

        assertEquals(listOf(key.toString(), key.toString()), deletedKeys())
    }

    @Test
    fun `two simultaneous requests link exactly one account and delete the other`() {
        // Slow enough that both have read the user unlinked before either saves.
        wireMock.stubFor(post(urlEqualTo("/accounts")).willReturn(accountFromKey().withFixedDelay(500)))
        val id = createUser()
        val start = CountDownLatch(1)

        val responses =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val futures =
                    List(2) {
                        executor.submit<Response> {
                            check(start.await(10, TimeUnit.SECONDS)) { "never started" }
                            link(id)
                        }
                    }
                start.countDown()
                futures.map { it.get(30, TimeUnit.SECONDS) }
            }

        val keys = createKeys()
        assertEquals(2, keys.size, "the requests must overlap")
        assertEquals(2, keys.toSet().size, "each request creates under its own key")
        val linked = checkNotNull(storedAccountId(id))
        assertEquals(List(2) { 200 to linked }, responses.map { it.statusCode to it.jsonPath().getString("account_id") })
        val loser = keys.single { "acc-$it" != linked }
        assertEquals(listOf(loser), deletedKeys())
    }
}

/** No stub server here: the test configuration points the account service at a closed port. */
@QuarkusTest
class LinkAccountUnreachableTest {
    @Test
    fun `a refused connection is 503`() {
        link(createUser()).then().statusCode(503).body("code", equalTo("ACCOUNT_SERVICE_UNAVAILABLE"))
    }
}
