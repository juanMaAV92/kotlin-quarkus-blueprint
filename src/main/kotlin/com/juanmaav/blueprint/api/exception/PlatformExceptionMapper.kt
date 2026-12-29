package com.juanmaav.blueprint.api.exception

import com.juanmaav.platform.exception.ErrorKind
import com.juanmaav.platform.exception.PlatformException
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

@Provider
class PlatformExceptionMapper : ExceptionMapper<PlatformException> {
    override fun toResponse(e: PlatformException): Response =
        Response
            .status(statusFor(e.kind))
            .type(MediaType.APPLICATION_JSON)
            .entity(e.toErrorResponse())
            .build()
}
