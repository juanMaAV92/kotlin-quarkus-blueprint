package com.juanmaav.blueprint.api.controllers

import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.core.port.output.UserRepository
import com.juanmaav.blueprint.fakes.uniqueEmail
import com.juanmaav.blueprint.infra.persistence.UserJpaRepository
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import jakarta.inject.Inject
import org.hamcrest.Matchers.equalTo
import org.hibernate.exception.ConstraintViolationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@QuarkusTest
class EmailUniquenessTest {
    @Inject
    lateinit var repository: UserRepository

    @Inject
    lateinit var jpa: UserJpaRepository

    @Inject
    lateinit var tx: Transactions

    private fun body(
        email: String,
        name: String = "Ana",
    ) = """{"name":"$name","email":"$email","age":30}"""

    private fun post(email: String): Response = given().contentType(ContentType.JSON).body(body(email)).post("/users")

    private fun create(email: String): String =
        post(email)
            .then()
            .statusCode(201)
            .extract()
            .path("id")

    private fun put(
        id: String,
        email: String,
        name: String = "Ana",
    ) = given()
        .contentType(ContentType.JSON)
        .body(body(email, name))
        .put("/users/$id")
        .then()

    private fun rowsWith(email: String): Long = tx.read { jpa.count("lower(trim(email))", email) }

    @Test
    fun `creating with a taken email is a 409`() {
        val email = uniqueEmail()
        create(email)

        post(email).then().statusCode(409).body("code", equalTo("USER_EMAIL_TAKEN"))

        assertEquals(1L, rowsWith(email))
    }

    @Test
    fun `case and surrounding spaces do not make another email, and it is stored normalized`() {
        val email = uniqueEmail("ana")

        post("  ${email.uppercase()} ")
            .then()
            .statusCode(201)
            .body("email", equalTo(email))
        post(" $email ").then().statusCode(409).body("code", equalTo("USER_EMAIL_TAKEN"))

        assertEquals(1L, tx.read { jpa.count("email", email) })
    }

    @Test
    fun `editing to someone else's email is a 409 and changes nothing`() {
        val taken = uniqueEmail()
        val own = uniqueEmail()
        create(taken)
        val id = create(own)

        put(id, " ${taken.uppercase()} ", name = "Otra").statusCode(409).body("code", equalTo("USER_EMAIL_TAKEN"))

        given()
            .get("/users/$id")
            .then()
            .body("email", equalTo(own))
            .body("name", equalTo("Ana"))
            .body("version", equalTo(0))
    }

    @Test
    fun `editing keeps working with the user's own email, also when only its case changes`() {
        val email = uniqueEmail()
        val id = create(email)

        put(id, email, name = "Ana María").statusCode(200).body("email", equalTo(email))
        put(id, " ${email.uppercase()} ", name = "Ana M.").statusCode(200).body("email", equalTo(email))
    }

    @Test
    fun `editing to a new email stores it normalized`() {
        val id = create(uniqueEmail())
        val next = uniqueEmail("next")

        put(id, "  ${next.uppercase()} ").statusCode(200).body("email", equalTo(next))

        given().get("/users/$id").then().body("email", equalTo(next))
    }

    @Test
    fun `of ten simultaneous creations with one email, one wins and nine are 409`() {
        val email = uniqueEmail("race")
        val ready = CountDownLatch(REQUESTS)
        val start = CountDownLatch(1)

        val responses =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val futures =
                    List(REQUESTS) {
                        executor.submit<Response> {
                            ready.countDown()
                            check(start.await(10, TimeUnit.SECONDS)) { "never started" }
                            post(email)
                        }
                    }
                assertTrue(ready.await(10, TimeUnit.SECONDS))
                start.countDown()
                futures.map { it.get(30, TimeUnit.SECONDS) }
            }

        val outcomes = responses.map { it.statusCode to it.jsonPath().getString("code") }
        assertEquals(1, outcomes.count { it.first == 201 }, "$outcomes")
        assertEquals(REQUESTS - 1, outcomes.count { it == 409 to "USER_EMAIL_TAKEN" }, "$outcomes")
        assertEquals(1L, rowsWith(email))
    }

    @Test
    fun `another constraint violation is not reported as a taken email`() {
        val user = User.create("Ana", uniqueEmail(), 30)
        tx.write { repository.insert(user) }

        val e =
            assertThrows<ConstraintViolationException> {
                tx.write { repository.insert(user.copy(email = uniqueEmail())) }
            }

        assertEquals("users_pkey", e.constraintName)
    }

    @Test
    fun `the database rejects an email that is not normalized`() {
        val email = uniqueEmail()

        listOf(email.uppercase(), " $email", "$email ").forEach { notNormalized ->
            val e =
                assertThrows<ConstraintViolationException> {
                    tx.write { repository.insert(User.create("Ana", email, 30).copy(email = notNormalized)) }
                }

            assertEquals("ck_users_email_normalized", e.constraintName)
        }
        assertEquals(0L, rowsWith(email))
    }

    @Test
    fun `editing a user keeps its account id`() {
        val user = User.create("Ana", uniqueEmail(), 30).copy(accountId = "account-1")
        tx.write { repository.insert(user) }

        put(user.id, user.email, name = "Ana María").statusCode(200)

        val stored = checkNotNull(tx.read { repository.findById(user.id) })
        assertEquals("Ana María", stored.name)
        assertEquals("account-1", stored.accountId)
    }

    private companion object {
        const val REQUESTS = 10
    }
}
