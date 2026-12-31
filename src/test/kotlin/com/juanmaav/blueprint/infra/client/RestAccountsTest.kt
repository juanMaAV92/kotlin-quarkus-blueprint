package com.juanmaav.blueprint.infra.client

import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.port.output.AccountServiceTimeoutException
import com.juanmaav.blueprint.core.port.output.AccountServiceUnavailableException
import com.juanmaav.blueprint.core.step.CreateAccount
import com.juanmaav.blueprint.core.step.SaveAccount
import com.juanmaav.blueprint.core.usecase.LinkAccountUseCase
import com.juanmaav.blueprint.fakes.DirectTransactions
import com.juanmaav.blueprint.fakes.InMemoryUserRepository
import com.juanmaav.blueprint.fakes.RecordingLogger
import com.juanmaav.platform.saga.StepObserver
import io.netty.channel.ConnectTimeoutException
import jakarta.ws.rs.ProcessingException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

/** What needs no server, or a stub one cannot produce on demand; the rest is in `LinkAccountApiTest`. */
class RestAccountsTest {
    private val unreachable =
        object : AccountClient {
            override fun create(
                idempotencyKey: String,
                request: AccountRequest,
            ): AccountResponse = throw ProcessingException(ConnectTimeoutException("connection timed out"))

            override fun delete(key: String) = Unit

            override fun find(id: String): AccountStatusResponse = error("not used")
        }

    @Test
    fun `a connection that times out is a timeout, not a refusal`() {
        val accounts = RestAccounts(unreachable, RecordingLogger())

        assertThrows<AccountServiceTimeoutException> { accounts.create(UUID.randomUUID(), "ana@test.com") }
    }

    /** A service that answers every creation with [id]. */
    private fun answering(id: String) =
        object : AccountClient {
            override fun create(
                idempotencyKey: String,
                request: AccountRequest,
            ) = AccountResponse(id)

            override fun delete(key: String) = Unit

            override fun find(id: String): AccountStatusResponse = error("not used")
        }

    // The column counts characters, not UTF-16 units: one emoji is one of its 64.
    @Test
    fun `an account id of 64 characters fits, however many UTF-16 units they take`() {
        val id = "😀".repeat(64)
        val accounts = RestAccounts(answering(id), RecordingLogger())

        assertEquals(id, accounts.create(UUID.randomUUID(), "ana@test.com"))
    }

    @Test
    fun `an account id of 65 characters is an unusable answer`() {
        val accounts = RestAccounts(answering("😀".repeat(65)), RecordingLogger())

        assertThrows<AccountServiceUnavailableException> { accounts.create(UUID.randomUUID(), "ana@test.com") }
    }

    /** What the REST client throws when its thread is interrupted while waiting: it also clears the flag. */
    private fun interrupted() = ProcessingException(InterruptedException())

    // Only the reads are cancelled by a sibling. Linking keeps treating this as a failed call.
    @Test
    fun `an interrupted create is a mapped error, and the account is still deleted`() {
        val created = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val client =
            object : AccountClient {
                override fun create(
                    idempotencyKey: String,
                    request: AccountRequest,
                ): AccountResponse {
                    created.add(idempotencyKey)
                    throw interrupted()
                }

                override fun delete(key: String) {
                    deleted.add(key)
                }

                override fun find(id: String): AccountStatusResponse = error("not used")
            }
        val users = InMemoryUserRepository()
        val user = users.insert(User.create("Ana", "ana@test.com", 30))
        val logger = RecordingLogger()
        val tx = DirectTransactions()
        val create = CreateAccount(tx, users, RestAccounts(client, logger), logger)
        val link = LinkAccountUseCase(tx, users, create, SaveAccount(tx, users), logger, StepObserver.NONE)

        assertThrows<AccountServiceUnavailableException> { link.execute(user.id) }

        assertEquals(listOf(created.first()), deleted)
    }

    @Test
    fun `an interrupted compensating delete is retried`() {
        var deletes = 0
        val client =
            object : AccountClient {
                override fun create(
                    idempotencyKey: String,
                    request: AccountRequest,
                ): AccountResponse = error("not used")

                override fun delete(key: String) {
                    if (++deletes == 1) throw interrupted()
                }

                override fun find(id: String): AccountStatusResponse = error("not used")
            }

        RestAccounts(client, RecordingLogger()).deleteByKey(UUID.randomUUID())

        assertEquals(2, deletes)
    }
}
