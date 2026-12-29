package com.juanmaav.blueprint.infra.config

import com.juanmaav.blueprint.core.usecase.ListUsersUseCase
import com.juanmaav.platform.logger.JsonStructuredLogger
import io.opentelemetry.api.trace.StatusCode
import io.quarkus.scheduler.FailedExecution
import io.quarkus.scheduler.SuccessfulExecution
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import jakarta.inject.Inject
import org.jboss.logmanager.ExtHandler
import org.jboss.logmanager.LogContext
import org.jboss.logmanager.handlers.AsyncHandler
import org.jboss.logmanager.handlers.ConsoleHandler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.Logger

/**
 * A console handler only a category uses, and the stats job firing every second. Both tests of
 * [LogSetupTest] share it: each profile restarts the application, and neither setting disturbs the
 * other test.
 */
class ExtraHandlerAndJobProfile : QuarkusTestProfile {
    override fun getConfigOverrides(): Map<String, String> =
        mapOf(
            "quarkus.log.handler.console.\"audit-only\".format" to "%m%n",
            "quarkus.log.category.\"com.example.audit\".handlers" to "audit-only",
            "quarkus.log.category.\"com.example.audit\".use-parent-handlers" to "false",
            "app.jobs.enabled" to "true",
            "app.jobs.user-stats.every" to "1s",
        )
}

/** How each run of the stats job ended, as the scheduler reports it. */
@ApplicationScoped
class JobExecutions {
    val ended = LinkedBlockingQueue<Boolean>()

    fun succeeded(
        @Observes event: SuccessfulExecution,
    ) {
        if (event.execution.trigger.id == "user-stats") ended.add(true)
    }

    fun failed(
        @Observes event: FailedExecution,
    ) {
        if (event.execution.trigger.id == "user-stats") ended.add(false)
    }
}

@QuarkusTest
@TestProfile(ExtraHandlerAndJobProfile::class)
class LogSetupTest {
    @Inject
    lateinit var executions: JobExecutions

    @Inject
    lateinit var collector: SpanCollector

    private fun tree(handler: Handler): List<Handler> =
        listOf(handler) + if (handler is ExtHandler) handler.handlers.flatMap(::tree) else emptyList()

    // The names the context lists do not include the root logger.
    private fun allHandlers(): List<Handler> =
        (
            listOf("") +
                LogContext
                    .getLogContext()
                    .loggerNames
                    .asSequence()
                    .toList()
        ).flatMap { Logger.getLogger(it).handlers.toList() }
            .flatMap { tree(it) }
            .distinct()

    @Test
    fun `every console handler writes the contract, also one that only a category uses`() {
        val audit = Logger.getLogger("com.example.audit")
        val own = audit.handlers.flatMap { tree(it) }.filterIsInstance<ConsoleHandler>()

        val root =
            Logger
                .getLogger("")
                .handlers
                .flatMap { tree(it) }
                .filterIsInstance<ConsoleHandler>()
        assertEquals(1, own.size)
        assertTrue(root.isNotEmpty() && own.none { it in root })
        val console = allHandlers().filterIsInstance<ConsoleHandler>()
        assertTrue(console.all { it.formatter is ContractFormatter }, console.map { it.formatter }.toString())
        // The formatter reads the current span: it has to run on the thread that logs. Only our lines,
        // written before they are queued, go through an asynchronous handler.
        val ours =
            Logger
                .getLogger(JsonStructuredLogger.CATEGORY)
                .handlers
                .flatMap { tree(it) }
                .filterIsInstance<AsyncHandler>()
        assertEquals(1, ours.size)
        assertEquals(ours, allHandlers().filterIsInstance<AsyncHandler>())
        assertEquals(AsyncHandler.OverflowAction.BLOCK, ours.single().overflowAction)
        assertEquals(1024, ours.single().queueLength)
    }

    @Test
    fun `a scheduled run that fails leaves one error line, with its trace`() {
        CapturedLogs().use { logs ->
            val failing = mock<ListUsersUseCase>()
            whenever(failing.execute(any(), any())).thenThrow(IllegalStateException("no database"))
            QuarkusMock.installMockForType(failing, ListUsersUseCase::class.java)
            executions.ended.clear()

            // The second one surely started after the mock was in place.
            val ended = List(2) { checkNotNull(executions.ended.poll(10, TimeUnit.SECONDS)) { "the job did not run" } }

            assertTrue(ended.last(), "the scheduler was told the run failed, and logs it again")
            val errors = logs.lines.filter { it.path("level").asText() == "error" }
            assertTrue(errors.isNotEmpty())
            val runs = collector.spans.filter { it.name == "job user-stats" && it.status.statusCode == StatusCode.ERROR }
            errors.forEach { line ->
                assertEquals("Users total not read", line.path("message").asText(), line.toString())
                assertTrue(runs.any { it.spanId == line.path("span_id").asText() }, line.toString())
            }
        }
    }
}
