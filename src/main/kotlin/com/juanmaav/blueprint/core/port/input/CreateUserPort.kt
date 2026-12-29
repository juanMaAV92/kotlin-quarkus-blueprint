package com.juanmaav.blueprint.core.port.input

import com.juanmaav.blueprint.core.domain.User

interface CreateUserPort {
    fun execute(user: User): User
}
