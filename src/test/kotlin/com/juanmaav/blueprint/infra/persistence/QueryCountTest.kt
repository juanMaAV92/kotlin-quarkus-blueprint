package com.juanmaav.blueprint.infra.persistence

import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.core.port.output.UserRepository
import com.juanmaav.blueprint.fakes.uniqueEmail
import com.juanmaav.blueprint.infra.config.SpanCollector
import io.opentelemetry.api.common.AttributeKey
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** A query per row (an N+1) makes no test fail by itself: only counting the statements does. */
@QuarkusTest
class QueryCountTest {
    @Inject
    lateinit var repository: UserRepository

    @Inject
    lateinit var tx: Transactions

    @Inject
    lateinit var collector: SpanCollector

    /** The SQL sent while serving a page of [limit] users, from the spans of that request's trace. */
    private fun statementsListing(limit: Int): List<String> {
        collector.clear()
        val response =
            given()
                .queryParam("limit", limit)
                .get("/users")
                .then()
                .statusCode(200)
                .extract()
        assertEquals(limit, response.jsonPath().getList<Any>("users").size)
        val traceId = response.header("X-Trace-Id")
        return collector.spans
            .filter { it.traceId == traceId }
            // Only a JDBC span has a query: a call to another service is a CLIENT span too.
            .mapNotNull { span ->
                span.attributes.get(AttributeKey.stringKey("db.query.text"))
                    ?: span.attributes.get(AttributeKey.stringKey("db.statement"))
            }
    }

    @Test
    fun `listing users runs exactly two statements`() {
        // The database is shared with other tests, so the sizes are of the page, not of the table.
        tx.write { repeat(50) { repository.insert(User.create("Ada", uniqueEmail("count"), 30)) } }

        listOf(1, 50).forEach { limit ->
            val statements = statementsListing(limit)

            val (counts, data) = statements.partition { "count(" in it.lowercase() }
            val seen = "page of $limit: ${statements.joinToString("\n", prefix = "\n")}"
            assertEquals(1, data.size, "one query for the data, $seen")
            assertEquals(1, counts.size, "one query for the total, $seen")
        }
    }
}
