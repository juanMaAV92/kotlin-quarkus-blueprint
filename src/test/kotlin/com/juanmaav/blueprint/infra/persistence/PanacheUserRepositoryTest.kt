package com.juanmaav.blueprint.infra.persistence

import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.domain.UserVersionConflictException
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.core.port.output.UserRepository
import com.juanmaav.blueprint.fakes.uniqueEmail
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID
import kotlin.concurrent.thread

@QuarkusTest
class PanacheUserRepositoryTest {
    @Inject
    lateinit var repository: UserRepository

    @Inject
    lateinit var tx: Transactions

    @Inject
    lateinit var jpa: UserJpaRepository

    private fun inserted(): User {
        val user = User.create("Ada", uniqueEmail("ada"), 30)
        return tx.write { repository.insert(user) }
    }

    private fun reload(user: User): User = checkNotNull(tx.read { repository.findById(user.id) })

    @Test
    fun `linking sets the account and the version only, and only once`() {
        val user = inserted()

        assertTrue(tx.write { repository.linkAccount(user.id, "account-1") })
        assertFalse(tx.write { repository.linkAccount(user.id, "account-2") })

        assertEquals(user.copy(accountId = "account-1", version = 1), reload(user))
    }

    @Test
    fun `linking keeps an edit committed after the user was read`() {
        val user = inserted()

        val linked =
            tx.write {
                // Another transaction commits first, on its own thread: a nested write would join this one.
                thread { tx.write { repository.update(user.copy(name = "Ada Lovelace")) } }.join()
                repository.linkAccount(user.id, "account-1")
            }

        assertTrue(linked)
        assertEquals(user.copy(name = "Ada Lovelace", accountId = "account-1", version = 2), reload(user))
    }

    @Test
    fun `unlinking clears the given account and no other`() {
        val user = inserted()
        tx.write { repository.linkAccount(user.id, "account-1") }

        tx.write { repository.unlinkAccount(user.id, "account-2") }
        assertEquals(user.copy(accountId = "account-1", version = 1), reload(user))

        tx.write { repository.unlinkAccount(user.id, "account-1") }
        assertEquals(user.copy(version = 2), reload(user))
    }

    @Test
    fun `insert then find returns the domain user with version 0`() {
        val user = User.create("Ada", uniqueEmail("ada"), 30)
        tx.write { repository.insert(user) }

        val found = tx.read { repository.findById(user.id) }

        assertEquals(user.copy(version = 0), found)
    }

    @Test
    fun `find with a non-uuid id returns null`() {
        assertNull(tx.read { repository.findById("not-a-uuid") })
        assertNull(parseId("1-1-1-1-1"))
    }

    @Test
    fun `findAll clamps page and limit`() {
        val page = tx.read { repository.findAll(page = 0, limit = 1000) }
        assertEquals(1, page.page)
        assertEquals(100, page.limit)
    }

    @Test
    fun `a write that only loads issues no update, even if the entity is touched`() {
        val user = User.create("Ada", uniqueEmail("ada"), 30)
        tx.write { repository.insert(user) }

        tx.write {
            val loaded = repository.findById(user.id)!!
            loaded.copy(name = "domain copy, never saved")
            // A dirty managed entity without calling update(): read-only by default, so no UPDATE.
            jpa.findById(UUID.fromString(user.id))!!.name = "mutated"
        }

        assertEquals(user.copy(version = 0), tx.read { repository.findById(user.id) })
    }

    @Test
    fun `update saves the changes and bumps the version`() {
        val user = User.create("Ada", uniqueEmail("ada"), 30)
        val inserted = tx.write { repository.insert(user) }

        val updated = tx.write { repository.update(inserted.copy(name = "Ada L.")) }

        assertEquals(1L, updated.version)
        assertEquals(updated, tx.read { repository.findById(user.id) })
    }

    @Test
    fun `update with a stale version is a conflict with both versions`() {
        val user = User.create("Ada", uniqueEmail("ada"), 30)
        val inserted = tx.write { repository.insert(user) }
        tx.write { repository.update(inserted.copy(name = "Ada L.")) }

        val e =
            assertThrows<UserVersionConflictException> {
                tx.write { repository.update(inserted.copy(name = "stale")) }
            }

        assertEquals(mapOf("user_id" to user.id, "expected_version" to 0L, "current_version" to 1L), e.details)
        assertEquals("Ada L.", tx.read { repository.findById(user.id)!!.name })
    }
}
