package com.juanmaav.blueprint.core.domain

import com.juanmaav.platform.exception.ErrorKind
import com.juanmaav.platform.exception.PlatformException

/**
 * Domain exception — carries no HTTP semantics, keeping the core framework-agnostic.
 * The api layer maps its [ErrorKind] to a status.
 */
class UserNotFoundException(
    id: String,
) : PlatformException(
        code = "USER_NOT_FOUND",
        messages = listOf("User $id not found"),
        kind = ErrorKind.NOT_FOUND,
        details = mapOf("user_id" to id),
    )
