package com.juanmaav.blueprint.core.usecase

import com.juanmaav.blueprint.core.domain.AccountAlreadyLinkedException
import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.domain.UserNotFoundException
import com.juanmaav.blueprint.core.port.input.LinkAccountPort
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.core.port.output.UserRepository
import com.juanmaav.blueprint.core.step.CreateAccount
import com.juanmaav.blueprint.core.step.SaveAccount
import com.juanmaav.platform.logger.StructuredLogger
import com.juanmaav.platform.saga.StepObserver
import com.juanmaav.platform.saga.saga
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/**
 * Creates an account in the external service and saves its id on the user, as a saga: the remote
 * call and the database cannot share a transaction, so a failure is undone by hand.
 *
 * Each request creates its account under its own key and only ever deletes that one. When two
 * requests overlap, the database decides which account stays: the other request deletes its own
 * and returns the user as linked by the winner. If that delete fails, the answer is still the
 * linked user, and the failure is left in an error log.
 *
 * A user never keeps the id of a deleted account: if the link may be saved it is cleared first, and
 * if that fails the account stays. It can also stay if the process dies mid-way, because the undo
 * lives in memory, or if the other service creates it after it was told to delete it.
 */
@ApplicationScoped
class LinkAccountUseCase(
    private val tx: Transactions,
    private val users: UserRepository,
    private val createAccount: CreateAccount,
    private val saveAccount: SaveAccount,
    private val logger: StructuredLogger,
    private val observer: StepObserver,
) : LinkAccountPort {
    override fun execute(userId: String): User {
        val user = find(userId) ?: throw UserNotFoundException(userId)
        if (user.accountId != null) return user
        return try {
            link(user)
        } catch (e: AccountAlreadyLinkedException) {
            find(userId)?.takeIf { it.accountId != null } ?: throw e
        }
    }

    private fun link(user: User): User =
        saga("link_account", logger, observer) {
            val creation = CreateAccount.Input(UUID.randomUUID(), user)
            val accountId = step(createAccount, creation)
            step(saveAccount, SaveAccount.Input(user.id, accountId) { creation.maybeSaved = true })
        }

    private fun find(userId: String): User? = tx.read { users.findById(userId) }
}
