package com.juanmaav.blueprint.infra.client

import com.juanmaav.blueprint.core.domain.Preferences
import com.juanmaav.blueprint.core.port.output.NotificationPreferences
import com.juanmaav.blueprint.core.port.output.NotificationServiceTimeoutException
import com.juanmaav.blueprint.core.port.output.NotificationServiceUnavailableException
import com.juanmaav.platform.logger.StructuredLogger
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.rest.client.inject.RestClient

/** [NotificationPreferences] over HTTP. Reading is safe to repeat: see [IdempotentCalls]. */
@ApplicationScoped
class RestNotificationPreferences(
    @param:RestClient private val client: NotificationClient,
    logger: StructuredLogger,
) : NotificationPreferences {
    private val calls = IdempotentCalls(logger, ::NotificationServiceTimeoutException, ::NotificationServiceUnavailableException)

    override fun of(userId: String): Preferences {
        val response = calls.read { client.preferences(userId) }
        val email = response?.email
        val push = response?.push
        // A missing value is not a "no": the answer is unusable.
        if (email == null || push == null) {
            throw NotificationServiceUnavailableException(mapOf(IdempotentCalls.ERROR_TYPE to "InvalidPreferences"))
        }
        return Preferences(email = email, push = push)
    }
}
