package com.juanmaav.blueprint.api.controllers

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.anyUrl
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.core.port.output.UserRepository
import com.juanmaav.blueprint.fakes.uniqueEmail
import com.juanmaav.blueprint.infra.client.AccountClient
import com.juanmaav.blueprint.infra.client.NotificationClient
import com.juanmaav.blueprint.infra.client.RequestGate
import com.juanmaav.blueprint.infra.client.RestAccounts
import com.juanmaav.blueprint.infra.client.RestNotificationPreferences
import com.juanmaav.blueprint.infra.client.WireMockProfileResource
import com.juanmaav.platform.logger.StructuredLogger
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import jakarta.inject.Inject
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.hasKey
import org.hamcrest.Matchers.not
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private const val ACCOUNTS = "/accounts/.+"
private const val PREFERENCES = "/notifications/preferences/.+"

@QuarkusTest
@QuarkusTestResource(WireMockProfileResource::class, restrictToAnnotatedClass = true)
class UserProfileApiTest {
    lateinit var wireMock: WireMockServer

    @Inject
    lateinit var tx: Transactions

    @Inject
    lateinit var users: UserRepository

    @Inject
    @RestClient
    lateinit var accountClient: AccountClient

    @Inject
    @RestClient
    lateinit var notificationClient: NotificationClient

    @Inject
    lateinit var logger: StructuredLogger

    @BeforeEach
    fun reset() {
        RequestGate.reset()
        wireMock.resetAll()
        stub(ACCOUNTS, json("""{"id":"acc-1","status":"active"}"""))
        stub(PREFERENCES, json("""{"email":true,"push":false}"""))
    }

    private fun json(body: String) = aResponse().withHeader("Content-Type", "application/json").withBody(body)

    private fun status(code: Int) = aResponse().withStatus(code)

    private fun stub(
        path: String,
        response: ResponseDefinitionBuilder,
    ) = wireMock.stubFor(get(urlPathMatching(path)).willReturn(response))

    private fun calls(path: String) = wireMock.findAll(getRequestedFor(urlPathMatching(path)))

    private fun createUser(account: String? = "acc-1"): String {
        val id =
            given()
                .contentType(ContentType.JSON)
                .body("""{"name":"Ana","email":"${uniqueEmail()}","age":30}""")
                .post("/users")
                .then()
                .statusCode(201)
                .extract()
                .path<String>("id")
        if (account != null) tx.write { users.linkAccount(id, account) }
        return id
    }

    private fun profile(id: String) = given().get("/users/$id/profile")

    @Test
    fun `returns the user, the account and the preferences`() {
        val id = createUser()

        profile(id)
            .then()
            .statusCode(200)
            .body("user.id", equalTo(id))
            .body("user.name", equalTo("Ana"))
            .body("account.id", equalTo("acc-1"))
            .body("account.status", equalTo("active"))
            .body("preferences.email", equalTo(true))
            .body("preferences.push", equalTo(false))

        wireMock.verify(getRequestedFor(urlEqualTo("/accounts/acc-1")))
        wireMock.verify(getRequestedFor(urlEqualTo("/notifications/preferences/$id")))
    }

    @Test
    fun `a user without account has a null account and the account service is not called`() {
        profile(createUser(account = null))
            .then()
            .statusCode(200)
            .body("account", nullValue())
            .body("preferences.email", equalTo(true))

        assertEquals(0, calls(ACCOUNTS).size)
    }

    @Test
    fun `an unknown user is 404 without calling anyone`() {
        profile(UUID.randomUUID().toString()).then().statusCode(404).body("code", equalTo("USER_NOT_FOUND"))

        wireMock.verify(0, anyRequestedFor(anyUrl()))
    }

    @Test
    fun `both requests carry the trace of the response`() {
        val traceId =
            profile(createUser())
                .then()
                .statusCode(200)
                .extract()
                .header("X-Trace-Id")

        val sent = (calls(ACCOUNTS) + calls(PREFERENCES)).map { it.getHeader("traceparent").split('-')[1] }
        assertEquals(listOf(traceId, traceId), sent)
    }

    @Test
    fun `a failing account service is retried, then 503`() {
        stub(ACCOUNTS, status(500))

        profile(createUser())
            .then()
            .statusCode(503)
            .body("code", equalTo("ACCOUNT_SERVICE_UNAVAILABLE"))
            // What the other service did is for our log, not for our caller.
            .body("$", not(hasKey("details")))

        assertEquals(2, calls(ACCOUNTS).size)
    }

    @Test
    fun `an account the service does not know is 503, not 404`() {
        stub(ACCOUNTS, status(404))

        profile(createUser()).then().statusCode(503).body("code", equalTo("ACCOUNT_SERVICE_UNAVAILABLE"))
    }

    @Test
    fun `an account without status is 503`() {
        stub(ACCOUNTS, json("""{"id":"acc-1"}"""))

        profile(createUser()).then().statusCode(503).body("code", equalTo("ACCOUNT_SERVICE_UNAVAILABLE"))
    }

    @Test
    fun `a failing notification service is retried, then 503`() {
        stub(PREFERENCES, status(500))

        profile(createUser()).then().statusCode(503).body("code", equalTo("NOTIFICATION_SERVICE_UNAVAILABLE"))

        assertEquals(2, calls(PREFERENCES).size)
    }

    @Test
    fun `preferences with a missing value are 503`() {
        stub(PREFERENCES, json("""{"email":true}"""))

        profile(createUser()).then().statusCode(503).body("code", equalTo("NOTIFICATION_SERVICE_UNAVAILABLE"))
    }

    /** How the next call to an adapter ends: with what it threw, or null if it completed. */
    private class Outcome {
        private val thrown = CompletableFuture<Optional<Throwable>>()

        fun <T> record(call: () -> T): T =
            try {
                call().also { thrown.complete(Optional.empty()) }
            } catch (e: Throwable) {
                thrown.complete(Optional.of(e))
                throw e
            }

        // A call that is not cancelled ends by itself at the read timeout, well within this.
        fun await(): Throwable? = thrown.get(20, TimeUnit.SECONDS).orElse(null)
    }

    private fun observeAccounts(): Outcome {
        val outcome = Outcome()
        val observed =
            object : RestAccounts(accountClient, logger) {
                override fun find(id: String) = outcome.record { super.find(id) }
            }
        QuarkusMock.installMockForType(observed, RestAccounts::class.java)
        return outcome
    }

    private fun observePreferences(): Outcome {
        val outcome = Outcome()
        val observed =
            object : RestNotificationPreferences(notificationClient, logger) {
                override fun of(userId: String) = outcome.record { super.of(userId) }
            }
        QuarkusMock.installMockForType(observed, RestNotificationPreferences::class.java)
        return outcome
    }

    private fun ResponseDefinitionBuilder.gated(role: String) =
        withTransformers(RequestGate.name).also { builder ->
            RequestGate.parameters(role).forEach { (key, value) -> builder.withTransformerParameter(key, value) }
        }

    /** The held call gets no answer while the request runs, so only an interruption ends it in time. */
    private fun assertCancelled(
        sibling: Outcome,
        code: String,
    ) {
        try {
            profile(createUser()).then().statusCode(503).body("code", equalTo(code))

            val thrown = sibling.await()
            assertTrue(thrown is InterruptedException, "the other call was not interrupted: $thrown")
            assertEquals(1, RequestGate.heldRequests)
        } finally {
            RequestGate.open()
        }
    }

    @Test
    fun `when preferences are rejected the account call is interrupted, not retried`() {
        val account = observeAccounts()
        stub(ACCOUNTS, json("""{"id":"acc-1","status":"active"}""").gated(RequestGate.HELD))
        stub(PREFERENCES, status(400).gated(RequestGate.AFTER_HELD))

        assertCancelled(account, "NOTIFICATION_SERVICE_UNAVAILABLE")
    }

    @Test
    fun `when the account is rejected the preferences call is interrupted, not retried`() {
        val preferences = observePreferences()
        stub(ACCOUNTS, status(400).gated(RequestGate.AFTER_HELD))
        stub(PREFERENCES, json("""{"email":true,"push":false}""").gated(RequestGate.HELD))

        assertCancelled(preferences, "ACCOUNT_SERVICE_UNAVAILABLE")
    }
}

/** No stub server here: the test configuration points both services at a closed port. */
@QuarkusTest
class UserProfileUnreachableTest {
    @Test
    fun `a refused connection is 503`() {
        val id =
            given()
                .contentType(ContentType.JSON)
                .body("""{"name":"Ana","email":"${uniqueEmail()}","age":30}""")
                .post("/users")
                .then()
                .statusCode(201)
                .extract()
                .path<String>("id")

        given()
            .get("/users/$id/profile")
            .then()
            .statusCode(503)
            .body("code", equalTo("NOTIFICATION_SERVICE_UNAVAILABLE"))
    }
}
