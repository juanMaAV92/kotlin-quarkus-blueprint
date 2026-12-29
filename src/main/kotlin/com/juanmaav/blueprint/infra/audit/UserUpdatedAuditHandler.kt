package com.juanmaav.blueprint.infra.audit

import com.juanmaav.blueprint.core.domain.UserUpdated
import com.juanmaav.blueprint.core.port.output.Delivery
import com.juanmaav.blueprint.core.port.output.EventHandler
import com.juanmaav.platform.logger.StructuredLogger
import jakarta.enterprise.context.ApplicationScoped

/** Leaves the audit line of an edited user. See [UserCreatedAuditHandler] about repeated lines. */
@ApplicationScoped
class UserUpdatedAuditHandler(
    private val logger: StructuredLogger,
) : EventHandler<UserUpdated> {
    override val name = "audit-user-updated"
    override val event = UserUpdated::class

    override fun handle(
        event: UserUpdated,
        delivery: Delivery,
    ) {
        logger.info(
            "audit",
            "User updated",
            mapOf("user_id" to event.id, "user_version" to event.version, "delivery_id" to delivery.id.toString()),
        )
    }
}
