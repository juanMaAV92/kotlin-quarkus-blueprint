package com.juanmaav.blueprint.infra.persistence

import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.infra.client.NotificationClient
import com.juanmaav.blueprint.infra.client.NotificationRequest
import io.smallrye.common.annotation.RunOnVirtualThread
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import org.eclipse.microprofile.rest.client.inject.RestClient

/** Test-only endpoint for what no real endpoint does. */
@Path("/tx-test")
@RunOnVirtualThread
class TransactionsTestResource(
    private val tx: Transactions,
    @param:RestClient private val notifications: NotificationClient,
) {
    /** Calls another service inside a transaction, as a request would, and returns how it failed. */
    @GET
    @Path("/http-in-write")
    fun httpInWrite(): Map<String, Any> =
        try {
            tx.write {
                notifications.send(
                    "key-1",
                    NotificationRequest(template = "welcome", recipient = "ana@test.com", data = emptyMap()),
                )
            }
            mapOf("virtual" to Thread.currentThread().isVirtual, "error" to "none")
        } catch (e: IllegalStateException) {
            mapOf("virtual" to Thread.currentThread().isVirtual, "error" to e.message.orEmpty())
        }
}
