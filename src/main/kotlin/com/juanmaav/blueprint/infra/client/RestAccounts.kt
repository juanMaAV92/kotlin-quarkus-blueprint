package com.juanmaav.blueprint.infra.client

import com.juanmaav.blueprint.core.domain.Account
import com.juanmaav.blueprint.core.port.output.AccountServiceTimeoutException
import com.juanmaav.blueprint.core.port.output.AccountServiceUnavailableException
import com.juanmaav.blueprint.core.port.output.Accounts
import com.juanmaav.platform.exception.HttpException
import com.juanmaav.platform.logger.StructuredLogger
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.util.UUID

/**
 * [Accounts] over HTTP. Creating and deleting are idempotent by key and reading is safe to repeat,
 * so every call is tried twice (see [IdempotentCalls]). Whatever still fails leaves as a timeout
 * (504) or as unavailable (503): the status of the other service says nothing about the request of
 * our caller.
 *
 * The budget of the HTTP timeouts alone, when creating and undoing are both tried twice, is
 * 4 x (connect + read): 28 s with the default configuration. The waits between retries and the
 * database time of the request come on top.
 */
@ApplicationScoped
class RestAccounts(
    @param:RestClient private val client: AccountClient,
    logger: StructuredLogger,
) : Accounts {
    private val calls = IdempotentCalls(logger, ::AccountServiceTimeoutException, ::AccountServiceUnavailableException)

    override fun create(
        key: UUID,
        email: String,
    ): String {
        val id = calls.write { client.create(key.toString(), AccountRequest(email)) }?.id
        if (id.isNullOrBlank() || id.codePointCount(0, id.length) > MAX_ID_LENGTH) {
            throw AccountServiceUnavailableException(mapOf(IdempotentCalls.ERROR_TYPE to "InvalidAccountId"))
        }
        return id
    }

    override fun deleteByKey(key: UUID) {
        calls.write {
            try {
                client.delete(key.toString())
            } catch (e: HttpException) {
                if (e.httpStatus != NOT_FOUND) throw e
            }
        }
    }

    override fun find(id: String): Account {
        val status = calls.read { client.find(id) }?.status
        if (status.isNullOrBlank()) {
            throw AccountServiceUnavailableException(mapOf(IdempotentCalls.ERROR_TYPE to "InvalidAccount"))
        }
        return Account(id, status)
    }

    private companion object {
        /** As wide as the column, which counts characters (code points). */
        const val MAX_ID_LENGTH = 64
        const val NOT_FOUND = 404
    }
}
