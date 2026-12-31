package com.juanmaav.blueprint.api.exception

import com.juanmaav.blueprint.fakes.uniqueEmail
import com.juanmaav.platform.exception.ErrorKind
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.hamcrest.Matchers.contains
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.hasKey
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

@QuarkusTest
class ErrorMappingTest {
    @Test
    fun `malformed json is a 400 with the error envelope`() {
        given()
            .contentType(ContentType.JSON)
            .body("""{"name": "Ana", """)
            .post("/users")
            .then()
            .statusCode(400)
            .body("code", equalTo("INVALID_REQUEST_BODY"))
            .body("messages.size()", equalTo(1))
            .body("$", not(hasKey("timestamp")))
            .body("$", not(hasKey("details")))
    }

    @Test
    fun `an empty body, null or more than one document is a 400`() {
        val valid = """{"name": "Ana", "email": "${uniqueEmail()}", "age": 30}"""
        listOf("", "null", "$valid trailing", valid + valid).forEach(::invalidBody)
    }

    @Test
    fun `missing or null fields are a 400 with all that is wrong`() {
        val name = "Name is required"
        val email = "Invalid email format"
        val age = "User must be at least 18 years old"
        mapOf(
            """{"email": "ana@test.com", "age": 30}""" to listOf(name),
            """{"name": null, "email": "ana@test.com", "age": null}""" to listOf(name, age),
            "{}" to listOf(name, email, age),
        ).forEach { (body, messages) ->
            given()
                .contentType(ContentType.JSON)
                .body(body)
                .post("/users")
                .then()
                .statusCode(400)
                .body("code", equalTo("VALIDATION_FAILED"))
                .body("messages", equalTo(messages))
                .body("$", not(hasKey("details")))
        }
    }

    @Test
    fun `a page or a limit out of range is a 400 with all that is wrong`() {
        mapOf(
            "page=0" to listOf("page must be at least 1"),
            "limit=101" to listOf("limit must be at most 100"),
            "page=x&limit=0" to listOf("page must be an integer", "limit must be at least 1"),
            "page=2147483647&limit=100" to listOf("page is too large"),
        ).forEach { (query, messages) ->
            given()
                .get("/users?$query")
                .then()
                .statusCode(400)
                .body("code", equalTo("VALIDATION_FAILED"))
                .body("messages", equalTo(messages))
        }
        given()
            .get("/users?page=&limit=")
            .then()
            .statusCode(200)
            .body("meta.limit", equalTo(10))
    }

    // Jackson would convert most of these on its own.
    @Test
    fun `wrong type is a 400 with the error envelope`() {
        listOf(""""abc"""", """"30"""", "30.5", "true", "[30]", "99999999999").forEach { age ->
            invalidBody("""{"name": "Ana", "email": "ana@test.com", "age": $age}""")
        }
        listOf("5", "5.5", "true", "[]", "{}").forEach { name ->
            invalidBody("""{"name": $name, "email": "ana@test.com", "age": 30}""")
        }
    }

    private fun invalidBody(body: String) {
        given()
            .contentType(ContentType.JSON)
            .body(body)
            .post("/users")
            .then()
            .statusCode(400)
            .body("code", equalTo("INVALID_REQUEST_BODY"))
    }

    @Test
    fun `unknown route is a 404 with the error envelope`() {
        given()
            .get("/nonexistent")
            .then()
            .statusCode(404)
            .body("code", equalTo("NOT_FOUND"))
    }

    @Test
    fun `wrong method is a 405 with the error envelope`() {
        given()
            .delete("/users")
            .then()
            .statusCode(405)
            .body("code", equalTo("METHOD_NOT_ALLOWED"))
    }

    @Test
    fun `unexpected exception is a 500 without internal details`() {
        given()
            .get("/test-errors/boom")
            .then()
            .statusCode(500)
            .body("code", equalTo("INTERNAL_ERROR"))
            .body(not(containsString("secret internal detail")))
            .body(not(containsString("IllegalStateException")))
    }

    @Test
    fun `conflict kind is a 409`() {
        given()
            .get("/test-errors/conflict")
            .then()
            .statusCode(409)
            .body("code", equalTo("SOMETHING_CONFLICT"))
    }

    // Fails as soon as a kind is added to the library and not listed here.
    @Test
    fun `every error kind has its status over HTTP`() {
        val expected =
            mapOf(
                ErrorKind.VALIDATION to 400,
                ErrorKind.UNAUTHORIZED to 401,
                ErrorKind.FORBIDDEN to 403,
                ErrorKind.NOT_FOUND to 404,
                ErrorKind.CONFLICT to 409,
                ErrorKind.INTERNAL to 500,
                ErrorKind.UNAVAILABLE to 503,
                ErrorKind.TIMEOUT to 504,
            )
        assertEquals(ErrorKind.entries.toSet(), expected.keys)

        expected.forEach { (kind, status) ->
            given()
                .get("/test-errors/kind/$kind")
                .then()
                .statusCode(status)
                .body("code", equalTo("SOME_$kind"))
        }
    }

    @Test
    fun `unauthorized is a 401 with the standard body`() {
        assertStandardBody("unauthorized", 401, "UNAUTHORIZED", "Authentication required")
    }

    @Test
    fun `forbidden is a 403 with the standard body`() {
        assertStandardBody("forbidden", 403, "FORBIDDEN", "Insufficient permissions")
    }

    private fun assertStandardBody(
        path: String,
        status: Int,
        code: String,
        message: String,
    ) {
        given()
            .get("/test-errors/$path")
            .then()
            .statusCode(status)
            .body("$", not(hasKey("details")))
            .body("code", equalTo(code))
            .body("messages", contains(message))
            .body("$", not(hasKey("timestamp")))
    }
}
