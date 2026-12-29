package com.juanmaav.blueprint.core.usecase

import com.juanmaav.blueprint.core.domain.Account
import com.juanmaav.blueprint.core.domain.Preferences
import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.domain.UserNotFoundException
import com.juanmaav.blueprint.core.domain.UserProfile
import com.juanmaav.blueprint.core.port.output.Accounts
import com.juanmaav.blueprint.core.port.output.NotificationPreferences
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.core.port.output.UserRepository
import com.juanmaav.blueprint.fakes.InMemoryUserRepository
import com.juanmaav.platform.concurrent.Parallel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class GetUserProfileUseCaseTest {
    private val repository = InMemoryUserRepository()
    private val tx = TrackingTransactions()
    private val preferences = Preferences(email = true, push = false)

    /** Which calls were made inside a transaction, to assert that none was. */
    private class TrackingTransactions : Transactions {
        @Volatile
        var open = false

        override fun <T> write(block: () -> T): T = error("the profile only reads")

        override fun <T> read(block: () -> T): T {
            open = true
            return try {
                block()
            } finally {
                open = false
            }
        }
    }

    private inner class Remote {
        val accountCalls = AtomicInteger()
        val preferenceCalls = AtomicInteger()

        @Volatile
        var calledInsideTransaction = false
        var onAccount: () -> Unit = {}
        var onPreferences: () -> Unit = {}

        val accounts =
            object : Accounts {
                override fun create(
                    key: UUID,
                    email: String,
                ): String = error("not used")

                override fun deleteByKey(key: UUID) = error("not used")

                override fun find(id: String): Account {
                    accountCalls.incrementAndGet()
                    if (tx.open) calledInsideTransaction = true
                    onAccount()
                    return Account(id, "active")
                }
            }

        val notifications =
            object : NotificationPreferences {
                override fun of(userId: String): Preferences {
                    preferenceCalls.incrementAndGet()
                    if (tx.open) calledInsideTransaction = true
                    onPreferences()
                    return preferences
                }
            }
    }

    /** Reading outside the transaction fails. */
    private val guarded =
        object : UserRepository by repository {
            override fun findById(id: String): User? {
                check(tx.open) { "findById outside the read transaction" }
                return repository.findById(id)
            }
        }
    private val remote = Remote()
    private val useCase = GetUserProfileUseCase(tx, guarded, remote.accounts, remote.notifications, Parallel())

    private fun existing(accountId: String? = "acc-1"): User =
        repository.insert(User.create("Ana", "ana@test.com", 30).copy(accountId = accountId))

    private fun CountDownLatch.awaitOrFail() = check(await(5, TimeUnit.SECONDS)) { "the other call never started" }

    @Test
    fun `returns the user, the account and the preferences, calling outside the transaction`() {
        val user = existing()

        val profile = useCase.execute(user.id)

        assertEquals(UserProfile(user, Account("acc-1", "active"), preferences), profile)
        assertFalse(remote.calledInsideTransaction)
    }

    @Test
    fun `a user without account has none, and the account service is not called`() {
        val user = existing(accountId = null)

        val profile = useCase.execute(user.id)

        assertEquals(UserProfile(user, null, preferences), profile)
        assertEquals(0, remote.accountCalls.get())
    }

    @Test
    fun `an unknown user is not found and nothing is called`() {
        assertThrows<UserNotFoundException> { useCase.execute("missing") }

        assertEquals(0, remote.accountCalls.get())
        assertEquals(0, remote.preferenceCalls.get())
    }

    @Test
    fun `both calls are in flight at once`() {
        val accountStarted = CountDownLatch(1)
        val preferencesStarted = CountDownLatch(1)
        remote.onAccount = {
            accountStarted.countDown()
            preferencesStarted.awaitOrFail()
        }
        remote.onPreferences = {
            preferencesStarted.countDown()
            accountStarted.awaitOrFail()
        }

        useCase.execute(existing().id)
    }

    @Test
    fun `when one call fails the other is interrupted and the failure is the answer`() {
        val failure = IllegalArgumentException("account down")
        val preferencesStarted = CountDownLatch(1)
        val never = CountDownLatch(1)
        var interrupted = false
        remote.onPreferences = {
            preferencesStarted.countDown()
            try {
                never.await(5, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                interrupted = true
                throw e
            }
        }
        remote.onAccount = {
            preferencesStarted.awaitOrFail()
            throw failure
        }

        val thrown = assertThrows<IllegalArgumentException> { useCase.execute(existing().id) }

        assertSame(failure, thrown)
        assertTrue(interrupted)
    }
}
