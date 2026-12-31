package com.juanmaav.blueprint.api.dto

import org.eclipse.microprofile.openapi.annotations.media.Schema

/** The fields are nullable so that a missing one is rejected by the rules, with all that is wrong at once; [Schema] tells the clients. */
data class CreateUserRequest(
    @field:Schema(required = true, nullable = false)
    val name: String? = null,
    @field:Schema(required = true, nullable = false)
    val email: String? = null,
    @field:Schema(required = true, nullable = false)
    val age: Int? = null,
)

/** [version] is optional: when present it must match the current one, otherwise 409. */
data class UpdateUserRequest(
    @field:Schema(required = true, nullable = false)
    val name: String? = null,
    @field:Schema(required = true, nullable = false)
    val email: String? = null,
    @field:Schema(required = true, nullable = false)
    val age: Int? = null,
    val version: Long? = null,
)

data class UserResponse(
    val id: String,
    val name: String,
    val email: String,
    val version: Long,
    val accountId: String?,
)

/** One page of any list. */
data class PageResponse<T>(
    val data: List<T>,
    val meta: PageMeta,
)

data class PageMeta(
    val total: Long,
    val page: Int,
    val limit: Int,
    val lastPage: Long,
)
