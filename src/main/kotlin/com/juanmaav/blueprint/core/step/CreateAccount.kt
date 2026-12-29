package com.juanmaav.blueprint.core.step

import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.port.output.Accounts
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.core.port.output.UserRepository
import com.juanmaav.platform.saga.UndoableStep
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/** Creates the account of a user in the external service and returns its id. */
@ApplicationScoped
class CreateAccount(
    private val tx: Transactions,
    private val users: UserRepository,
    private val accounts: Accounts,
) : UndoableStep<CreateAccount.Input, String> {
    /** [key] is chosen by the caller, so the account can be deleted even if its creation never answered. */
    data class Input(
        val key: UUID,
        val user: User,
    )

    override val name = "create_account"

    override fun run(input: Input): String = accounts.create(input.key, input.user.email)

    /**
     * Also covers [SaveAccount], which may fail after its commit. The order matters: if the link
     * cannot be cleared this throws, and the account is kept.
     */
    override fun undo(
        input: Input,
        output: String?,
    ) {
        if (output != null) tx.write { users.unlinkAccount(input.user.id, output) }
        accounts.deleteByKey(input.key)
    }
}
