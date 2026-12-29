package com.juanmaav.blueprint.core.port.output

import com.juanmaav.blueprint.core.domain.Preferences
import com.juanmaav.platform.exception.ErrorKind
import com.juanmaav.platform.exception.PlatformException

/**
 * The preferences kept by the external notification service. The call is remote, so never inside a
 * [Transactions] block, and it fails with [NotificationServiceTimeoutException] or
 * [NotificationServiceUnavailableException] once retrying is over.
 */
interface NotificationPreferences {
    /** If the thread is interrupted, as Parallel does when a sibling fails, it stops with [InterruptedException]. */
    fun of(userId: String): Preferences
}

class NotificationServiceTimeoutException(
    details: Map<String, Any> = emptyMap(),
) : PlatformException(
        code = "NOTIFICATION_SERVICE_TIMEOUT",
        messages = listOf("The notification service did not answer in time"),
        kind = ErrorKind.TIMEOUT,
        details = details,
    )

class NotificationServiceUnavailableException(
    details: Map<String, Any> = emptyMap(),
) : PlatformException(
        code = "NOTIFICATION_SERVICE_UNAVAILABLE",
        messages = listOf("The notification service is not available, try again later"),
        kind = ErrorKind.UNAVAILABLE,
        details = details,
    )
