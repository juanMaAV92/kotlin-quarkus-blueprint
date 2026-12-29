package com.juanmaav.blueprint.infra.events

import com.juanmaav.blueprint.core.port.output.Transactions
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.EntityManager
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Test-only access to the outbox table. The outbox runs on the database clock, so tests move the
 * rows' timestamps relative to `now()` instead of waiting, and compare against [now].
 */
@ApplicationScoped
class OutboxRows(
    private val tx: Transactions,
    private val entityManager: EntityManager,
) {
    /** The test database is shared: rows left by other classes would be delivered by `runOnce` too. */
    fun clear() {
        tx.write { entityManager.createNativeQuery("DELETE FROM outbox").executeUpdate() }
    }

    /** The database clock. */
    fun now(): Instant =
        tx.read { entityManager.createNativeQuery("SELECT clock_timestamp()", Instant::class.java).singleResult as Instant }

    /** Rows whose payload has [value] in [field], ordered by handler. */
    @Suppress("UNCHECKED_CAST")
    fun withPayload(
        field: String,
        value: String,
    ): List<OutboxEntity> =
        tx.read {
            entityManager
                .createNativeQuery(
                    "SELECT * FROM outbox WHERE jsonb_extract_path_text(payload, :field) = :value ORDER BY handler",
                    OutboxEntity::class.java,
                ).setParameter("field", field)
                .setParameter("value", value)
                .resultList as List<OutboxEntity>
        }

    fun ofKey(key: String): List<OutboxEntity> = withPayload("key", key)

    fun byId(id: UUID): OutboxEntity = checkNotNull(tx.read { entityManager.find(OutboxEntity::class.java, id) }) { "no outbox row $id" }

    fun count(): Long = tx.read { (entityManager.createNativeQuery("SELECT count(*) FROM outbox").singleResult as Number).toLong() }

    /** Makes the row due now: its backoff or its reservation is over. */
    fun expire(id: UUID) {
        tx.write {
            entityManager
                .createNativeQuery("UPDATE outbox SET next_attempt_at = now() - interval '1 second' WHERE id = :id")
                .setParameter("id", id)
                .executeUpdate()
        }
    }

    /**
     * A row written as is, the way another version of the service or an earlier attempt could have
     * left it. Due one second ago unless [dueInSeconds] says otherwise; [sentDaysAgo] sets `sent_at`.
     */
    fun add(
        event: String = "test.probe",
        handler: String = "probe-a",
        payload: String,
        status: OutboxStatus = OutboxStatus.PENDING,
        attempts: Int = 0,
        dueInSeconds: Int = -1,
        sentDaysAgo: Int? = null,
    ): UUID {
        val id = UUID.randomUUID()
        tx.write {
            entityManager
                .createNativeQuery(
                    """
                    INSERT INTO outbox (id, event, handler, payload, status, attempts, next_attempt_at, created_at, sent_at)
                    VALUES (
                        :id, :event, :handler, CAST(:payload AS jsonb), :status, :attempts,
                        now() + CAST(:dueInSeconds AS integer) * interval '1 second',
                        now(),
                        CASE WHEN CAST(:sentDaysAgo AS integer) < 0 THEN NULL
                             ELSE now() - CAST(:sentDaysAgo AS integer) * interval '1 day' END
                    )
                    """.trimIndent(),
                ).setParameter("id", id)
                .setParameter("event", event)
                .setParameter("handler", handler)
                .setParameter("payload", payload)
                .setParameter("status", status.name)
                .setParameter("attempts", attempts)
                .setParameter("dueInSeconds", dueInSeconds)
                .setParameter("sentDaysAgo", sentDaysAgo ?: -1)
                .executeUpdate()
        }
        return id
    }

    /** Runs [body] while another transaction holds the row locked, as a relay reserving it would. */
    fun <T> whileLocked(
        id: UUID,
        body: () -> T,
    ): T {
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        return Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val holder =
                executor.submit {
                    tx.write {
                        entityManager
                            .createNativeQuery(
                                "SELECT id FROM outbox WHERE id = :id FOR UPDATE",
                            ).setParameter("id", id)
                            .singleResult
                        locked.countDown()
                        check(release.await(10, TimeUnit.SECONDS)) { "the lock was never released" }
                    }
                }
            try {
                check(locked.await(5, TimeUnit.SECONDS)) { "the row was never locked" }
                body()
            } finally {
                release.countDown()
                holder.get(5, TimeUnit.SECONDS)
            }
        }
    }
}
