package com.juanmaav.blueprint.core.step

import com.juanmaav.blueprint.core.domain.AccountAlreadyLinkedException
import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.domain.UserNotFoundException
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.core.port.output.UserRepository
import com.juanmaav.platform.saga.Step
import jakarta.enterprise.context.ApplicationScoped

/** Saves the id of the account on the user, unless another request already saved one. Undone by [CreateAccount]. */
@ApplicationScoped
class SaveAccount(
    private val tx: Transactions,
    private val users: UserRepository,
) : Step<SaveAccount.Input, User> {
    data class Input(
        val userId: String,
        val accountId: String,
        /** Runs when all that is left is the commit, whose answer can be lost. */
        val beforeCommit: () -> Unit,
    )

    override val name = "save_account"

    override fun run(input: Input): User =
        tx.write {
            val linked = users.linkAccount(input.userId, input.accountId)
            val current = users.findById(input.userId) ?: throw UserNotFoundException(input.userId)
            if (!linked) throw AccountAlreadyLinkedException(input.userId)
            input.beforeCommit()
            current
        }
}
