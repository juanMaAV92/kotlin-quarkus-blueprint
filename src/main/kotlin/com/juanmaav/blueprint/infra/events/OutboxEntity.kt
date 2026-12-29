package com.juanmaav.blueprint.infra.events

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant
import java.util.UUID

enum class OutboxStatus {
    /** Waiting for its next attempt, or reserved by a relay that is delivering it. */
    PENDING,
    SENT,

    /** Out of attempts. Kept for someone to look at: nothing delivers or deletes it. */
    FAILED,
}

/**
 * JPA mapping of `outbox`: one row per published event and handler. For reading and for the schema
 * check at startup only: rows are written with SQL ([OutboxStore]), on the database clock.
 */
@Entity
@Table(name = "outbox")
class OutboxEntity {
    @Id
    var id: UUID? = null

    @Column(nullable = false, length = 100)
    var event: String = ""

    @Column(nullable = false, length = 100)
    var handler: String = ""

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    var payload: String = ""

    @Column(length = 55)
    var traceparent: String? = null

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    var status: OutboxStatus = OutboxStatus.PENDING

    /** Attempts started, counted when a relay reserves the row. */
    @Column(nullable = false)
    var attempts: Int = 0

    /** When the row is due; while a relay is delivering it, when its reservation ends. */
    @Column(name = "next_attempt_at", nullable = false)
    var nextAttemptAt: Instant = Instant.EPOCH

    @Column(name = "last_error", length = 2000)
    var lastError: String? = null

    @Column(name = "created_at", nullable = false)
    var createdAt: Instant = Instant.EPOCH

    @Column(name = "sent_at")
    var sentAt: Instant? = null
}
