package com.juanmaav.blueprint.core.domain

/** The account of a user, as the external account service knows it. */
data class Account(
    val id: String,
    val status: String,
)

/** Through which channels the user wants to be notified. */
data class Preferences(
    val email: Boolean,
    val push: Boolean,
)

/** A user with what other services know about them. [account] is null while none is linked. */
data class UserProfile(
    val user: User,
    val account: Account?,
    val preferences: Preferences,
)
