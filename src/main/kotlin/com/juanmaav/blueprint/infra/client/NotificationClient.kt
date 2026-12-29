package com.juanmaav.blueprint.infra.client

import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient

data class PreferencesResponse(
    val email: Boolean?,
    val push: Boolean?,
)

data class NotificationRequest(
    val template: String,
    val recipient: String,
    val data: Map<String, String>,
)

@RegisterRestClient(configKey = "notification")
@RegisterProvider(DownstreamErrorMapper::class)
@RegisterProvider(HttpClientLogFilter::class)
@Path("/notifications")
interface NotificationClient {
    /** The service sends a notification once per [idempotencyKey], however many times it is asked. */
    @POST
    fun send(
        @HeaderParam("Idempotency-Key") idempotencyKey: String,
        request: NotificationRequest,
    )

    @GET
    @Path("/preferences/{userId}")
    fun preferences(
        @PathParam("userId") userId: String,
    ): PreferencesResponse?
}
