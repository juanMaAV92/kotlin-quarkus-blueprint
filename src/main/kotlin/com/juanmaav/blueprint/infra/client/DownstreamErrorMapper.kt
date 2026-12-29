package com.juanmaav.blueprint.infra.client

import com.juanmaav.platform.exception.HttpException
import jakarta.ws.rs.core.MultivaluedMap
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.rest.client.ext.ResponseExceptionMapper

/**
 * Turns any downstream error status into an [HttpException], so `retry` can judge it.
 * The status is copied for retry classification only: synchronous callers should map downstream 4xx at the edge.
 */
class DownstreamErrorMapper : ResponseExceptionMapper<HttpException> {
    override fun toThrowable(response: Response): HttpException =
        HttpException("DOWNSTREAM_ERROR", listOf("Downstream responded ${response.status}"), response.status)

    override fun handles(
        status: Int,
        headers: MultivaluedMap<String, Any>?,
    ): Boolean = status >= 400
}
