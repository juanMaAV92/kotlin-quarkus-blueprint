package com.juanmaav.blueprint.api.exception

import com.juanmaav.platform.exception.ErrorResponse
import com.juanmaav.platform.logger.StructuredLogger
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.ExceptionMapper
import jakarta.ws.rs.ext.Provider
import java.time.Instant

/** Anything not mapped above: logged with its stack trace, answered without internal details. */
@Provider
class UnexpectedExceptionMapper(
    private val logger: StructuredLogger,
) : ExceptionMapper<Throwable> {
    override fun toResponse(e: Throwable): Response {
        logger.error("http_error", "Unexpected error", e)
        return Response
            .status(500)
            .type(MediaType.APPLICATION_JSON)
            .entity(ErrorResponse(code = "INTERNAL_ERROR", messages = listOf("Internal error"), timestamp = Instant.now().toString()))
            .build()
    }
}
