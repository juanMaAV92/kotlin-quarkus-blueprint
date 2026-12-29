package com.juanmaav.blueprint.core.usecase

import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.domain.UserCreated
import com.juanmaav.blueprint.core.domain.UserRules
import com.juanmaav.blueprint.core.port.input.CreateUserPort
import com.juanmaav.blueprint.core.port.output.Events
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.core.port.output.UserRepository
import jakarta.enterprise.context.ApplicationScoped

/**
 * Normalizes and validates outside the transaction, then inserts and publishes [UserCreated] in
 * one: the welcome email and the audit line happen if, and only if, the user was stored.
 */
@ApplicationScoped
class CreateUserUseCase(
    private val tx: Transactions,
    private val users: UserRepository,
    private val events: Events,
) : CreateUserPort {
    override fun execute(user: User): User {
        val normalized = user.copy(email = User.normalizeEmail(user.email))
        UserRules.ensureValid(normalized.name, normalized.email, normalized.age)
        return tx.write {
            val saved = users.insert(normalized)
            events.publish(UserCreated(saved.id, saved.name, saved.email))
            saved
        }
    }
}
