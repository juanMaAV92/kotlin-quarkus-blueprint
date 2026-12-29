package com.juanmaav.blueprint.infra.config

import com.juanmaav.platform.concurrent.ContextPropagator
import com.juanmaav.platform.concurrent.Parallel
import io.opentelemetry.context.Context
import io.quarkus.narayana.jta.QuarkusTransaction
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Produces
import jakarta.inject.Singleton
import jakarta.transaction.Status

@ApplicationScoped
class ConcurrencyConfig {
    /**
     * The way to run blocking work concurrently. Each task runs on its own virtual thread with the
     * OpenTelemetry context of the caller, so its spans and log lines stay in the caller's trace.
     *
     * Calling it inside a transaction fails with [IllegalStateException] before any task starts:
     * a transaction belongs to its thread, so the tasks would run outside it — free to call other
     * services, which the HTTP-in-transaction guard would not see — while the caller waits for
     * them holding a database connection. Load what the tasks need, close the transaction, then
     * go parallel; each task may open its own.
     */
    @Produces
    @Singleton
    fun parallel(): Parallel =
        Parallel(
            // Runs on the calling thread, once per task and before any of them is started.
            ContextPropagator { task ->
                check(QuarkusTransaction.getStatus() == Status.STATUS_NO_TRANSACTION) { "Parallel inside a transaction: move it out" }
                Context.current().wrap(task)
            },
        )
}
