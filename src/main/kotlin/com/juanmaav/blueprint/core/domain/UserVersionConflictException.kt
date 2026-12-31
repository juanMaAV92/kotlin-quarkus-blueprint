package com.juanmaav.blueprint.core.domain

import com.juanmaav.platform.exception.ErrorKind
import com.juanmaav.platform.exception.PlatformException

/** Someone else saved the user after the version the caller started from. */
class UserVersionConflictException(
    id: String,
    expected: Long?,
    actual: Long?,
) : PlatformException(
        code = "USER_VERSION_CONFLICT",
        messages = listOf("User $id was modified by someone else; reload and try again"),
        kind = ErrorKind.CONFLICT,
        details =
            buildMap {
                put("user_id", id)
                expected?.let { put("expected_version", it) }
                actual?.let { put("current_version", it) }
            },
    )
