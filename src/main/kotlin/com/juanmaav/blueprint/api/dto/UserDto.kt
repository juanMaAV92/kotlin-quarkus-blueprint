package com.juanmaav.blueprint.api.dto

data class CreateUserRequest(
    val name: String,
    val email: String,
    val age: Int,
)

/** [version] is optional: when present it must match the current one, otherwise 409. */
data class UpdateUserRequest(
    val name: String,
    val email: String,
    val age: Int,
    val version: Long? = null,
)

data class UserResponse(
    val id: String,
    val name: String,
    val email: String,
    val version: Long,
    val accountId: String?,
)

data class PagedUsersResponse(
    val users: List<UserResponse>,
    val page: Int,
    val limit: Int,
    val total: Long,
)
