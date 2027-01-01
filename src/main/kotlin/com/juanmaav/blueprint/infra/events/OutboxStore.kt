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

/** How attempt number [attempt] ended: SENT, FAILED, or PENDING to be due again in [retryInSeconds]. */
data class AttemptResult(
    val id: UUID,
    val attempt: Int,
    val status: OutboxStatus,
    val error: String? = null,
    val retryInSeconds: Int = 0,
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
     * Reserves up to [limit] due rows, those that have waited longest, for [reservationSeconds]. One
     * statement: it counts the attempt and moves `next_attempt_at`, so nobody else sees them as due
     * until the reservation ends. Rows locked by another relay doing the same are skipped, not
     * waited for.
     *
     * A due row that already used [maxAttempts] had its last attempt reserved and never got a
     * result (the relay died, or the delivery outlived the reservation): it becomes FAILED here,
     * without another delivery.
     *
     * `ANY(ARRAY(...))` makes PostgreSQL look for the rows by id. With a join, and a limit it does
     * not know when it plans, it can choose to read the whole table.
     */
    fun reserve(
        limit: Int,
        reservationSeconds: Int,
        maxAttempts: Int,
    ): List<ReservedRow> {
        val sql =
            """
            UPDATE outbox
            SET status = CASE WHEN attempts >= :maxAttempts THEN 'FAILED' ELSE status END,
                last_error = CASE WHEN attempts >= :maxAttempts THEN :noResult ELSE last_error END,
                attempts = CASE WHEN attempts >= :maxAttempts THEN attempts ELSE attempts + 1 END,
                next_attempt_at = now() + CAST(:reservationSeconds AS integer) * interval '1 second'
            WHERE id = ANY(ARRAY(
                SELECT id FROM outbox
                WHERE status = 'PENDING' AND next_attempt_at <= now()
                ORDER BY next_attempt_at
                LIMIT :limit
                FOR UPDATE SKIP LOCKED
            ))
            RETURNING id, event, handler, CAST(payload AS text), traceparent, attempts, status
            """.trimIndent()
        return entityManager
            .createNativeQuery(sql)
            .setParameter("maxAttempts", maxAttempts)
            .setParameter("noResult", NO_RESULT)
            .setParameter("reservationSeconds", reservationSeconds)
            .setParameter("limit", limit)
            .resultList
            .map { row ->
                val column = row as Array<*>
                ReservedRow(
                    id = column[0] as UUID,
                    event = column[1] as String,
                    handler = column[2] as String,
                    payload = column[3] as String,
                    traceparent = column[4] as String?,
                    attempt = (column[5] as Number).toInt(),
                    deliverable = column[6] == OutboxStatus.PENDING.name,
                )
            }
    }

    /**
     * Records how several attempts ended, in one statement, and returns the ids it changed. One that
     * is missing is no longer on that attempt: the reservation expired and another relay took it.
     */
    fun record(results: List<AttemptResult>): Set<UUID> =
        entityManager
            .createNativeQuery(
                """
                UPDATE outbox o
                SET status = r.status, last_error = NULLIF(r.error, ''),
                    sent_at = CASE WHEN r.status = 'SENT' THEN now() END,
                    next_attempt_at = now() + r.retry_in * interval '1 second'
                FROM unnest(
                    CAST(:ids AS uuid[]), CAST(:attempts AS integer[]), CAST(:statuses AS text[]),
                    CAST(:errors AS text[]), CAST(:retries AS integer[])
                ) AS r (id, attempt, status, error, retry_in)
                WHERE o.id = r.id AND o.attempts = r.attempt AND o.status = 'PENDING'
                RETURNING o.id
                """.trimIndent(),
            ).setParameter("ids", results.map { it.id }.toTypedArray())
            .setParameter("attempts", results.map { it.attempt }.toTypedArray())
            .setParameter("statuses", results.map { it.status.name }.toTypedArray())
            .setParameter("errors", results.map { it.error.orEmpty().take(LAST_ERROR_MAX_LENGTH) }.toTypedArray())
            .setParameter("retries", results.map { it.retryInSeconds }.toTypedArray())
            .resultList
            .map { it as UUID }
            .toSet()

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
