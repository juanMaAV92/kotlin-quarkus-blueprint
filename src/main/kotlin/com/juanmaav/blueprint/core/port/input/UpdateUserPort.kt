package com.juanmaav.blueprint.core.port.input

import com.juanmaav.blueprint.core.domain.User

data class UserChanges(
    val name: String,
    val email: String,
    val age: Int,
)

interface UpdateUserPort {
    /** [expectedVersion] null = no version check (last write wins). */
    fun execute(
        id: String,
        changes: UserChanges,
        expectedVersion: Long?,
    ): User
}
