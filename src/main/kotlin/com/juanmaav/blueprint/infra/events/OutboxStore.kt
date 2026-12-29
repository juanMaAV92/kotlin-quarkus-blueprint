package com.juanmaav.blueprint.infra.events

import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.EntityManager
import java.util.UUID

/** A row a relay reserved: [attempt] is the number of the attempt that reservation is for. */
data class ReservedRow(
    val id: UUID,
    val event: String,
    val handler: String,
    val payload: String,
    val traceparent: String?,
    val attempt: Int,
    /** False when the row had no attempts left: it is already FAILED and must not be delivered. */
    val deliverable: Boolean,
)

/**
 * SQL of the `outbox` table. Every function must be called inside a `Transactions.write` block.
 *
 * Every time in the table is PostgreSQL's `now()`: what is due, how long a reservation or a
 * backoff lasts and what is old enough to delete never depend on the clock of an instance, so
 * instances whose clocks differ still agree.
 */
@ApplicationScoped
class OutboxStore(
    private val entityManager: EntityManager,
) {
    /** One pending row per handler, due now. A row that cannot be stored fails here, not at the commit. */
    fun insert(
        event: String,
        handlers: List<String>,
        payload: String,
        traceparent: String?,
    ) {
        val insert =
            entityManager.createNativeQuery(
                """
                INSERT INTO outbox (id, event, handler, payload, traceparent, status, attempts, next_attempt_at, created_at)
                VALUES (:id, :event, :handler, CAST(:payload AS jsonb), NULLIF(CAST(:traceparent AS varchar), ''), 'PENDING', 0, now(), now())
                """.trimIndent(),
            )
        handlers.forEach { handler ->
            insert
                .setParameter("id", UUID.randomUUID())
                .setParameter("event", event)
                .setParameter("handler", handler)
                .setParameter("payload", payload)
                .setParameter("traceparent", traceparent ?: "")
                .executeUpdate()
        }
    }

    /**
     * Reserves the due row that has waited longest, for [reservationSeconds], or returns null when
     * none is due. One statement: it counts the attempt and moves `next_attempt_at`, so nobody
     * else sees the row as due until the reservation ends. Rows locked by another relay doing the
     * same are skipped, not waited for.
     *
     * A due row that already used [maxAttempts] had its last attempt reserved and never got a
     * result (the relay died, or the delivery outlived the reservation): it becomes FAILED here,
     * without another delivery.
     */
    fun reserveOne(
        reservationSeconds: Int,
        maxAttempts: Int,
    ): ReservedRow? {
        val sql =
            """
            WITH due AS MATERIALIZED (
                SELECT id FROM outbox
                WHERE status = 'PENDING' AND next_attempt_at <= now()
                ORDER BY next_attempt_at
                LIMIT 1
                FOR UPDATE SKIP LOCKED
            )
            UPDATE outbox o
            SET status = CASE WHEN o.attempts >= :maxAttempts THEN 'FAILED' ELSE o.status END,
                last_error = CASE WHEN o.attempts >= :maxAttempts THEN :noResult ELSE o.last_error END,
                attempts = CASE WHEN o.attempts >= :maxAttempts THEN o.attempts ELSE o.attempts + 1 END,
                next_attempt_at = now() + CAST(:reservationSeconds AS integer) * interval '1 second'
            FROM due
            WHERE o.id = due.id
            RETURNING o.id, o.event, o.handler, CAST(o.payload AS text), o.traceparent, o.attempts, o.status
            """.trimIndent()
        val column =
            entityManager
                .createNativeQuery(sql)
                .setParameter("maxAttempts", maxAttempts)
                .setParameter("noResult", NO_RESULT)
                .setParameter("reservationSeconds", reservationSeconds)
                .resultList
                .firstOrNull() as Array<*>? ?: return null
        return ReservedRow(
            id = column[0] as UUID,
            event = column[1] as String,
            handler = column[2] as String,
            payload = column[3] as String,
            traceparent = column[4] as String?,
            attempt = (column[5] as Number).toInt(),
            deliverable = column[6] == OutboxStatus.PENDING.name,
        )
    }

    /**
     * Records that attempt number [attempt] delivered the row. Returns false, changing nothing,
     * when the row is no longer on that attempt: the reservation expired and another relay took it.
     */
    fun markSent(
        id: UUID,
        attempt: Int,
    ): Boolean =
        entityManager
            .createNativeQuery(
                """
                UPDATE outbox SET status = 'SENT', sent_at = now(), last_error = NULL
                WHERE id = :id AND attempts = :attempt AND status = 'PENDING'
                """.trimIndent(),
            ).setParameter("id", id)
            .setParameter("attempt", attempt)
            .executeUpdate() == 1

    /**
     * Records that attempt number [attempt] failed with [error]: due again in [retryInSeconds], or
     * FAILED for good when it is null. Returns false, changing nothing, as [markSent] does.
     */
    fun markFailed(
        id: UUID,
        attempt: Int,
        error: String,
        retryInSeconds: Int?,
    ): Boolean =
        entityManager
            .createNativeQuery(
                """
                UPDATE outbox
                SET status = :status, last_error = :error,
                    next_attempt_at = now() + CAST(:retryInSeconds AS integer) * interval '1 second'
                WHERE id = :id AND attempts = :attempt AND status = 'PENDING'
                """.trimIndent(),
            ).setParameter("status", (if (retryInSeconds == null) OutboxStatus.FAILED else OutboxStatus.PENDING).name)
            .setParameter("error", error.take(LAST_ERROR_MAX_LENGTH))
            .setParameter("retryInSeconds", retryInSeconds ?: 0)
            .setParameter("id", id)
            .setParameter("attempt", attempt)
            .executeUpdate() == 1

    /** Deletes at most [limit] rows sent more than [olderThanSeconds] ago, oldest first, and returns how many. */
    fun deleteSent(
        olderThanSeconds: Int,
        limit: Int,
    ): Int =
        entityManager
            .createNativeQuery(
                """
                DELETE FROM outbox WHERE id IN (
                    SELECT id FROM outbox
                    WHERE status = 'SENT' AND sent_at < now() - CAST(:olderThanSeconds AS integer) * interval '1 second'
                    ORDER BY sent_at
                    LIMIT :limit
                )
                """.trimIndent(),
            ).setParameter("olderThanSeconds", olderThanSeconds)
            .setParameter("limit", limit)
            .executeUpdate()

    companion object {
        /** Size of the `last_error` column. */
        const val LAST_ERROR_MAX_LENGTH = 2000

        private const val NO_RESULT = "no result recorded for the last attempt"
    }
}
