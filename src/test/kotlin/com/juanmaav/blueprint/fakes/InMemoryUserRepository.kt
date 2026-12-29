package com.juanmaav.blueprint.fakes

import com.juanmaav.blueprint.core.domain.Page
import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.port.output.UserRepository
import java.util.concurrent.ConcurrentHashMap

/** Test fake of [UserRepository]. Plain class on purpose: not a CDI bean. */
class InMemoryUserRepository : UserRepository {
    private val store = ConcurrentHashMap<String, User>()

    override fun insert(user: User): User = user.copy(version = 0).also { store[it.id] = it }

    override fun update(user: User): User {
        val current = store[user.id] ?: error("missing ${user.id}")
        return user.copy(version = (current.version ?: 0) + 1).also { store[it.id] = it }
    }

    override fun findById(id: String): User? = store[id]

    override fun linkAccount(
        id: String,
        accountId: String,
    ): Boolean {
        var linked = false
        store.computeIfPresent(id) { _, user ->
            if (user.accountId != null) return@computeIfPresent user
            linked = true
            user.withAccount(accountId)
        }
        return linked
    }

    override fun unlinkAccount(
        id: String,
        accountId: String,
    ) {
        store.computeIfPresent(id) { _, user -> if (user.accountId == accountId) user.withAccount(null) else user }
    }

    private fun User.withAccount(accountId: String?) = copy(accountId = accountId, version = (version ?: 0) + 1)

    override fun findAll(
        page: Int,
        limit: Int,
    ): Page<User> {
        val safePage = page.coerceAtLeast(1)
        val safeLimit = limit.coerceIn(1, 100)
        val all = store.values.sortedBy { it.id }
        val items = all.drop((safePage - 1) * safeLimit).take(safeLimit)
        return Page(items = items, page = safePage, limit = safeLimit, total = all.size.toLong())
    }
}
