package com.juanmaav.blueprint.core.domain

import java.util.Locale
import java.util.UUID

/**
 * [id] is assigned by the domain before persisting, so creating is idempotent by id.
 * [version] is null until the user is persisted.
 * [email] is unique; the use cases that save it first put it in the form [normalizeEmail] gives.
 */
data class User(
    val id: String,
    val name: String,
    val email: String,
    val age: Int,
    val version: Long? = null,
    val accountId: String? = null,
) {
    /** Fails when the caller started from a version that is no longer the current one; null skips the check. */
    fun requireVersion(expected: Long?) {
        if (expected != null && expected != version) throw UserVersionConflictException(id, expected, version)
    }

    companion object {
        fun create(
            name: String,
            email: String,
            age: Int,
        ): User = User(id = UUID.randomUUID().toString(), name = name, email = email, age = age)

        /** The one form an email is validated, compared and stored in: two spellings are one email. */
        fun normalizeEmail(email: String): String = email.trim().lowercase(Locale.ROOT)
    }
}
