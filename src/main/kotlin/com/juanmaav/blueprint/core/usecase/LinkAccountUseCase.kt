package com.juanmaav.blueprint.core.usecase

import com.juanmaav.blueprint.core.domain.AccountAlreadyLinkedException
import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.domain.UserNotFoundException
import com.juanmaav.blueprint.core.port.input.LinkAccountPort
import com.juanmaav.blueprint.core.port.output.Accounts
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.core.port.output.UserRepository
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
 * A user never keeps the id of a deleted account: the link is cleared first, and if that fails the
 * account stays. It can also stay if the process dies mid-way, because the undo lives in memory.
 */
@ApplicationScoped
class LinkAccountUseCase(
    private val tx: Transactions,
    private val users: UserRepository,
    private val accounts: Accounts,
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

    private fun link(user: User): User {
        // Chosen before the call, so the account can be deleted even if its creation never answered.
        val key = UUID.randomUUID()
        return saga("link_account", logger, observer) {
            // The only undo: it also covers the save, which may fail after its commit.
            val accountId =
                step("create_account", undo = { created: String? -> discard(user.id, created, key) }) {
                    accounts.create(key, user.email)
                }
            step("save_account") { save(user.id, accountId) }
        }
    }

    private fun find(userId: String): User? = tx.read { users.findById(userId) }

    private fun save(
        userId: String,
        accountId: String,
    ): User =
        tx.write {
            val linked = users.linkAccount(userId, accountId)
            val current = users.findById(userId) ?: throw UserNotFoundException(userId)
            if (!linked) throw AccountAlreadyLinkedException(userId)
            current
        }

    /** The order matters: if the link cannot be cleared this throws, and the account is kept. */
    private fun discard(
        userId: String,
        accountId: String?,
        key: UUID,
    ) {
        if (accountId != null) tx.write { users.unlinkAccount(userId, accountId) }
        accounts.deleteByKey(key)
    }
}
