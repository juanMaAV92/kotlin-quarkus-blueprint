package com.juanmaav.blueprint.infra.persistence

import com.juanmaav.blueprint.core.domain.User
import java.util.UUID

internal fun UserEntity.toDomain(): User =
    User(
        id = checkNotNull(id).toString(),
        name = name,
        email = email,
        age = age,
        version = version,
        accountId = accountId,
    )

internal fun User.toNewEntity(): UserEntity {
    val user = this
    return UserEntity().apply {
        id = UUID.fromString(user.id)
        name = user.name
        email = user.email
        age = user.age
        accountId = user.accountId
    }
}

/** Only the usual way to write a UUID: `fromString` also accepts shorter ones. */
internal fun parseId(id: String): UUID? =
    runCatching { UUID.fromString(id) }.getOrNull()?.takeIf { it.toString().equals(id, ignoreCase = true) }
