package com.juanmaav.blueprint.core.usecase

import com.juanmaav.blueprint.core.domain.AccountAlreadyLinkedException
import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.domain.UserNotFoundException
import com.juanmaav.blueprint.core.port.output.AccountServiceTimeoutException
import com.juanmaav.blueprint.core.port.output.AccountServiceUnavailableException
import com.juanmaav.blueprint.core.port.output.Accounts
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.core.port.output.UserRepository
import com.juanmaav.blueprint.core.step.CreateAccount
import com.juanmaav.blueprint.core.step.SaveAccount
import com.juanmaav.blueprint.fakes.DirectTransactions
import com.juanmaav.blueprint.fakes.InMemoryUserRepository
import com.juanmaav.blueprint.fakes.RecordingLogger
import com.juanmaav.blueprint.infra.config.OtelStepObserver
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

class LinkAccountUseCaseTest {
    private val repository = InMemoryUserRepository()
    private val accounts = FakeAccounts()
    private val logger = RecordingLogger()
    private val spans = RecordingSpans()
    private val observer =
        OtelStepObserver(
            SdkTracerProvider
                .builder()
                .addSpanProcessor(SimpleSpanProcessor.create(spans))
                .build()
                .get("test"),
        )

    private fun useCase(
        users: UserRepository = repository,
        tx: Transactions = DirectTransactions(),
    ) = LinkAccountUseCase(tx, users, CreateAccount(tx, users, accounts, logger), SaveAccount(tx, users), logger, observer)

    private fun existing(accountId: String? = null): User = repository.insert(User.create("Ana", EMAIL, 30).copy(accountId = accountId))

    private fun linkElsewhere(userId: String) {
        check(repository.linkAccount(userId, "other-account"))
    }

    private fun stored(user: User) = checkNotNull(repository.findById(user.id))

    /** The first write applies and then fails, as a commit whose answer is lost does. */
    private fun losingFirstCommit(failure: Exception): Transactions =
        object : Transactions by DirectTransactions() {
            private var writes = 0

            override fun <T> write(block: () -> T): T {
                val result = block()
                if (++writes == 1) throw failure
                return result
            }
        }

    private fun spanStatuses() = spans.finished.map { it.name to it.status.statusCode }

    @Test
    fun `creates the account and saves its id, one span per step`() {
        val user = existing()

        val linked = useCase().execute(user.id)

        val key = accounts.created.single()
        assertEquals("account-$key", linked.accountId)
        assertEquals(linked, stored(user))
        assertEquals(emptyList<UUID>(), accounts.deleted)
        assertEquals(listOf("create_account" to StatusCode.UNSET, "save_account" to StatusCode.UNSET), spanStatuses())
    }

    @Test
    fun `an unknown user is not found and the account service is not called`() {
        assertThrows<UserNotFoundException> { useCase().execute("missing") }

        assertEquals(emptyList<UUID>(), accounts.created)
        assertEquals(emptyList<SpanData>(), spans.finished)
    }

    @Test
    fun `an already linked user is returned without creating another account`() {
        val user = existing(accountId = "account-1")

        assertEquals(user, useCase().execute(user.id))

        assertEquals(emptyList<UUID>(), accounts.created)
    }

    @Test
    fun `when saving fails the account is deleted and the original error comes back`() {
        val user = existing()
        val failure = IllegalStateException("disk full")
        val failing =
            object : UserRepository by repository {
                override fun linkAccount(
                    id: String,
                    accountId: String,
                ): Boolean = throw failure
            }

        val thrown = assertThrows<IllegalStateException> { useCase(users = failing).execute(user.id) }

        assertSame(failure, thrown)
        assertEquals(accounts.created, accounts.deleted)
        assertNull(stored(user).accountId)
        assertEquals(listOf("save_account" to StatusCode.ERROR, "undo create_account" to StatusCode.UNSET), spanStatuses().takeLast(2))
    }

    @Test
    fun `a timeout creating deletes by key, and marks the span as error`() {
        val user = existing()
        val timeout = AccountServiceTimeoutException()
        accounts.onCreate = { throw timeout }

        val thrown = assertThrows<AccountServiceTimeoutException> { useCase().execute(user.id) }

        assertSame(timeout, thrown)
        assertEquals(accounts.created, accounts.deleted)
        assertEquals(listOf("create_account" to StatusCode.ERROR, "undo create_account" to StatusCode.UNSET), spanStatuses())
    }

    @Test
    fun `an unavailable service marks the span as error`() {
        val user = existing()
        accounts.onCreate = { throw AccountServiceUnavailableException() }

        assertThrows<AccountServiceUnavailableException> { useCase().execute(user.id) }

        assertEquals(listOf("create_account" to StatusCode.ERROR, "undo create_account" to StatusCode.UNSET), spanStatuses())
    }

    @Test
    fun `an unexpected failure creating marks the span as error`() {
        val user = existing()
        accounts.onCreate = { error("boom") }

        assertThrows<IllegalStateException> { useCase().execute(user.id) }

        assertEquals(listOf("create_account" to StatusCode.ERROR, "undo create_account" to StatusCode.UNSET), spanStatuses())
    }

    @Test
    fun `when another request linked first, its account stays and ours is deleted`() {
        val user = existing()
        accounts.onCreate = { linkElsewhere(user.id) }

        val result = useCase().execute(user.id)

        assertEquals("other-account", result.accountId)
        assertEquals("other-account", stored(user).accountId)
        assertEquals(accounts.created, accounts.deleted)
        assertEquals(listOf("save_account" to StatusCode.UNSET, "undo create_account" to StatusCode.UNSET), spanStatuses().takeLast(2))
    }

    @Test
    fun `a refused link with no account to return is a conflict`() {
        val user = existing()
        val refusing =
            object : UserRepository by repository {
                override fun linkAccount(
                    id: String,
                    accountId: String,
                ): Boolean = false
            }

        assertThrows<AccountAlreadyLinkedException> { useCase(users = refusing).execute(user.id) }

        assertEquals(accounts.created, accounts.deleted)
    }

    @Test
    fun `a profile edit made while the account is created stays, along with the link`() {
        val user = existing()
        accounts.onCreate = { repository.update(user.copy(name = "Ana María")) }

        val linked = useCase().execute(user.id)

        assertEquals("Ana María", linked.name)
        assertEquals("account-${accounts.created.single()}", linked.accountId)
        assertEquals(emptyList<UUID>(), accounts.deleted)
    }

    @Test
    fun `when the other request's account is linked and deleting ours fails, it is logged and the user returned`() {
        val user = existing()
        accounts.onCreate = { linkElsewhere(user.id) }
        accounts.onDelete = { throw AccountServiceUnavailableException() }

        val result = useCase().execute(user.id)

        assertEquals("other-account", result.accountId)
        assertTrue(logger.at("error").any { it.message == "Undo failed" && it.error is AccountServiceUnavailableException })
    }

    @Test
    fun `when the save fails after its commit, the link is cleared before the account is deleted`() {
        val user = existing()
        val failure = IllegalStateException("connection lost on commit")
        var linkedWhenDeleting: String? = "not deleted"
        accounts.onDelete = { linkedWhenDeleting = stored(user).accountId }

        val thrown = assertThrows<IllegalStateException> { useCase(tx = losingFirstCommit(failure)).execute(user.id) }

        assertSame(failure, thrown)
        assertNull(linkedWhenDeleting)
        assertEquals(accounts.created, accounts.deleted)
    }

    @Test
    fun `when the link cannot be cleared, the account is not deleted`() {
        val user = existing()
        val failure = IllegalStateException("connection lost on commit")
        val stuck =
            object : UserRepository by repository {
                override fun unlinkAccount(
                    id: String,
                    accountId: String,
                ) = error("database down")
            }

        val thrown = assertThrows<IllegalStateException> { useCase(stuck, losingFirstCommit(failure)).execute(user.id) }

        assertSame(failure, thrown)
        assertEquals("account-${accounts.created.single()}", stored(user).accountId)
        assertEquals(emptyList<UUID>(), accounts.deleted)
        val left = logger.at("error").single { it.message == "The account may be left without its user" }
        assertEquals(mapOf("user_id" to user.id, "account_key" to accounts.created.single().toString()), left.attributes)
    }

    // Nothing was saved, so there is no link to clear before deleting.
    @Test
    fun `when the database is unavailable the account is still deleted`() {
        val user = existing()
        val failure = IllegalStateException("no connection available")
        val down =
            object : Transactions by DirectTransactions() {
                override fun <T> write(block: () -> T): T = throw failure
            }

        val thrown = assertThrows<IllegalStateException> { useCase(tx = down).execute(user.id) }

        assertSame(failure, thrown)
        assertEquals(accounts.created, accounts.deleted)
    }

    @Test
    fun `the email never reaches the logs`() {
        val user = existing()
        accounts.onCreate = { throw AccountServiceTimeoutException() }

        assertThrows<AccountServiceTimeoutException> { useCase().execute(user.id) }

        assertFalse(logger.lines.isEmpty())
        assertFalse(logger.lines.any { EMAIL in "$it ${it.error?.stackTraceToString()}" })
    }

    private class FakeAccounts : Accounts {
        val created = mutableListOf<UUID>()
        val deleted = mutableListOf<UUID>()
        var onCreate: () -> Unit = {}
        var onDelete: () -> Unit = {}

        override fun create(
            key: UUID,
            email: String,
        ): String {
            created.add(key)
            onCreate()
            return "account-$key"
        }

        override fun deleteByKey(key: UUID) {
            onDelete()
            deleted.add(key)
        }

        override fun find(id: String) = error("linking does not read accounts")
    }

    private class RecordingSpans : SpanExporter {
        val finished = mutableListOf<SpanData>()

        override fun export(spans: Collection<SpanData>): CompletableResultCode {
            finished.addAll(spans)
            return CompletableResultCode.ofSuccess()
        }

        override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()

        override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
    }

    private companion object {
        const val EMAIL = "ana.private@test.com"
    }
}
