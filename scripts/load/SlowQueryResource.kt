package com.juanmaav.blueprint.infra.persistence

import com.juanmaav.blueprint.core.port.output.Transactions
import io.smallrye.common.annotation.RunOnVirtualThread
import jakarta.persistence.EntityManager
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path

/**
 * Load-test only: a query that takes 50 ms, so the database is the limit and not the CPU.
 * Never part of the service: peak.sh compiles it into a throwaway copy of the project.
 */
@Path("/load/slow")
@RunOnVirtualThread
class SlowQueryResource(
    private val tx: Transactions,
    private val entityManager: EntityManager,
) {
    @GET
    fun slow(): Map<String, Boolean> =
        tx.read {
            entityManager.createNativeQuery("select 1 from pg_sleep(0.05)").singleResult
            mapOf("ok" to true)
        }
}
