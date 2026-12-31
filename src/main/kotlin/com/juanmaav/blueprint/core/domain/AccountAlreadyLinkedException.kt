package com.juanmaav.blueprint.core.domain

import com.juanmaav.platform.exception.ErrorKind
import com.juanmaav.platform.exception.PlatformException

/** Another request linked an account to this user in the meantime. */
class AccountAlreadyLinkedException(
    id: String,
) : PlatformException(
        code = "ACCOUNT_ALREADY_LINKED",
        messages = listOf("User $id already has an account"),
        kind = ErrorKind.CONFLICT,
        details = mapOf("user_id" to id),
    )
