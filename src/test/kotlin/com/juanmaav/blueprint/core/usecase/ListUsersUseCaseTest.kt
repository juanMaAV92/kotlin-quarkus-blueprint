package com.juanmaav.blueprint.core.usecase

import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.fakes.DirectTransactions
import com.juanmaav.blueprint.fakes.InMemoryUserRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ListUsersUseCaseTest {
    private val repository = InMemoryUserRepository()
    private val useCase = ListUsersUseCase(DirectTransactions(), repository)

    @Test
    fun `should return empty page when there are no users`() {
        val page = useCase.execute(1, 10)

        assertTrue(page.items.isEmpty())
        assertEquals(0, page.total)
    }

    @Test
    fun `should paginate results`() {
        repeat(3) { i -> repository.insert(User.create(name = "User $i", email = "u$i@test.com", age = 20 + i)) }

        assertEquals(2, useCase.execute(1, 2).items.size)
        assertEquals(1, useCase.execute(2, 2).items.size)
        assertEquals(3, useCase.execute(2, 2).total)
    }
}
