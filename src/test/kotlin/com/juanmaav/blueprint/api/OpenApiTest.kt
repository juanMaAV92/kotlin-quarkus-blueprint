package com.juanmaav.blueprint.api

import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import org.hamcrest.Matchers.containsInAnyOrder
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.hasItem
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

    // They are nullable in the code, but whoever generates a client must know they are needed.
    @Test
    fun `the fields that a request needs are required`() {
        given()
            .queryParam("format", "json")
            .get("/q/openapi")
            .then()
            .statusCode(200)
            .body("components.schemas.CreateUserRequest.required", containsInAnyOrder("name", "email", "age"))
            .body("components.schemas.UpdateUserRequest.required", containsInAnyOrder("name", "email", "age"))
    }

    @Test
    fun `the fields have the names of the JSON`() {
        given()
            .queryParam("format", "json")
            .get("/q/openapi")
            .then()
            .statusCode(200)
            .body("components.schemas.UserResponse.properties.keySet()", hasItem("account_id"))
            .body("components.schemas.PageMeta.properties.keySet()", hasItem("last_page"))
    }
}
