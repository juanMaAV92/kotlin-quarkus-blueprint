package com.juanmaav.blueprint.api.exception

import com.juanmaav.platform.exception.ErrorKind
import com.juanmaav.platform.exception.ForbiddenException
import com.juanmaav.platform.exception.PlatformException
import com.juanmaav.platform.exception.UnauthorizedException
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam

/** Test-only endpoints that fail on purpose. */
@Path("/test-errors")
class ErrorTestResource {
    @GET
    @Path("/boom")
    fun boom(): String = throw IllegalStateException("secret internal detail")

    @GET
    @Path("/conflict")
    fun conflict(): String = throw PlatformException("SOMETHING_CONFLICT", listOf("conflict"), kind = ErrorKind.CONFLICT)

    @GET
    @Path("/kind/{kind}")
    fun kind(
        @PathParam("kind") kind: String,
    ): String = throw PlatformException("SOME_$kind", listOf("failed"), kind = ErrorKind.valueOf(kind))

    @GET
    @Path("/unauthorized")
    fun unauthorized(): String = throw UnauthorizedException()

    @GET
    @Path("/forbidden")
    fun forbidden(): String = throw ForbiddenException()
}
