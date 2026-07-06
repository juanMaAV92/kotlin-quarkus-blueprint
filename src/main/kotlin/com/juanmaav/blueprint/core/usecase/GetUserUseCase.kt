package com.juanmaav.blueprint.core.usecase

import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.domain.UserNotFoundException
import com.juanmaav.blueprint.core.port.input.GetUserPort
import com.juanmaav.blueprint.core.port.output.UserRepository
import jakarta.enterprise.context.ApplicationScoped

/**
 * Reads a single user. A simple query — no saga needed (orchestration is only
 * justified for the multi-step create flow). Throws a domain exception; the
 * api layer decides the HTTP status.
 */
@ApplicationScoped
open class GetUserUseCase(
    private val repository: UserRepository,
) : GetUserPort {
    override suspend fun execute(id: String): User = repository.findById(id) ?: throw UserNotFoundException(id)
}
