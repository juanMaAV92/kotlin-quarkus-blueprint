package com.juanmaav.blueprint.infra.persistence

import com.juanmaav.blueprint.core.port.output.DatabaseBusyException
import com.juanmaav.blueprint.core.port.output.Transactions
import io.agroal.api.AgroalDataSource
import io.quarkus.narayana.jta.QuarkusTransaction
import io.quarkus.narayana.jta.QuarkusTransactionException
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.EntityManager
import jakarta.transaction.Status
import jakarta.transaction.TransactionSynchronizationRegistry
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.hibernate.Session
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * One JTA transaction per outermost block, on the caller's thread: a transaction is a thread
 * and a session. Nested blocks join it, and only a transaction opened here and still active is
 * joined: inside a foreign one, or one already rolled back (timeout) or marked for rollback, a
 * call fails with [IllegalStateException] and its block never runs.
 *
 * Admission: the outermost block takes one of `pool size - 1` permits before it begins (one
 * connection stays free for what does not come through here, such as health checks), so requests
 * wait here, for a short time, and not inside the pool. Without it, a spike leaves every request
 * waiting for a connection and failing.
 *
 * An outermost [read] is read-only in the database too: it takes its connection from the pool as
 * a read-only one before any SQL, which the PostgreSQL driver sends as `BEGIN READ ONLY` together
 * with the first statement (no extra round trip), and any insert, update or delete fails. The
 * pool makes the connection writable again when the transaction returns it, however it ends.
 * So a [read] takes its connection when it begins, a [write] at its first statement.
 * With Agroal metrics enabled, a [read] counts two acquisitions for its single physical connection.
 *
 * The session is also read-only by default, in [read] and in [write]: a loaded entity is never
 * dirty-checked, so nothing is flushed unless an adapter makes that entity writable on purpose
 * (see `PanacheUserRepository.update`). In a [write], new entities passed to `persist` are inserted.
 */
@ApplicationScoped
class JpaTransactions(
    private val entityManager: EntityManager,
    private val dataSource: AgroalDataSource,
    private val registry: TransactionSynchronizationRegistry,
    @param:ConfigProperty(name = "quarkus.datasource.jdbc.max-size") private val poolSize: Int,
    @param:ConfigProperty(name = "app.db.admission-timeout") private val admissionTimeout: Duration,
) : Transactions {
    // Fair, so a request is never overtaken while it waits its turn.
    private val permits = Semaphore(max(1, poolSize - 1), true)

    override fun <T> write(block: () -> T): T =
        when (val outerIsReadOnly = joinableMode()) {
            null -> outermost(readOnly = false, block)
            else -> {
                check(!outerIsReadOnly) { "write inside a read transaction" }
                join(block)
            }
        }

    override fun <T> read(block: () -> T): T = if (joinableMode() == null) outermost(readOnly = true, block) else join(block)

    /**
     * The mode (read-only or not) of the transaction a nested call may join, or null when this
     * thread has none. Fails for any transaction that must not run the block.
     */
    private fun joinableMode(): Boolean? {
        val status = registry.transactionStatus
        if (status == Status.STATUS_NO_TRANSACTION) return null
        check(status == Status.STATUS_ACTIVE) {
            "the transaction is no longer active (JTA status $status): it timed out or was marked for rollback"
        }
        return checkNotNull(registry.getResource(READ_ONLY) as Boolean?) { "a transaction not opened through Transactions is active" }
    }

    // Joining through QuarkusTransaction marks the transaction rollback-only when the block fails.
    private fun <T> join(block: () -> T): T = rethrowingAsIs(block) { QuarkusTransaction.joiningExisting().call(it) }

    private fun <T> outermost(
        readOnly: Boolean,
        block: () -> T,
    ): T {
        if (!permits.tryAcquire(admissionTimeout.toNanos(), TimeUnit.NANOSECONDS)) throw DatabaseBusyException()
        try {
            return rethrowingAsIs(block) { guarded ->
                QuarkusTransaction.joiningExisting().call {
                    registry.putResource(READ_ONLY, readOnly)
                    // Enlists a read-only connection in this transaction: the session then gets that same one.
                    // Closing it here only hands it over to the transaction, which returns it when it ends.
                    if (readOnly) dataSource.readOnlyConnection.close()
                    // No phantom updates: only entities an adapter marks writable are flushed.
                    entityManager.unwrap(Session::class.java).isDefaultReadOnly = true
                    guarded()
                }
            }
        } catch (e: Exception) {
            // The admission permits keep requests out of the pool's queue, but the pool is shared
            // (health checks, Flyway): if one still times out there, it is the same condition.
            throw if (e.isAcquisitionTimeout()) DatabaseBusyException(e) else e
        } finally {
            permits.release()
        }
    }

    /**
     * QuarkusTransaction wraps checked exceptions (an IOException, say) in QuarkusTransactionException,
     * after rolling back. Callers and `retry` must see what the block threw, so it is restored here
     * (see [failureToRethrow]).
     */
    private fun <T> rethrowingAsIs(
        block: () -> T,
        transaction: (() -> T) -> T,
    ): T {
        var thrown: Throwable? = null
        try {
            return transaction {
                try {
                    block()
                } catch (e: Throwable) {
                    thrown = e
                    throw e
                }
            }
        } catch (e: QuarkusTransactionException) {
            throw failureToRethrow(thrown, e)
        }
    }

    // Agroal reports it as a plain SQLException: there is no type or SQL state to match, only its message.
    private fun Throwable.isAcquisitionTimeout(): Boolean =
        generateSequence(this) { it.cause }.any { it is SQLException && it.message.orEmpty().contains("acquisition timeout") }

    private companion object {
        /** Key of the outermost block's mode, kept in the transaction itself. */
        val READ_ONLY = Any()
    }
}

/**
 * What to throw when QuarkusTransaction failed with [failure] and the block had thrown [thrown].
 * The block's exception comes back as it was only when [failure] is just its wrapper. Anything
 * else is a failure of the transaction itself (a rollback that failed, say) and stays visible,
 * with the block's exception as suppressed.
 */
internal fun failureToRethrow(
    thrown: Throwable?,
    failure: QuarkusTransactionException,
): Throwable {
    if (thrown == null || thrown === failure) return failure
    if (failure.cause === thrown) return thrown
    failure.addSuppressed(thrown)
    return failure
}
