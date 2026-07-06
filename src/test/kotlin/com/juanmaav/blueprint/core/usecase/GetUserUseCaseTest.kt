package com.juanmaav.blueprint.core.usecase

import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.domain.UserNotFoundException
import com.juanmaav.blueprint.infra.persistence.InMemoryUserRepository
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class GetUserUseCaseTest {
    private val repository = InMemoryUserRepository()
    private val useCase = GetUserUseCase(repository)

    @Test
    fun `should return user when it exists`() =
        runTest {
            val saved = repository.save(User(name = "Ada", email = "ada@test.com", age = 30))

            val result = useCase.execute(saved.id!!)

            assertEquals(saved.id, result.id)
            assertEquals("Ada", result.name)
        }

    @Test
    fun `should throw domain exception when user is missing`() =
        runTest {
            val ex =
                assertThrows<UserNotFoundException> {
                    useCase.execute("does-not-exist")
                }

            assertEquals("USER_NOT_FOUND", ex.code)
            assertEquals("does-not-exist", ex.details["userId"])
        }
}
