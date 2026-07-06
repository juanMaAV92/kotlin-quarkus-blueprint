package com.juanmaav.blueprint.api.exception

import com.juanmaav.blueprint.core.domain.UserNotFoundException
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.ExceptionMapper
import jakarta.ws.rs.ext.Provider

@Provider
class UserNotFoundExceptionMapper : ExceptionMapper<UserNotFoundException> {
    override fun toResponse(e: UserNotFoundException): Response =
        Response.status(404)
            .entity(e.toErrorResponse())
            .build()
}
