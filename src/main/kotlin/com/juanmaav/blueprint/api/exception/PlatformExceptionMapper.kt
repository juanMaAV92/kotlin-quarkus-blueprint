package com.juanmaav.blueprint.api.exception

import com.juanmaav.platform.exception.PlatformException
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.ExceptionMapper
import jakarta.ws.rs.ext.Provider

@Provider
class PlatformExceptionMapper : ExceptionMapper<PlatformException> {
    override fun toResponse(e: PlatformException): Response {
        // Validation failures are client errors; any other business exception is a 500
        val status = if (e.code == VALIDATION_FAILED) 400 else 500
        return Response.status(status)
            .entity(e.toErrorResponse())
            .build()
    }

    private companion object {
        const val VALIDATION_FAILED = "VALIDATION_FAILED"
    }
}
