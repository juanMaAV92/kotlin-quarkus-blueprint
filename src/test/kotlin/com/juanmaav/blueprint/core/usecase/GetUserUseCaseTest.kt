package com.juanmaav.blueprint.core.usecase

import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.domain.UserNotFoundException
import com.juanmaav.blueprint.fakes.DirectTransactions
import com.juanmaav.blueprint.fakes.InMemoryUserRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class GetUserUseCaseTest {
    private val repository = InMemoryUserRepository()
    private val useCase = GetUserUseCase(DirectTransactions(), repository)

    @Test
    fun `should return user when it exists`() {
        val saved = repository.insert(User.create(name = "Ada", email = "ada@test.com", age = 30))

        val result = useCase.execute(saved.id)

        assertEquals(saved, result)
    }

    @Test
    fun `should throw domain exception when user is missing`() {
        val ex = assertThrows<UserNotFoundException> { useCase.execute("does-not-exist") }

        assertEquals("USER_NOT_FOUND", ex.code)
        assertEquals("does-not-exist", ex.details["user_id"])
    }
}
