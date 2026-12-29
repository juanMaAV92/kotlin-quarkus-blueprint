package com.juanmaav.blueprint.infra.config

import com.juanmaav.blueprint.infra.events.OutboxRelay
import io.quarkus.runtime.ShutdownDelayInitiatedEvent
import io.quarkus.scheduler.Scheduler
import io.quarkus.vertx.http.runtime.filters.Filters
import io.vertx.core.http.HttpHeaders
import io.vertx.core.http.HttpVersion
import io.vertx.ext.web.RoutingContext
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Duration
import java.util.Optional

/**
 * What Quarkus' graceful shutdown leaves to the application. After SIGTERM:
 *
 * 1. readiness answers 503; jobs are paused and the relay takes no more rows;
 * 2. for `quarkus.shutdown.delay`, requests are still served, while the balancer stops sending them;
 * 3. new requests are refused with 503 (health aside) and those in flight, on virtual threads
 *    too, have `quarkus.shutdown.timeout` to end. They can still publish and notify: what is
 *    published now stays in the outbox for another instance, or for the next start;
 * 4. `ShutdownEvent`: `publish` deliveries and `notify` are closed and waited for (DefaultEvents).
 *
 * With its delay enabled, Quarkus 3.40 turns readiness down and waits for the requests, but it
 * goes on serving the new ones and firing the jobs until the end. [ShutdownDelayInitiatedEvent] is the one hook before
 * the wait, and it is only fired with `quarkus.shutdown.delay-enabled: true` (fixed at build time).
 */
@ApplicationScoped
class ShutdownSequence(
    private val scheduler: Scheduler,
    private val relay: OutboxRelay,
    @param:ConfigProperty(name = "quarkus.shutdown.delay") private val delay: Optional<Duration>,
    @param:ConfigProperty(name = "quarkus.smallrye-health.root-path", defaultValue = "/q/health")
    private val healthPath: String,
) {
    /** The `System.nanoTime` from which new requests are refused, or null while not stopping. */
    @Volatile
    private var refuseFrom: Long? = null

    fun begin(
        @Observes event: ShutdownDelayInitiatedEvent,
    ) {
        // Before the pause, which takes a moment in which the relay must already be closed.
        relay.closeAdmission()
        if (scheduler.isStarted) scheduler.pause()
        // Last, so that the whole delay is served however long the above took.
        refuseFrom = System.nanoTime() + delay.orElse(Duration.ZERO).toNanos()
    }

    fun register(
        @Observes filters: Filters,
    ) {
        filters.register(::admit, FIRST)
    }

    private fun admit(context: RoutingContext) {
        val from = refuseFrom
        val path = context.normalizedPath()
        if (from == null || System.nanoTime() - from < 0 || path == healthPath || path.startsWith("$healthPath/")) {
            context.next()
            return
        }
        val response = context.response().setStatusCode(UNAVAILABLE)
        // HTTP/2 has no such header: Quarkus sends GOAWAY there.
        if (context.request().version() != HttpVersion.HTTP_2) response.putHeader(HttpHeaders.CONNECTION, HttpHeaders.CLOSE)
        response.end()
    }

    private companion object {
        const val UNAVAILABLE = 503

        /** Filters run from the highest priority down. */
        const val FIRST = 1000
    }
}
