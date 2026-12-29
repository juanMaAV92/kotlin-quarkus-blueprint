package com.juanmaav.blueprint.api.dto

data class ProfileAccountResponse(
    val id: String,
    val status: String,
)

data class ProfilePreferencesResponse(
    val email: Boolean,
    val push: Boolean,
)

/** [account] is null while the user has no linked account. */
data class UserProfileResponse(
    val user: UserResponse,
    val account: ProfileAccountResponse?,
    val preferences: ProfilePreferencesResponse,
)
