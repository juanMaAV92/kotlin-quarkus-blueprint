package com.juanmaav.blueprint.api.jobs

import io.quarkus.scheduler.Scheduled
import io.quarkus.scheduler.ScheduledExecution
import jakarta.inject.Singleton
import org.eclipse.microprofile.config.inject.ConfigProperty

/**
 * Skips, when `app.jobs.enabled` is false, each job that opts in with
 * `skipExecutionIf = JobsDisabled::class`. `quarkus.scheduler.enabled=false` is the global kill switch.
 */
@Singleton
class JobsDisabled(
    @param:ConfigProperty(name = "app.jobs.enabled", defaultValue = "true") private val enabled: Boolean,
) : Scheduled.SkipPredicate {
    override fun test(execution: ScheduledExecution): Boolean = !enabled
}
