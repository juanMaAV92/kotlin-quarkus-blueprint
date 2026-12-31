package com.juanmaav.blueprint.infra.persistence

import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.port.output.DatabaseBusyException
import com.juanmaav.blueprint.core.port.output.Transactions
import com.juanmaav.blueprint.core.port.output.UserRepository
import com.juanmaav.blueprint.fakes.uniqueEmail
import io.quarkus.narayana.jta.QuarkusTransaction
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import jakarta.transaction.TransactionManager
import org.hamcrest.Matchers.equalTo
import org.hibernate.Session
import org.hibernate.SessionFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

@QuarkusTest
@TestProfile(TightPoolProfile::class)
class JpaTransactionsTest {
    @Inject
    lateinit var tx: Transactions

    @Inject
    lateinit var users: UserJpaRepository

    @Inject
    lateinit var entityManager: EntityManager

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var repository: UserRepository

    @Inject
    lateinit var transactionManager: TransactionManager

    private fun newEntity(id: UUID = UUID.randomUUID()) =
        UserEntity().apply {
            this.id = id
            name = "Tx"
            email = uniqueEmail("tx")
            age = 30
        }

    private fun insert(): UUID = UUID.randomUUID().also { id -> tx.write { users.persist(newEntity(id)) } }

    private fun exists(id: UUID): Boolean = tx.read { users.count("id", id) } == 1L

    private fun statistics() = entityManager.entityManagerFactory.unwrap(SessionFactory::class.java).statistics

    private fun elapsedMs(since: Long): Long = (System.nanoTime() - since) / 1_000_000

    /**
     * Runs [body] while another thread holds the only admission permit. Every wait is bounded, the
     * holder is always released, and a failure of the holder fails the test.
     */
    private fun <T> whileThePermitIsTaken(body: () -> T): T {
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newVirtualThreadPerTaskExecutor()
        val holder =
            executor.submit {
                // This thread only: with the 2 s of the profile, a slow body would fail the holder and not itself.
                transactionManager.setTransactionTimeout(30)
                tx.read {
                    inside.countDown()
                    check(release.await(10, TimeUnit.SECONDS)) { "the holder was never released" }
                }
            }
        try {
            if (!inside.await(5, TimeUnit.SECONDS)) {
                release.countDown()
                holder.get(5, TimeUnit.SECONDS)
                error("the holder never entered its transaction")
            }
            val result =
                try {
                    body()
                } catch (e: Throwable) {
                    release.countDown()
                    runCatching { holder.get(5, TimeUnit.SECONDS) }.onFailure { e.addSuppressed(it) }
                    throw e
                }
            release.countDown()
            holder.get(5, TimeUnit.SECONDS)
            return result
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } finally {
            executor.shutdownNow()
        }
    }

    /** Leaves a single connection in the pool, so consecutive transactions share it. */
    private fun <T> withASingleConnection(body: () -> T): T = dataSource.connection.use { body() }

    private fun selectOne(): Any? = entityManager.createNativeQuery("select 1").singleResult

    @Test
    fun `an IOException rolls back`() {
        val id = UUID.randomUUID()

        val e =
            assertThrows<IOException> {
                tx.write {
                    users.persist(newEntity(id))
                    users.flush()
                    throw IOException("checked")
                }
            }

        assertEquals("checked", e.message)
        assertEquals(false, exists(id))
    }

    @Test
    fun `a nested write joins and rolls back with the outer one`() {
        val inner = UUID.randomUUID()
        var seenByOuter = -1L

        val e =
            assertThrows<IllegalStateException> {
                tx.write {
                    tx.write { users.persist(newEntity(inner)) }
                    // HQL count flushes first: a separate, already committed transaction would also be seen,
                    // but then the row would survive the rollback below.
                    seenByOuter = users.count("id", inner)
                    error("outer fails")
                }
            }

        assertEquals("outer fails", e.message)
        assertEquals(1L, seenByOuter)
        assertEquals(false, exists(inner))
    }

    @Test
    fun `a failed nested write dooms the outer one even when it is caught`() {
        val id = UUID.randomUUID()

        assertThrows<Exception> {
            tx.write {
                users.persist(newEntity(id))
                runCatching { tx.write { error("inner fails") } }
            }
        }

        assertEquals(false, exists(id))
    }

    @Test
    fun `write inside read fails`() {
        val e = assertThrows<IllegalStateException> { tx.read { tx.write { } } }

        assertEquals("write inside a read transaction", e.message)
    }

    @Test
    fun `a read inside a write joins it and leaves it writable`() {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()

        val seenInside =
            tx.write {
                users.persist(newEntity(first))
                val seen = tx.read { users.count("id", first) }
                // Still a write after the nested read, also from inside it.
                tx.read { tx.write { users.persist(newEntity(second)) } }
                seen
            }

        assertEquals(1L, seenInside, "the nested read must see the outer's uncommitted row")
        assertEquals(true, exists(first))
        assertEquals(true, exists(second))
    }

    @Test
    fun `reading an entity never updates it`() {
        val id = insert()
        val updatesBefore = statistics().entityUpdateCount

        tx.write {
            repeat(3) { users.findById(id)!!.toDomain() }
            // A query flushes the session first: a dirty entity would be updated here.
            users.count()
        }

        assertEquals(0L, tx.read { users.findById(id)!!.version })
        assertEquals(updatesBefore, statistics().entityUpdateCount)
    }

    @Test
    fun `an entity changed by accident is not flushed, in read or in write`() {
        val id = insert()

        tx.read { users.findById(id)!!.name = "accident in read" }
        tx.write { users.findById(id)!!.name = "accident in write" }

        val (name, version) = tx.read { users.findById(id)!!.let { it.name to it.version } }
        assertEquals("Tx", name)
        assertEquals(0L, version)
    }

    @Test
    fun `an entity made writable on purpose is updated`() {
        val id = insert()
        val updatesBefore = statistics().entityUpdateCount

        tx.write {
            val entity = users.findById(id)!!
            entityManager.unwrap(Session::class.java).setReadOnly(entity, false)
            entity.name = "on purpose"
        }

        assertEquals("on purpose", tx.read { users.findById(id)!!.name })
        // Also the control for the test above: the counter does move when there is an update.
        assertEquals(updatesBefore + 1, statistics().entityUpdateCount)
    }

    @Test
    fun `when the pool is busy callers get DATABASE_BUSY quickly`() {
        given().get("/health/live").then().statusCode(200) // the first request also starts the HTTP client
        whileThePermitIsTaken {
            val started = System.nanoTime()
            given()
                .get("/users/${UUID.randomUUID()}")
                .then()
                .statusCode(503)
                .body("code", equalTo("DATABASE_BUSY"))
            val elapsed = elapsedMs(started)

            // Below the 3 s the pool itself would wait; wide enough for a loaded machine.
            assertTrue(elapsed < 2_500, "rejected after $elapsed ms")
            assertTrue(elapsed >= 200, "rejected before the admission timeout, after $elapsed ms")
        }
    }

    @Test
    fun `permits are released after failures`() {
        whileThePermitIsTaken {
            repeat(3) { assertThrows<DatabaseBusyException> { tx.read { } } }
        }
        repeat(3) { assertThrows<IllegalStateException> { tx.write { error("fails") } } }
        assertThrows<IllegalStateException> { tx.read { tx.write { } } }

        assertExactlyOnePermit()
    }

    /** One permit only: a leaked one and the read is rejected; one too many and the second caller gets in. */
    private fun assertExactlyOnePermit() {
        assertEquals(1, tx.read { selectOne() })
        whileThePermitIsTaken { assertThrows<DatabaseBusyException> { tx.read { } } }
    }

    @Test
    fun `persist inside read fails and inserts nothing`() {
        val id = UUID.randomUUID()

        assertThrows<Exception> { tx.read { users.persist(newEntity(id)) } }
        assertThrows<Exception> {
            tx.read {
                users.persist(newEntity(id))
                users.flush()
            }
        }

        assertEquals(false, exists(id))
    }

    @Test
    fun `a bulk update inside read fails and changes nothing`() {
        val id = insert()

        assertThrows<Exception> { tx.read { users.update("name = 'bulk' where id = ?1", id) } }

        assertEquals("Tx", tx.read { users.findById(id)!!.name })
    }

    @Test
    fun `a repository update inside read fails and changes nothing`() {
        val user = tx.write { repository.insert(User.create("Ana", uniqueEmail("ana"), 30)) }

        assertThrows<Exception> { tx.read { repository.update(user.copy(name = "changed in a read")) } }

        assertEquals(user, tx.read { repository.findById(user.id) })
    }

    @Test
    fun `a read is read-only in the database and a read inside a write is not`() {
        val readOnly = "select current_setting('transaction_read_only')"

        assertEquals("on", tx.read { entityManager.createNativeQuery(readOnly).singleResult })
        assertEquals("off", tx.write { tx.read { entityManager.createNativeQuery(readOnly).singleResult } })
    }

    @Test
    fun `a write right after a read works on the same connection`() {
        withASingleConnection {
            tx.read { selectOne() }
            val afterRead = insert()

            assertThrows<IllegalStateException> {
                tx.read {
                    selectOne()
                    error("the read fails")
                }
            }
            val afterFailedRead = insert()

            assertThrows<Exception> {
                tx.read {
                    selectOne()
                    Thread.sleep(2_500) // past the transaction timeout
                }
            }
            val afterTimedOutRead = insert()

            assertEquals(listOf(true, true, true), listOf(afterRead, afterFailedRead, afterTimedOutRead).map { exists(it) })
        }
    }

    @Test
    fun `a nested call after the transaction timed out is rejected`() {
        var ranOutsideATransaction = false
        var nested: IllegalStateException? = null

        assertThrows<Exception> {
            tx.write {
                Thread.sleep(2_500) // past the transaction timeout: the reaper rolls it back meanwhile
                nested = assertThrows<IllegalStateException> { tx.read { ranOutsideATransaction = true } }
            }
        }

        assertTrue(nested?.message.orEmpty().startsWith("the transaction is no longer active"), "got $nested")
        assertEquals(false, ranOutsideATransaction)
        assertExactlyOnePermit()
    }

    @Test
    fun `a nested call after the transaction was marked for rollback is rejected`() {
        var ran = false

        assertThrows<Exception> {
            tx.write {
                runCatching { tx.write { error("inner fails") } }
                assertThrows<IllegalStateException> { tx.read { ran = true } }
            }
        }

        assertEquals(false, ran)
        assertExactlyOnePermit()
    }

    @Test
    fun `a transaction opened elsewhere is not joined`() {
        var ran = false

        val e =
            assertThrows<IllegalStateException> {
                QuarkusTransaction.requiringNew().run { tx.read { ran = true } }
            }

        assertEquals("a transaction not opened through Transactions is active", e.message)
        assertEquals(false, ran)
        assertExactlyOnePermit()
    }

    @Test
    fun `a pool acquisition timeout is also DATABASE_BUSY`() {
        // Straight from the pool, so the admission permit stays free and the transaction reaches an empty pool.
        val held = List(2) { dataSource.connection }
        try {
            val started = System.nanoTime()
            val e = assertThrows<DatabaseBusyException> { tx.read { selectOne() } }

            assertTrue(elapsedMs(started) < 2_000, "took ${elapsedMs(started)} ms")
            assertEquals("DATABASE_BUSY", e.code)
        } finally {
            held.forEach { it.close() }
        }
        assertEquals(1, tx.read { selectOne() })
    }

    @Test
    fun `endpoints run on a virtual thread with the request trace`() {
        val user = tx.write { repository.insert(User.create("Ana", uniqueEmail("ana"), 30)) }
        PersistenceObservations.byUserId.remove(user.id)

        val traceId =
            given()
                .get("/users/${user.id}")
                .then()
                .statusCode(200)
                .extract()
                .header("X-Trace-Id")

        assertTrue(traceId.matches(Regex("[0-9a-f]{32}")) && traceId != "0".repeat(32), "no trace: $traceId")
        // Recorded by ObservingUserRepository inside the real endpoint's own transaction.
        assertEquals(
            PersistenceObservation(virtualThread = true, traceId = traceId, inTransaction = true),
            PersistenceObservations.byUserId[user.id],
        )
    }

    @Test
    fun `a query over statement_timeout fails and releases the connection`() {
        // More failures than connections: a leaked one would end in an acquisition timeout instead.
        repeat(3) {
            val started = System.nanoTime()
            val e = assertThrows<Exception> { tx.read { entityManager.createNativeQuery("select pg_sleep(5)").singleResult } }

            val sqlStates = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<SQLException>().map { it.sqlState }.toList()
            assertEquals(listOf("57014"), sqlStates, "expected query_canceled, got $e")
            assertTrue(elapsedMs(started) < 3_000, "cancelled after ${elapsedMs(started)} ms")
        }

        assertEquals(1, tx.read { selectOne() })
    }
}
