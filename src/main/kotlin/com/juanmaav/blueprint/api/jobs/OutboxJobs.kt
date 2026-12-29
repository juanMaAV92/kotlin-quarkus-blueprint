package com.juanmaav.blueprint.api.jobs

import com.juanmaav.blueprint.core.port.input.EventRelayPort
import io.quarkus.scheduler.Scheduled
import io.quarkus.scheduler.ScheduledExecution
import io.smallrye.common.annotation.RunOnVirtualThread
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Singleton
import org.eclipse.microprofile.config.inject.ConfigProperty

/**
 * Skips the outbox jobs when `app.events.relay.enabled` is false. A switch of its own, apart from
 * `app.jobs.enabled`: the other jobs run in exactly one service, but every service that publishes
 * events needs someone delivering them. Turn it off only where another instance, with the same
 * handlers and the same database, does it.
 */
@Singleton
class OutboxRelayDisabled(
    @param:ConfigProperty(name = "app.events.relay.enabled", defaultValue = "true") private val enabled: Boolean,
) : Scheduled.SkipPredicate {
    override fun test(execution: ScheduledExecution): Boolean = !enabled
}

/** Drives the delivery of published events: a tick every second, a cleanup every minute. */
@ApplicationScoped
class OutboxJobs(
    private val relay: EventRelayPort,
) {
    // The tick only starts deliveries, it does not wait for them; SKIP covers a slow database.
    @Scheduled(
        identity = "outbox-relay",
        every = "1s",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        skipExecutionIf = OutboxRelayDisabled::class,
    )
    @RunOnVirtualThread
    fun relay() {
        relay.deliverDue()
    }

    @Scheduled(
        identity = "outbox-cleanup",
        every = "1m",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        skipExecutionIf = OutboxRelayDisabled::class,
    )
    @RunOnVirtualThread
    fun cleanup() {
        relay.cleanUp()
    }
}
