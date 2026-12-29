package com.juanmaav.blueprint.infra.client

import com.juanmaav.blueprint.core.domain.UserCreated
import com.juanmaav.blueprint.core.port.output.Delivery
import com.juanmaav.blueprint.core.port.output.EventHandler
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.rest.client.inject.RestClient

/**
 * Asks the notification service for the welcome email of a new user. No retry here: a failure
 * goes back to the outbox, which tries again later. The delivery id is the same on every attempt,
 * so the service can tell a repetition from a new email.
 */
@ApplicationScoped
class WelcomeEmailHandler(
    @param:RestClient private val client: NotificationClient,
) : EventHandler<UserCreated> {
    override val name = "welcome-email"
    override val event = UserCreated::class

    override fun handle(
        event: UserCreated,
        delivery: Delivery,
    ) {
        client.send(
            idempotencyKey = delivery.id.toString(),
            request = NotificationRequest(template = "welcome", recipient = event.email, data = mapOf("name" to event.name)),
        )
    }
}
