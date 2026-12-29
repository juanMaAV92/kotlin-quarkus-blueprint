package com.juanmaav.blueprint.core.usecase

import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.domain.UserCreated
import com.juanmaav.blueprint.fakes.DirectTransactions
import com.juanmaav.blueprint.fakes.InMemoryUserRepository
import com.juanmaav.blueprint.fakes.RecordingEvents
import com.juanmaav.platform.exception.PlatformException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class CreateUserUseCaseTest {
    private val repository = InMemoryUserRepository()
    private val events = RecordingEvents()
    private val useCase = CreateUserUseCase(DirectTransactions(), repository, events)

    @Test
    fun `should create user successfully`() {
        val user = User.create(name = "Juan", email = "juan@test.com", age = 25)

        val result = useCase.execute(user)

        assertEquals(user.id, result.id)
        assertEquals(0L, result.version)
        assertEquals(result, repository.findById(user.id))
    }

    @Test
    fun `publishes UserCreated with the stored data`() {
        val user = User.create(name = "Ana", email = "ana@x.com", age = 25).copy(email = "  Ana@X.com ")

        useCase.execute(user)

        assertEquals(listOf(UserCreated(id = user.id, name = "Ana", email = "ana@x.com")), events.published)
        assertEquals(emptyList<Any>(), events.notified)
    }

    @Test
    fun `normalizes the email of a user however it was built`() {
        val user = User.create(name = "Ana", email = "ana@x.com", age = 25).copy(email = "  Ana@X.com ")

        val result = useCase.execute(user)

        assertEquals("ana@x.com", result.email)
        assertEquals("ana@x.com", repository.findById(user.id)?.email)
    }

    @Test
    fun `should fail when validation fails and not persist`() {
        val user = User.create(name = "", email = "invalid", age = 15)

        val ex = assertThrows<PlatformException> { useCase.execute(user) }

        assertEquals("VALIDATION_FAILED", ex.code)
        assertNull(repository.findById(user.id))
        assertEquals(emptyList<Any>(), events.published)
    }
}
