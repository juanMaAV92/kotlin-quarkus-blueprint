package com.juanmaav.blueprint.infra.audit

import com.juanmaav.blueprint.core.domain.UserCreated
import com.juanmaav.blueprint.core.port.output.Delivery
import com.juanmaav.blueprint.core.port.output.EventHandler
import com.juanmaav.platform.logger.StructuredLogger
import jakarta.enterprise.context.ApplicationScoped

/**
 * Leaves the audit line of a created user: who, never their name or email. A line may appear
 * twice (delivery is at least once): `delivery_id` tells a repetition from a second event.
 */
@ApplicationScoped
class UserCreatedAuditHandler(
    private val logger: StructuredLogger,
) : EventHandler<UserCreated> {
    override val name = "audit-user-created"
    override val event = UserCreated::class

    override fun handle(
        event: UserCreated,
        delivery: Delivery,
    ) {
        logger.info("audit", "User created", mapOf("user_id" to event.id, "delivery_id" to delivery.id.toString()))
    }
}
