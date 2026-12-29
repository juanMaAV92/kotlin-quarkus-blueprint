package com.juanmaav.blueprint.infra.client

import io.quarkus.narayana.jta.QuarkusTransaction
import jakarta.transaction.Status
import jakarta.ws.rs.client.ClientRequestContext
import jakarta.ws.rs.client.ClientRequestFilter
import jakarta.ws.rs.ext.Provider

/**
 * Applies to every REST client. A remote call inside a transaction keeps a database connection
 * busy for as long as the other service takes, so it is a programming error, not a runtime condition.
 */
@Provider
class NoHttpInTransactionFilter : ClientRequestFilter {
    override fun filter(requestContext: ClientRequestContext) {
        check(QuarkusTransaction.getStatus() == Status.STATUS_NO_TRANSACTION) {
            "HTTP call inside a transaction: publish an event or move it out"
        }
    }
}
