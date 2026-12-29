package com.juanmaav.blueprint.api.controllers

import com.juanmaav.blueprint.fakes.uniqueEmail
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Test

@QuarkusTest
class UpdateUserApiTest {
    private val email = uniqueEmail("ana")

    private fun createUser(): String =
        given()
            .contentType(ContentType.JSON)
            .body("""{"name":"Ana","email":"$email","age":30}""")
            .post("/users")
            .then()
            .statusCode(201)
            .extract()
            .path("id")

    private fun put(
        id: String,
        body: String,
    ) = given()
        .contentType(ContentType.JSON)
        .body(body)
        .put("/users/$id")
        .then()

    @Test
    fun `edit without version, with current version, then with a stale version`() {
        val id = createUser()

        put(id, """{"name":"Ana María","email":"$email","age":31}""")
            .statusCode(200)
            .body("name", equalTo("Ana María"))
            .body("version", equalTo(1))

        put(id, """{"name":"Ana M.","email":"$email","age":31,"version":1}""")
            .statusCode(200)
            .body("version", equalTo(2))

        put(id, """{"name":"Otra","email":"$email","age":31,"version":1}""")
            .statusCode(409)
            .body("code", equalTo("USER_VERSION_CONFLICT"))
            .body("details.userId", equalTo(id))
            .body("details.expectedVersion", equalTo(1))
            .body("details.currentVersion", equalTo(2))

        given()
            .get("/users/$id")
            .then()
            .statusCode(200)
            .body("name", equalTo("Ana M."))
            .body("version", equalTo(2))
    }

    @Test
    fun `unknown and non-uuid ids are 404`() {
        put("00000000-0000-0000-0000-000000000000", """{"name":"X","email":"x@test.com","age":30}""")
            .statusCode(404)
            .body("code", equalTo("USER_NOT_FOUND"))
        put("abc", """{"name":"X","email":"x@test.com","age":30}""")
            .statusCode(404)
            .body("code", equalTo("USER_NOT_FOUND"))
    }

    @Test
    fun `invalid edit is 400 even with a stale version`() {
        val id = createUser()
        put(id, """{"name":"Ana","email":"$email","age":10,"version":99}""")
            .statusCode(400)
            .body("code", equalTo("VALIDATION_FAILED"))
    }

    @Test
    fun `version with a wrong type is 400`() {
        val id = createUser()
        put(id, """{"name":"Ana","email":"$email","age":30,"version":"abc"}""")
            .statusCode(400)
            .body("code", equalTo("INVALID_REQUEST_BODY"))
    }

    @Test
    fun `missing or null age is 400 invalid body, missing version is fine`() {
        val id = createUser()
        put(id, """{"name":"Ana","email":"$email"}""")
            .statusCode(400)
            .body("code", equalTo("INVALID_REQUEST_BODY"))
        put(id, """{"name":"Ana","email":"$email","age":null}""")
            .statusCode(400)
            .body("code", equalTo("INVALID_REQUEST_BODY"))
        put(id, """{"name":"Ana","email":"$email","age":31,"version":null}""")
            .statusCode(200)
            .body("version", equalTo(1))
        put(id, """{"name":"Ana","email":"$email","age":32}""")
            .statusCode(200)
            .body("version", equalTo(2))
    }
}
