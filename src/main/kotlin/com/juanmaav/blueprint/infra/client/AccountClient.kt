package com.juanmaav.blueprint.infra.client

import jakarta.ws.rs.DELETE
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient

data class AccountRequest(
    val email: String,
)

data class AccountStatusResponse(
    val status: String?,
)

data class AccountResponse(
    val id: String?,
)

@RegisterRestClient(configKey = "account")
@RegisterProvider(DownstreamErrorMapper::class)
@RegisterProvider(HttpClientLogFilter::class)
@Path("/accounts")
interface AccountClient {
    /** The service creates one account per [idempotencyKey], however many times it is asked. */
    @POST
    fun create(
        @HeaderParam("Idempotency-Key") idempotencyKey: String,
        request: AccountRequest,
    ): AccountResponse?

    @DELETE
    @Path("/{key}")
    fun delete(
        @PathParam("key") key: String,
    )

    @GET
    @Path("/{id}")
    fun find(
        @PathParam("id") id: String,
    ): AccountStatusResponse?
}
