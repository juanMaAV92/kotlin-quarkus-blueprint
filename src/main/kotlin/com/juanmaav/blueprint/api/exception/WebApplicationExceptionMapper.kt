package com.juanmaav.blueprint.api.exception

import com.fasterxml.jackson.core.JsonProcessingException
import com.juanmaav.platform.exception.ErrorResponse
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.ExceptionMapper
import jakarta.ws.rs.ext.Provider
import java.time.Instant

/** Framework HTTP errors (unknown route, wrong method, wrong media type...) with the same envelope. */
@Provider
class WebApplicationExceptionMapper : ExceptionMapper<WebApplicationException> {
    override fun toResponse(e: WebApplicationException): Response {
        // Quarkus REST may wrap a body parse error in a 400 WebApplicationException.
        generateSequence<Throwable>(e) { it.cause?.takeIf { c -> c !== it } }
            .take(MAX_CAUSE_DEPTH)
            .filterIsInstance<JsonProcessingException>()
            .firstOrNull()
            ?.let { return invalidBody(it) }
        val status = e.response.status
        val code =
            when (status) {
                404 -> "NOT_FOUND"
                405 -> "METHOD_NOT_ALLOWED"
                415 -> "UNSUPPORTED_MEDIA_TYPE"
                else -> "HTTP_ERROR"
            }
        return Response
            .status(status)
            .type(MediaType.APPLICATION_JSON)
            .entity(
                ErrorResponse(
                    code = code,
                    messages = listOf(e.response.statusInfo.reasonPhrase ?: "HTTP $status"),
                    timestamp = Instant.now().toString(),
                ),
            ).build()
    }

    private companion object {
        const val MAX_CAUSE_DEPTH = 10
    }
}
