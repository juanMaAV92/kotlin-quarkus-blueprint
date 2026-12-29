package com.juanmaav.blueprint.core.usecase

import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.domain.UserNotFoundException
import com.juanmaav.blueprint.core.port.input.GetUserPort
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.core.port.output.UserRepository
import jakarta.enterprise.context.ApplicationScoped

/** Reads a single user in a read-only transaction. */
@ApplicationScoped
class GetUserUseCase(
    private val tx: Transactions,
    private val users: UserRepository,
) : GetUserPort {
    override fun execute(id: String): User = tx.read { users.findById(id) } ?: throw UserNotFoundException(id)
}
