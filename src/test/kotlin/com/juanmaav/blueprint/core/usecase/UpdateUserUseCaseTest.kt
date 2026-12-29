package com.juanmaav.blueprint.core.usecase

import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.domain.UserNotFoundException
import com.juanmaav.blueprint.core.domain.UserUpdated
import com.juanmaav.blueprint.core.domain.UserVersionConflictException
import com.juanmaav.blueprint.core.port.input.UserChanges
import com.juanmaav.blueprint.fakes.DirectTransactions
import com.juanmaav.blueprint.fakes.InMemoryUserRepository
import com.juanmaav.blueprint.fakes.RecordingEvents
import com.juanmaav.platform.exception.ErrorKind
import com.juanmaav.platform.exception.PlatformException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class UpdateUserUseCaseTest {
    private val repository = InMemoryUserRepository()
    private val events = RecordingEvents()
    private val useCase = UpdateUserUseCase(DirectTransactions(), repository, events)

    private fun existing(): User = repository.insert(User.create("Ana", "ana@test.com", 30))

    private val changes = UserChanges(name = "Ana María", email = "ana@test.com", age = 31)

    @Test
    fun `without version the last write wins`() {
        val user = existing()
        val updated = useCase.execute(user.id, changes, expectedVersion = null)
        assertEquals("Ana María", updated.name)
        assertEquals(1L, updated.version)
    }

    @Test
    fun `with the current version it updates`() {
        val user = existing()
        assertEquals(1L, useCase.execute(user.id, changes, expectedVersion = 0).version)
    }

    @Test
    fun `publishes UserUpdated with the new version`() {
        val user = existing()

        useCase.execute(user.id, changes, expectedVersion = null)

        assertEquals(listOf(UserUpdated(id = user.id, version = 1)), events.published)
    }

    @Test
    fun `with a stale version it is a conflict`() {
        val user = existing()
        useCase.execute(user.id, changes, expectedVersion = 0)
        val ex = assertThrows<UserVersionConflictException> { useCase.execute(user.id, changes, expectedVersion = 0) }
        assertEquals(ErrorKind.CONFLICT, ex.kind)
        assertEquals("USER_VERSION_CONFLICT", ex.code)
        assertEquals(1, events.published.size, "only the edit that went through")
    }

    @Test
    fun `validation runs before the version check`() {
        val user = existing()
        val ex =
            assertThrows<PlatformException> {
                useCase.execute(user.id, changes.copy(age = 10), expectedVersion = 99)
            }
        assertEquals("VALIDATION_FAILED", ex.code)
    }

    @Test
    fun `unknown user is not found`() {
        assertThrows<UserNotFoundException> { useCase.execute("missing", changes, expectedVersion = null) }
    }
}
