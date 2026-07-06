package com.juanmaav.blueprint.core.usecase

import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.port.input.CreateUserPort
import com.juanmaav.blueprint.core.usecase.context.UserContext
import com.juanmaav.blueprint.core.usecase.steps.AuditLogStep
import com.juanmaav.blueprint.core.usecase.steps.IndexSearchStep
import com.juanmaav.blueprint.core.usecase.steps.PersistUserStep
import com.juanmaav.blueprint.core.usecase.steps.ValidationStep
import com.juanmaav.blueprint.core.usecase.steps.WelcomeEmailStep
import com.juanmaav.platform.flow.dsl.flow
import com.juanmaav.platform.logger.StructuredLogger
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CoroutineScope

@ApplicationScoped
open class CreateUserUseCase(
    private val logger: StructuredLogger,
    @BackgroundScope private val applicationScope: CoroutineScope,
    private val validationStep: ValidationStep,
    private val persistUserStep: PersistUserStep,
    private val auditLogStep: AuditLogStep,
    private val indexSearchStep: IndexSearchStep,
    private val welcomeEmailStep: WelcomeEmailStep,
) : CreateUserPort {
    override suspend fun execute(user: User): User {
        val context = UserContext(user)

        // asyncScope: the welcome email is true fire-and-forget — the response
        // doesn't wait for it and it survives the request lifecycle.
        return flow(context, logger, asyncScope = applicationScope) {
            step(validationStep)
            step(persistUserStep)

            parallel {
                step(auditLogStep)
                step(indexSearchStep)
            }

            asyncStep(welcomeEmailStep)
        }.persistedUser!!
    }
}
