package com.juanmaav.blueprint.api.jobs

import com.juanmaav.blueprint.core.port.input.ListUsersPort
import com.juanmaav.platform.logger.StructuredLogger
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.quarkus.scheduler.Scheduled
import io.smallrye.common.annotation.RunOnVirtualThread
import jakarta.enterprise.context.ApplicationScoped

/** Input adapter like a controller: a scheduler instead of HTTP. */
@ApplicationScoped
class UserStatsJob(
    private val listUsers: ListUsersPort,
    private val logger: StructuredLogger,
    private val tracer: Tracer,
) {
    // SKIP: a tick never overlaps a previous one still running (slow DB, strangler side by side).
    @Scheduled(
        identity = "user-stats",
        every = "{app.jobs.user-stats.every}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        skipExecutionIf = JobsDisabled::class,
    )
    @RunOnVirtualThread
    fun scheduled() {
        report()
    }

    /**
     * Each run is a trace of its own, whoever starts it. A failure is logged and marked here, and not
     * thrown: nothing consumes the scheduler's failure, which would only log it again without the trace.
     * Returns the total of users, or null if it could not be read.
     */
    fun report(): Long? {
        val span = tracer.spanBuilder("job user-stats").setNoParent().startSpan()
        try {
            return span.makeCurrent().use {
                try {
                    val total = listUsers.execute(page = 1, limit = 1).total
                    logger.info("user_stats_job", "Users total", mapOf("total" to total))
                    total
                } catch (e: Exception) {
                    span.setStatus(StatusCode.ERROR)
                    logger.error("user_stats_job", "Users total not read", e)
                    null
                }
            }
        } finally {
            span.end()
        }
    }
}
