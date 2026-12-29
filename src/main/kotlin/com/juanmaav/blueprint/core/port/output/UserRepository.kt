package com.juanmaav.blueprint.core.port.output

import com.juanmaav.blueprint.core.domain.Page
import com.juanmaav.blueprint.core.domain.User

/**
 * Output port for user persistence. Must be called inside a [Transactions] block.
 *
 * After `UserEmailTakenException` the transaction is dead: the database already rejected a
 * statement, so the block can only end. Catch it outside the [Transactions] block, never inside
 * to carry on with other work.
 */
interface UserRepository {
    /** Fails with `UserEmailTakenException` when another user has that email. */
    fun insert(user: User): User

    /**
     * Saves the changes of an existing user. Fails with a version conflict when [User.version]
     * is not the stored one (a user loaded in an earlier transaction) or on a concurrent write
     * committed between the load and this save (that case carries no `currentVersion`).
     * Fails with `UserEmailTakenException` when another user has the new email.
     */
    fun update(user: User): User

    /**
     * Sets the account of a user that has none, in one conditional statement: it moves the version
     * and leaves the rest of the row alone, so a concurrent edit of the profile cannot make it
     * fail. False when the user already has an account, or does not exist. A user loaded earlier
     * in the same block is not refreshed.
     */
    fun linkAccount(
        id: String,
        accountId: String,
    ): Boolean

    /** Removes the account of the user only if it is still [accountId]; same rules as [linkAccount]. */
    fun unlinkAccount(
        id: String,
        accountId: String,
    )

    /** Returns the user, or null when no record matches (including ids that are not valid). */
    fun findById(id: String): User?

    /** Returns a page of users plus the total count; page >= 1, limit in 1..100. */
    fun findAll(
        page: Int,
        limit: Int,
    ): Page<User>
}
