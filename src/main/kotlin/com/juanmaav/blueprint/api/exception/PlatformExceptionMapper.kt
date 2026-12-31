package com.juanmaav.blueprint.api.exception

import com.juanmaav.platform.exception.ErrorKind
import com.juanmaav.platform.exception.ErrorResponse
import com.juanmaav.platform.exception.PlatformException
import com.juanmaav.platform.logger.StructuredLogger
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.ExceptionMapper
import jakarta.ws.rs.ext.Provider

/** The single translation from domain error kinds to HTTP. */
fun statusFor(kind: ErrorKind): Int =
    when (kind) {
        ErrorKind.VALIDATION -> 400
        ErrorKind.UNAUTHORIZED -> 401
        ErrorKind.FORBIDDEN -> 403
        ErrorKind.NOT_FOUND -> 404
        ErrorKind.CONFLICT -> 409
        ErrorKind.INTERNAL -> 500
        ErrorKind.UNAVAILABLE -> 503
        ErrorKind.TIMEOUT -> 504
    }

/** The details of a 5xx are for the log: they say what failed inside, or in another service. */
@Provider
class PlatformExceptionMapper(
    private val logger: StructuredLogger,
) : ExceptionMapper<PlatformException> {
    override fun toResponse(e: PlatformException): Response {
        val status = statusFor(e.kind)
        val internal = status >= SERVER_ERROR && e.details.isNotEmpty()
        if (internal) logger.warn("http_error", e.code, e.details)
        return Response
            .status(status)
            .type(MediaType.APPLICATION_JSON)
            .entity(if (internal) ErrorResponse(e.code, e.messages) else e.toErrorResponse())
            .build()
    }

    private companion object {
        const val SERVER_ERROR = 500
    }
}
