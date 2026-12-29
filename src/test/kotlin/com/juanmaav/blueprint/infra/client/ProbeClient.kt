package com.juanmaav.blueprint.infra.client

import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.rest.client.RestClientBuilder
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.ext.ResponseExceptionMapper
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import java.net.URI

/** The body of a refused call, as the mapper of the client read it. */
class ProbeFailure(
    body: String,
) : RuntimeException(body)

class ProbeMapper : ResponseExceptionMapper<RuntimeException> {
    override fun toThrowable(response: Response): RuntimeException {
        val body = if (response.hasEntity()) response.readEntity(String::class.java) else ""
        // 500 as the clients of the application see it.
        return if (response.status == 500) DownstreamErrorMapper().toThrowable(response) else ProbeFailure(body)
    }
}

/** Test-only client, registered like those of the application. */
@RegisterRestClient(configKey = "probe")
@RegisterProvider(HttpClientLogFilter::class)
@RegisterProvider(ProbeMapper::class)
@Path("/probe")
interface ProbeClient {
    @POST
    @Path("/{who}")
    fun send(
        @PathParam("who") who: String,
        body: Map<String, String>,
    )
}

fun probeClient(url: String): ProbeClient = RestClientBuilder.newBuilder().baseUri(URI(url)).build(ProbeClient::class.java)
