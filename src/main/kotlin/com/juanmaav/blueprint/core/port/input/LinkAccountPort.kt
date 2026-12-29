package com.juanmaav.blueprint.core.port.input

import com.juanmaav.blueprint.core.domain.User

interface LinkAccountPort {
    /** Returns the user linked to an external account. A user that already has one is returned as is. */
    fun execute(userId: String): User
}
