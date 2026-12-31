package com.juanmaav.blueprint.api.filters

import com.juanmaav.platform.exception.ErrorKind
import com.juanmaav.platform.exception.PlatformException
import jakarta.ws.rs.ConstrainedTo
import jakarta.ws.rs.RuntimeType
import jakarta.ws.rs.ext.Provider
import jakarta.ws.rs.ext.ReaderInterceptor
import jakarta.ws.rs.ext.ReaderInterceptorContext

/**
 * An empty body, or the JSON `null`, is a 400. Otherwise it would reach the controller as null, and a
 * parameter that is not nullable would fail as a 500.
 */
@Provider
@ConstrainedTo(RuntimeType.SERVER) // not for what the REST clients receive
class RequiredBodyInterceptor : ReaderInterceptor {
    override fun aroundReadFrom(context: ReaderInterceptorContext): Any =
        context.proceed() ?: throw PlatformException("INVALID_REQUEST_BODY", "The body is required", ErrorKind.VALIDATION)
}
