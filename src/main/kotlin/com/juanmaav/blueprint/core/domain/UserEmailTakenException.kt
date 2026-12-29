package com.juanmaav.blueprint.core.domain

import com.juanmaav.platform.exception.ErrorKind
import com.juanmaav.platform.exception.PlatformException

/** Another user already has this email. The email is left out of the error: it is personal data. */
class UserEmailTakenException(
    cause: Throwable? = null,
) : PlatformException(
        code = "USER_EMAIL_TAKEN",
        message = "That email is already in use",
        kind = ErrorKind.CONFLICT,
        cause = cause,
    )
