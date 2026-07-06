package com.juanmaav.blueprint.core.domain

import com.juanmaav.platform.exception.PlatformException

/**
 * Domain exception — carries no HTTP semantics, keeping the core framework-agnostic.
 * The api layer maps it to a 404 (see UserNotFoundExceptionMapper).
 */
class UserNotFoundException(id: String) : PlatformException(
    code = "USER_NOT_FOUND",
    messages = listOf("User $id not found"),
    details = mapOf("userId" to id),
)
