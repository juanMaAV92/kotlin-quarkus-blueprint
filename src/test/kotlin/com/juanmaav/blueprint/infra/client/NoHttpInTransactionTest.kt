package com.juanmaav.blueprint.infra.client

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.juanmaav.blueprint.core.port.output.Transactions
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

@QuarkusTest
@QuarkusTestResource(WireMockNotificationResource::class, restrictToAnnotatedClass = true)
class NoHttpInTransactionTest {
    lateinit var wireMock: WireMockServer

    @Inject
    lateinit var tx: Transactions

    @Inject
    @RestClient
    lateinit var client: NotificationClient

    private val request = NotificationRequest(template = "welcome", recipient = "ana@test.com", data = emptyMap())

    @BeforeEach
    fun reset() {
        wireMock.resetAll()
        wireMock.stubFor(post(urlEqualTo("/notifications")).willReturn(aResponse().withStatus(204)))
    }

    @Test
    fun `a REST call inside a write transaction fails before leaving the service`() {
        val e = assertThrows<IllegalStateException> { tx.write { client.send("key-1", request) } }

        assertEquals("HTTP call inside a transaction: publish an event or move it out", e.message)
        wireMock.verify(0, postRequestedFor(urlEqualTo("/notifications")))
    }

    @Test
    fun `a REST call inside a read transaction fails too`() {
        val e = assertThrows<IllegalStateException> { tx.read { client.send("key-1", request) } }

        assertEquals("HTTP call inside a transaction: publish an event or move it out", e.message)
    }

    @Test
    fun `a REST call inside a transaction fails in a request on a virtual thread`() {
        val body =
            given()
                .get("/tx-test/http-in-write")
                .then()
                .statusCode(200)
                .extract()
                .jsonPath()

        assertEquals(true, body.getBoolean("virtual"))
        assertEquals("HTTP call inside a transaction: publish an event or move it out", body.getString("error"))
        wireMock.verify(0, postRequestedFor(urlEqualTo("/notifications")))
    }

    @Test
    fun `a REST call outside a transaction works, also right after one`() {
        tx.write { "done" }

        client.send("key-1", request)

        wireMock.verify(1, postRequestedFor(urlEqualTo("/notifications")))
    }
}
