package com.juanmaav.blueprint

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * SIGTERM against the real jar (prod profile): what is in flight ends, what is new is refused and
 * nothing published is lost. Each test stops its own process.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GracefulShutdownIT {
    private val mapper = ObjectMapper()
    private val postgres = PostgresResource()
    private lateinit var props: Map<String, String>
    private val running = mutableListOf<App>()

    /** A call to the account service: it is answered once the test releases it. */
    private class HeldCall {
        val called = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    // One per test.
    @Volatile
    private var account = HeldCall()
    private val accounts = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    @BeforeAll
    fun start() {
        props = postgres.start()
        accounts.executor = Executors.newVirtualThreadPerTaskExecutor()
        accounts.createContext("/accounts") { exchange ->
            val held = account
            held.called.countDown()
            held.release.await(WAIT_SECONDS, TimeUnit.SECONDS)
            val body = """{"id":"account-1"}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        accounts.start()
    }

    @BeforeEach
    fun newAccountCall() {
        account = HeldCall()
    }

    @AfterEach
    fun killLeftovers() {
        running.forEach { it.process.destroyForcibly().waitFor() }
        running.clear()
    }

    @AfterAll
    fun stop() {
        account.release.countDown()
        accounts.stop(0)
        postgres.stop()
    }

    @Test
    fun `stopping ends what is in flight, refuses what is new and keeps what was published`() {
        val app =
            startApp(
                "in-flight",
                "quarkus.rest-client.account.url" to "http://127.0.0.1:${accounts.address.port}",
                "quarkus.rest-client.account.read-timeout" to "20000",
                // Often enough for a run to fall inside the wait, if jobs were not paused.
                "app.jobs.user-stats.every" to "1s",
            )
        val before = app.createUser()
        val linking = app.sendAsync("POST", "/users/$before/account")
        assertTrue(account.called.await(WAIT_SECONDS, TimeUnit.SECONDS), "the account service was never called")

        var jobsPausedFrom = 0
        val outbox = database()
        outbox.autoCommit = false
        outbox.use { lock ->
            // A request that has yet to publish: it waits for the outbox until the lock goes.
            lock.createStatement().use { it.execute("LOCK TABLE outbox IN EXCLUSIVE MODE") }
            val creating = app.sendAsync("POST", "/users", newUser())
            await("the second user waiting to publish") { waitingToPublish() }

            val signalled = System.nanoTime()
            app.process.destroy() // SIGTERM
            await("the wait for the requests in flight") { app.log().contains(WAITING) }

            assertEquals(503, app.send("GET", "/users/$before").statusCode())
            assertEquals(503, app.send("POST", "/users", newUser()).statusCode())
            assertEquals(503, app.send("GET", "/health/ready").statusCode())
            assertEquals(200, app.send("GET", "/health/live").statusCode())
            // Time for the jobs to run, if they still did. A run that began before the signal may
            // log some time after it, so what is checked starts after a moment for it to end.
            Thread.sleep(500)
            jobsPausedFrom = app.log().length
            Thread.sleep(1_500)

            lock.rollback()
            val created = creating.get(WAIT_SECONDS, TimeUnit.SECONDS)
            assertEquals(201, created.statusCode(), created.body())
            account.release.countDown()
            val linked = linking.get(WAIT_SECONDS, TimeUnit.SECONDS)
            assertEquals(200, linked.statusCode(), linked.body())
            assertEquals("account-1", mapper.readTree(linked.body()).path("account_id").asText())
            app.awaitExit(signalled)

            // Published during the wait: stored, and left for another instance or the next start.
            val late = outboxOf(mapper.readTree(created.body()).path("id").asText())
            assertEquals(listOf("PENDING" to 0, "PENDING" to 0), late.map { it.status to it.attempts })
        }

        // Published before the signal: delivered, or due again later (the welcome email has nobody to take it).
        val early = outboxOf(before)
        assertEquals(2, early.size)
        early.forEach { row ->
            assertTrue(row.status == "SENT" || (row.status == "PENDING" && row.reservationValid), "lost: $row")
        }

        val paused = app.log().substring(jobsPausedFrom)
        assertTrue("user_stats_job" !in paused, "a job ran while stopping: $paused")
        assertTrue("Notification dropped" !in app.log(), app.log())
        app.assertNoErrors()
    }

    @Test
    fun `during the delay readiness is down and requests are still served, and then refused`() {
        val app =
            startApp(
                "delay",
                "quarkus.shutdown.delay" to "$DELAY_SECONDS" + "s",
                "quarkus.rest-client.account.url" to "http://127.0.0.1:${accounts.address.port}",
                "quarkus.rest-client.account.read-timeout" to "20000",
            )
        val user = app.createUser()
        // Held across the whole delay: it keeps the application up until it is released.
        val linking = app.sendAsync("POST", "/users/$user/account")
        assertTrue(account.called.await(WAIT_SECONDS, TimeUnit.SECONDS), "the account service was never called")

        val signalled = System.nanoTime()
        app.process.destroy()
        await("readiness down") { app.send("GET", "/health/ready").statusCode() == 503 }
        assertEquals(200, app.send("GET", "/users/$user").statusCode())

        // The gate closes once the delay is over, and not before.
        await("a new request refused") {
            val status = app.send("GET", "/users/$user").statusCode()
            assertTrue(status == 200 || status == 503, "got $status")
            status == 503
        }
        val refusedAfter = Duration.ofNanos(System.nanoTime() - signalled)
        assertTrue(refusedAfter >= Duration.ofSeconds(DELAY_SECONDS), "refused after $refusedAfter")

        account.release.countDown()
        val linked = linking.get(WAIT_SECONDS, TimeUnit.SECONDS)
        assertEquals(200, linked.statusCode(), linked.body())
        app.awaitExit(signalled)
        app.assertNoErrors()
    }

    private class Row(
        val status: String,
        val attempts: Int,
        val reservationValid: Boolean,
    ) {
        override fun toString() = "$status after $attempts attempts, reservation valid: $reservationValid"
    }

    private fun database(): Connection =
        DriverManager.getConnection(
            props.getValue("quarkus.datasource.jdbc.url"),
            props.getValue("quarkus.datasource.username"),
            props.getValue("quarkus.datasource.password"),
        )

    private fun outboxOf(userId: String): List<Row> =
        database().use { connection ->
            val sql =
                """
                SELECT status, attempts, next_attempt_at <= now() + interval '5 minutes' AND attempts < 10
                FROM outbox WHERE payload::text LIKE ?
                """.trimIndent()
            connection.prepareStatement(sql).use { query ->
                query.setString(1, "%$userId%")
                query.executeQuery().use { rows ->
                    buildList { while (rows.next()) add(Row(rows.getString(1), rows.getInt(2), rows.getBoolean(3))) }
                }
            }
        }

    private fun waitingToPublish(): Boolean =
        database().use { connection ->
            val sql = "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE 'INSERT INTO outbox%'"
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { it.next() && it.getInt(1) == 1 }
            }
        }

    private fun newUser() = """{"name":"Stop","email":"${UUID.randomUUID()}@test.com","age":30}"""

    private fun startApp(
        name: String,
        vararg settings: Pair<String, String>,
    ): App {
        val port = ServerSocket(0).use { it.localPort }
        val directory = Files.createDirectories(Path.of("build/graceful-shutdown-it"))
        val log = directory.resolve("$name.log")
        val command =
            listOf(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Dquarkus.http.port=$port") +
                (props + settings).map { (key, value) -> "-D$key=$value" } +
                listOf("-jar", "build/quarkus-app/quarkus-run.jar")
        val process =
            ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start()
        val app = App(process, port, log)
        running += app
        await("the application ready") {
            check(process.isAlive) { "the app exited: ${app.log()}" }
            runCatching { app.send("GET", "/health/ready").statusCode() }.getOrNull() == 200
        }
        return app
    }

    private fun await(
        what: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "never happened: $what. ${running.map { it.log() }}" }
            Thread.sleep(50)
        }
    }

    private inner class App(
        val process: Process,
        private val port: Int,
        private val logFile: Path,
    ) {
        fun log(): String = Files.readString(logFile)

        // A client of its own for every request, so each one opens a new connection. HTTP/1.1, as a proxy would.
        fun sendAsync(
            method: String,
            path: String,
            body: String = "",
        ) = HttpClient
            .newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .build()
            .sendAsync(
                HttpRequest
                    .newBuilder(URI.create("http://localhost:$port$path"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(WAIT_SECONDS))
                    .method(method, HttpRequest.BodyPublishers.ofString(body))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )

        fun send(
            method: String,
            path: String,
            body: String = "",
        ): HttpResponse<String> = sendAsync(method, path, body).get(WAIT_SECONDS, TimeUnit.SECONDS)

        fun createUser(): String {
            val response = send("POST", "/users", newUser())
            assertEquals(201, response.statusCode(), response.body())
            return mapper.readTree(response.body()).path("id").asText()
        }

        /** The process ends by SIGTERM's code, in less than the 26 s the sequence may take. */
        fun awaitExit(signalledNanos: Long) {
            val left = TimeUnit.SECONDS.toNanos(26) - (System.nanoTime() - signalledNanos)
            assertTrue(process.waitFor(left, TimeUnit.NANOSECONDS), "still running after 26 s: ${log()}")
            assertEquals(143, process.exitValue(), log())
        }

        fun assertNoErrors() {
            val errors =
                log().lines().filter { line ->
                    ERROR_LEVEL.containsMatchIn(line) || "Exception" in line && !line.startsWith("{") || "After Shutdown" in line
                }
            assertEquals(emptyList<String>(), errors)
        }
    }

    private companion object {
        const val WAIT_SECONDS = 20L

        /** Long enough for the probes made while requests are still served. */
        const val DELAY_SECONDS = 5L
        const val WAITING = "Waiting for HTTP requests to complete"
        val ERROR_LEVEL = Regex(""""level":"(error|fatal|ERROR|FATAL)"""")
    }
}
