package com.juanmaav.blueprint.core.port.output

import com.juanmaav.blueprint.core.domain.Account
import com.juanmaav.platform.exception.ErrorKind
import com.juanmaav.platform.exception.PlatformException
import java.util.UUID

/**
 * The external account service. Its calls are remote, so never inside a [Transactions] block, and
 * they fail with [AccountServiceTimeoutException] or [AccountServiceUnavailableException] once
 * retrying is over. A failed call may still have been applied.
 *
 * What the service must guarantee: once a key is deleted, later creations with it are rejected.
 * Without that, a creation that finishes after the delete leaves an account nobody knows about.
 *
 * The failures carry no cause, and [PlatformException.details] only the type of the original error
 * and the status of the response: client errors can quote the response, and so the email.
 */
interface Accounts {
    /** Creates an account and returns its id. Idempotent by [key]: repeating it creates nothing new. */
    fun create(
        key: UUID,
        email: String,
    ): String

    /** Deletes the account created with [key]. Deleting one that does not exist is not an error. */
    fun deleteByKey(key: UUID)

    /**
     * The account with [id]. One the service does not know fails as unavailable. If the thread is
     * interrupted, as Parallel does when a sibling fails, it stops with [InterruptedException].
     */
    fun find(id: String): Account
}

class AccountServiceTimeoutException(
    details: Map<String, Any> = emptyMap(),
) : PlatformException(
        code = "ACCOUNT_SERVICE_TIMEOUT",
        messages = listOf("The account service did not answer in time"),
        kind = ErrorKind.TIMEOUT,
        details = details,
    )

class AccountServiceUnavailableException(
    details: Map<String, Any> = emptyMap(),
) : PlatformException(
        code = "ACCOUNT_SERVICE_UNAVAILABLE",
        messages = listOf("The account service is not available, try again later"),
        kind = ErrorKind.UNAVAILABLE,
        details = details,
    )
