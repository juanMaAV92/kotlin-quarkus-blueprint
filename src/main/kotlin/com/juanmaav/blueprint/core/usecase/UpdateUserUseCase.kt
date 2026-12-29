package com.juanmaav.blueprint.core.usecase

import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.domain.UserNotFoundException
import com.juanmaav.blueprint.core.domain.UserRules
import com.juanmaav.blueprint.core.domain.UserUpdated
import com.juanmaav.blueprint.core.port.input.UpdateUserPort
import com.juanmaav.blueprint.core.port.input.UserChanges
import com.juanmaav.blueprint.core.port.output.Events
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.core.port.output.UserRepository
import jakarta.enterprise.context.ApplicationScoped

/** Normalizes and validates, then loads, checks the version, saves and publishes [UserUpdated] in one transaction. */
@ApplicationScoped
class UpdateUserUseCase(
    private val tx: Transactions,
    private val users: UserRepository,
    private val events: Events,
) : UpdateUserPort {
    override fun execute(
        id: String,
        changes: UserChanges,
        expectedVersion: Long?,
    ): User {
        val normalized = changes.copy(email = User.normalizeEmail(changes.email))
        UserRules.ensureValid(normalized.name, normalized.email, normalized.age)
        return tx.write {
            val current = users.findById(id) ?: throw UserNotFoundException(id)
            current.requireVersion(expectedVersion)
            val saved = users.update(current.with(normalized))
            events.publish(UserUpdated(saved.id, checkNotNull(saved.version) { "a saved user has a version" }))
            saved
        }
    }
}

private fun User.with(changes: UserChanges): User = copy(name = changes.name, email = changes.email, age = changes.age)
