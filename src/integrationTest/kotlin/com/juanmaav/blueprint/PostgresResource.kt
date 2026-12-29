package com.juanmaav.blueprint

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import org.testcontainers.postgresql.PostgreSQLContainer

/**
 * The packaged app runs with the prod profile: give it a real database and a notification
 * service that refuses connections at once (the welcome email then fails in the background).
 */
class PostgresResource : QuarkusTestResourceLifecycleManager {
    private val postgres = PostgreSQLContainer("postgres:16-alpine")

    override fun start(): Map<String, String> {
        postgres.start()
        return mapOf(
            "quarkus.datasource.jdbc.url" to postgres.jdbcUrl,
            "quarkus.datasource.username" to postgres.username,
            "quarkus.datasource.password" to postgres.password,
            "quarkus.rest-client.notification.url" to "http://localhost:1",
        )
    }

    override fun stop() {
        postgres.stop()
    }
}
