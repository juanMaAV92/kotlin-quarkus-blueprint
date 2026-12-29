package com.juanmaav.blueprint.core.usecase

import com.juanmaav.blueprint.core.domain.Page
import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.port.input.ListUsersPort
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.core.port.output.UserRepository
import jakarta.enterprise.context.ApplicationScoped

/** Lists users with pagination in a read-only transaction. */
@ApplicationScoped
class ListUsersUseCase(
    private val tx: Transactions,
    private val users: UserRepository,
) : ListUsersPort {
    override fun execute(
        page: Int,
        limit: Int,
    ): Page<User> = tx.read { users.findAll(page, limit) }
}
