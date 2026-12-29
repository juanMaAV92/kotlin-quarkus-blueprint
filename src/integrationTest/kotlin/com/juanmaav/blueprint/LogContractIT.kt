package com.juanmaav.blueprint

import com.fasterxml.jackson.databind.ObjectMapper
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The log contract, checked on the stdout of the real jar (prod profile).
 *
 * Not @QuarkusIntegrationTest: its launcher discards the app's stdout and only keeps the file
 * handler (build/quarkus.log), which our `structured` category never reaches by design.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LogContractIT {
    private val mapper = ObjectMapper()
    private val postgres = PostgresResource()
    private val stdout = Path.of("build/log-contract-it/stdout.log")
    private val stderr = Path.of("build/log-contract-it/stderr.log")
    private lateinit var app: Process
    private var port = 0

    @BeforeAll
    fun startApp() {
        val props = postgres.start()
        port = ServerSocket(0).use { it.localPort }
        Files.createDirectories(stdout.parent)
        val command =
            listOf(javaBinary(), "-Dquarkus.http.port=$port") +
                props.map { (key, value) -> "-D$key=$value" } +
                listOf("-jar", "build/quarkus-app/quarkus-run.jar")
        val builder =
            ProcessBuilder(command)
                .redirectOutput(stdout.toFile())
                .redirectError(stderr.toFile())
        // Docker and Kubernetes set it; a shell or a CI job may not, and every line still says who it is.
        builder.environment().remove("HOSTNAME")
        app = builder.start()
        awaitReady()
    }

    private fun javaBinary() = Path.of(System.getProperty("java.home"), "bin", "java").toString()

    @AfterAll
    fun stopApp() {
        if (::app.isInitialized) app.destroyForcibly().waitFor()
        postgres.stop()
    }

    private fun awaitReady() {
        val http = HttpClient.newHttpClient()
        val ready = HttpRequest.newBuilder(URI.create("http://localhost:$port/health/ready")).build()
        val deadline = System.nanoTime() + 60_000_000_000L
        while (System.nanoTime() < deadline) {
            check(app.isAlive) { "the app exited: ${Files.readString(stdout)}\n${Files.readString(stderr)}" }
            val status = runCatching { http.send(ready, HttpResponse.BodyHandlers.discarding()).statusCode() }.getOrNull()
            if (status == 200) return
            Thread.sleep(200)
        }
        error("the app never became ready: ${Files.readString(stdout)}")
    }

    private fun logLines(): List<String> = Files.readAllLines(stdout).filter { it.isNotBlank() }

    private fun createUser(status: Int): String =
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .body("""{"name":"Log","email":"log@test.com","age":30}""")
            .post("/users")
            .then()
            .statusCode(status)
            .extract()
            .header("X-Trace-Id")

    private fun await(
        what: String,
        condition: (List<String>) -> Boolean,
    ) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition(logLines())) {
            check(System.nanoTime() < deadline) { "$what never appeared: ${logLines()}" }
            Thread.sleep(50)
        }
    }

    @Test
    fun `every line is flat JSON following the contract`() {
        val created = createUser(201)
        // The database refuses the second one, and the framework warns about it inside the request.
        val duplicate = createUser(409)

        // The stats job runs once at startup. The audit line and the welcome email are deliveries of
        // UserCreated by the relay, on its own thread; the email fails, nobody listens for it.
        await("the line of the stats job") { lines -> lines.any { it.contains("user_stats_job") } }
        await("the line of the audit handler") { lines -> lines.any { it.contains("\"step\":\"audit\"") } }
        await("the delivery of the welcome email") { lines -> lines.any { it.contains("\"handler\":\"welcome-email\"") } }

        val lines = logLines()
        val parsed = lines.map { line -> runCatching { mapper.readTree(line) }.getOrNull() to line }

        val notJson = parsed.filter { it.first == null || !it.first!!.isObject }.map { it.second }
        assertTrue(notJson.isEmpty(), "non-JSON lines: $notJson")

        val doubleJson = lines.filter { it.contains("\"message\":\"{") }
        assertTrue(doubleJson.isEmpty(), "double JSON: $doubleJson")

        val nodes = parsed.map { it.first!! }
        nodes.forEach { node ->
            listOf("time", "level", "service", "message", "thread", "instance").forEach {
                assertTrue(node.path(it).asText().isNotEmpty(), "no $it: $node")
            }
            assertTrue(TIME.matches(node.path("time").asText()), "bad time: $node")
            assertEquals("kotlin-quarkus-blueprint", node.path("service").asText(), "service: $node")
            assertEquals(InetAddress.getLocalHost().hostName, node.path("instance").asText(), "instance: $node")
            assertTrue(node.properties().none { it.value.isContainerNode }, "nested field: $node")
        }

        // What is written before StartupEvent, the migrations, has no step and keeps the level of
        // quarkus-logging-json. From the first line with a step on, the whole contract holds.
        val started = nodes.indexOfFirst { it.has("step") }
        assertTrue(started >= 0, "no line with a step")
        nodes.take(started).forEach { assertTrue(it.has("logger"), "startup line: $it") }
        nodes.drop(started).forEach { node ->
            assertTrue(node.has("step"), "line without step after the startup: $node")
            assertTrue(node.path("level").asText() in LEVELS, "level: $node")
        }
        val features = nodes.single { it.path("message").asText().startsWith("Installed features") }
        assertEquals("framework", features.path("step").asText())
        assertEquals("io.quarkus", features.path("logger").asText())

        fun ofTrace(traceId: String) = nodes.filter { it.path("trace_id").asText() == traceId }
        assertTrue(
            ofTrace(duplicate).any { it.path("step").asText() == "framework" && it.path("level").asText() == "warn" },
            "no framework warning in the trace of the request $duplicate",
        )
        assertEquals("info", nodes.single { it.path("step").asText() == "user_stats_job" }.path("level").asText())
        assertTrue(ofTrace(created).any { it.path("step").asText() == "audit" }, "the audit is in the trace of the request")
        assertTrue(
            ofTrace(created).any { it.path("handler").asText() == "welcome-email" && it.path("level").asText() == "warn" },
            "the delivery of the email is in the trace of the request",
        )
    }

    // Before StartupEvent the lines come from quarkus-logging-json: also flat, exception included.
    @Test
    fun `a startup that fails logs flat lines too`() {
        val out = stdout.resolveSibling("failed-startup.log")
        val builder =
            ProcessBuilder(
                javaBinary(),
                "-Dquarkus.http.port=0",
                // Nothing listens there: the migrations fail.
                "-Dquarkus.datasource.jdbc.url=jdbc:postgresql://localhost:1/none",
                "-Dquarkus.datasource.username=none",
                "-Dquarkus.datasource.password=none",
                "-jar",
                "build/quarkus-app/quarkus-run.jar",
            ).redirectOutput(out.toFile())
                .redirectError(stderr.resolveSibling("failed-startup.err").toFile())
        val failed = builder.start()
        try {
            assertTrue(failed.waitFor(30, TimeUnit.SECONDS), "the app is still running")
        } finally {
            failed.destroyForcibly()
        }

        val nodes = Files.readAllLines(out).filter { it.isNotBlank() }.map { mapper.readTree(it) }
        val error = nodes.first { it.path("level").asText() == "ERROR" }
        assertTrue(error.path("stack_trace").asText().isNotEmpty(), "no stack trace: $error")
        nodes.forEach { node -> assertTrue(node.properties().none { it.value.isContainerNode }, "nested field: $node") }
    }

    private companion object {
        val LEVELS = setOf("fatal", "error", "warn", "info", "debug")
        val TIME = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z""")
    }
}
