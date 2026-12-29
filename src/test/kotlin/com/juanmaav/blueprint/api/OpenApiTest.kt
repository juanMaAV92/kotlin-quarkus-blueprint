package com.juanmaav.blueprint.api

import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.Test

@QuarkusTest
class OpenApiTest {
    @Test
    fun `openapi document lists the users endpoints`() {
        given()
            .get("/q/openapi")
            .then()
            .statusCode(200)
            .body(containsString("/users/{id}"))
    }
}
