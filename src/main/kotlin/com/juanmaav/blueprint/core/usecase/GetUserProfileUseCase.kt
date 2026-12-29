package com.juanmaav.blueprint.core.usecase

import com.juanmaav.blueprint.core.domain.UserNotFoundException
import com.juanmaav.blueprint.core.domain.UserProfile
import com.juanmaav.blueprint.core.port.input.GetUserProfilePort
import com.juanmaav.blueprint.core.port.output.Accounts
import com.juanmaav.blueprint.core.port.output.NotificationPreferences
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.core.port.output.UserRepository
import com.juanmaav.platform.concurrent.Parallel
import jakarta.enterprise.context.ApplicationScoped

/**
 * Reads the user and then asks both external services at once, outside the transaction. The profile
 * is whole or nothing: the first call to fail cancels the other and its failure is the answer.
 */
@ApplicationScoped
class GetUserProfileUseCase(
    private val tx: Transactions,
    private val users: UserRepository,
    private val accounts: Accounts,
    private val notifications: NotificationPreferences,
    private val parallel: Parallel,
) : GetUserProfilePort {
    override fun execute(userId: String): UserProfile {
        val user = tx.read { users.findById(userId) } ?: throw UserNotFoundException(userId)
        val (account, preferences) =
            parallel.both(
                { user.accountId?.let(accounts::find) },
                { notifications.of(user.id) },
            )
        return UserProfile(user, account, preferences)
    }
}
