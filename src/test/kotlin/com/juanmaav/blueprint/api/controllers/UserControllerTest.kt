package com.juanmaav.blueprint.api.controllers

import com.juanmaav.blueprint.fakes.uniqueEmail
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.greaterThan
import org.hamcrest.Matchers.notNullValue
import org.junit.jupiter.api.Test

@QuarkusTest
class UserControllerTest {
    @Test
    fun `should create user and return response with id`() {
        val email = uniqueEmail()

        given()
            .contentType(ContentType.JSON)
            .body("""{"name":"Juan","email":"$email","age":25}""")
            .`when`()
            .post("/users")
            .then()
            .statusCode(201)
            .body("id", notNullValue())
            .body("name", equalTo("Juan"))
            .body("email", equalTo(email))
            .header("X-Trace-Id", notNullValue())
    }

    @Test
    fun `should return validation errors for invalid request`() {
        given()
            .contentType(ContentType.JSON)
            .body("""{"name":"","email":"invalid","age":15}""")
            .`when`()
            .post("/users")
            .then()
            .statusCode(400)
            .body("code", equalTo("VALIDATION_FAILED"))
            .body("messages.size()", equalTo(3))
    }

    @Test
    fun `should return 404 for unknown endpoint`() {
        given()
            .`when`()
            .get("/nonexistent")
            .then()
            .statusCode(404)
            .body("code", equalTo("NOT_FOUND"))
    }

    @Test
    fun `should get a user by id after creating it`() {
        val id =
            given()
                .contentType(ContentType.JSON)
                .body("""{"name":"Grace","email":"${uniqueEmail()}","age":40}""")
                .`when`()
                .post("/users")
                .then()
                .statusCode(201)
                .extract()
                .path<String>("id")

        given()
            .`when`()
            .get("/users/$id")
            .then()
            .statusCode(200)
            .body("id", equalTo(id))
            .body("name", equalTo("Grace"))
    }

    @Test
    fun `should return 404 for a non-uuid user id`() {
        given()
            .`when`()
            .get("/users/abc")
            .then()
            .statusCode(404)
            .body("code", equalTo("USER_NOT_FOUND"))
    }

    @Test
    fun `should return 404 when getting a missing user`() {
        given()
            .`when`()
            .get("/users/00000000-0000-0000-0000-000000000000")
            .then()
            .statusCode(404)
            .body("code", equalTo("USER_NOT_FOUND"))
    }

    @Test
    fun `should return 404 when the id is not a uuid`() {
        given()
            .`when`()
            .get("/users/does-not-exist")
            .then()
            .statusCode(404)
            .body("code", equalTo("USER_NOT_FOUND"))
    }

    @Test
    fun `created user carries version 0`() {
        given()
            .contentType(ContentType.JSON)
            .body("""{"name":"Vera","email":"${uniqueEmail()}","age":28}""")
            .`when`()
            .post("/users")
            .then()
            .statusCode(201)
            .body("version", equalTo(0))
    }

    @Test
    fun `should list users with pagination metadata`() {
        given()
            .contentType(ContentType.JSON)
            .body("""{"name":"Linus","email":"${uniqueEmail()}","age":35}""")
            .`when`()
            .post("/users")
            .then()
            .statusCode(201)

        given()
            .`when`()
            .get("/users?page=1&limit=10")
            .then()
            .statusCode(200)
            .body("data", notNullValue())
            .body("meta.page", equalTo(1))
            .body("meta.limit", equalTo(10))
            .body("meta.total", greaterThan(0))
            .body("meta.last_page", greaterThan(0))
    }
}
