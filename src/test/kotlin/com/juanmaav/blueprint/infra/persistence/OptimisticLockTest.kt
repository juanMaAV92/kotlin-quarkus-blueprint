package com.juanmaav.blueprint.infra.persistence

import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.domain.UserVersionConflictException
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.core.port.output.UserRepository
import com.juanmaav.blueprint.fakes.uniqueEmail
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.concurrent.thread

/** The concurrent case without a version from the client: @Version still protects it. */
@QuarkusTest
class OptimisticLockTest {
    @Inject
    lateinit var repository: UserRepository

    @Inject
    lateinit var tx: Transactions

    @Test
    fun `a write committed by another transaction in between is a conflict`() {
        val user = User.create("Ana", uniqueEmail("ana"), 30)
        tx.write { repository.insert(user) }

        val e =
            assertThrows<UserVersionConflictException> {
                tx.write {
                    val loaded = repository.findById(user.id)!!
                    // Another transaction commits first. A nested write would join this one, so it
                    // runs on its own thread, where no transaction is active.
                    thread { tx.write { repository.update(loaded.copy(name = "B")) } }.join()
                    repository.update(loaded.copy(name = "A"))
                }
            }
        // Detected at flush time: the version we started from, no currentVersion (not re-read).
        assertEquals(mapOf("user_id" to user.id, "expected_version" to 0L), e.details)
        assertEquals("B", tx.read { repository.findById(user.id)!!.name })
    }
}
