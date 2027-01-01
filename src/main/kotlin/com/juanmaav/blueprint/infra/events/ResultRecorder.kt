package com.juanmaav.blueprint.infra.events

import com.juanmaav.blueprint.core.port.output.Transactions
import java.util.UUID
import java.util.concurrent.CountDownLatch

/**
 * Stores the results of the deliveries. Those that arrive while others are being stored go together
 * in the next transaction: under load many share one commit, and a lone one never waits for company.
 * As it is shared, that transaction is in the trace of none of them.
 */
internal class ResultRecorder(
    private val tx: Transactions,
    private val store: OutboxStore,
) {
    private class Pending(
        val result: AttemptResult,
    ) {
        val done = CountDownLatch(1)

        // Written before `done` and read after it.
        var recorded = false
        var failure: Throwable? = null
    }

    private val lock = Any()
    private var waiting = mutableListOf<Pending>()
    private var recording = false

    /**
     * Stores [result] and waits for it. Returns false when the row is no longer on that attempt, and
     * fails with what the database said.
     */
    fun record(result: AttemptResult): Boolean {
        val pending = Pending(result)
        val first =
            synchronized(lock) {
                waiting.add(pending)
                !recording.also { recording = true }
            }
        if (first) Thread.ofVirtual().name("outbox-results").start(::recordAll)
        pending.done.await()
        pending.failure?.let { throw it }
        return pending.recorded
    }

    private fun recordAll() {
        while (true) {
            val batch =
                synchronized(lock) {
                    waiting.also {
                        waiting = mutableListOf()
                        recording = it.isNotEmpty()
                    }
                }
            if (batch.isEmpty()) return
            try {
                val recorded: Set<UUID> = tx.write { store.record(batch.map { it.result }) }
                batch.forEach { it.recorded = it.result.id in recorded }
            } catch (e: Throwable) {
                batch.forEach { it.failure = e }
            } finally {
                batch.forEach { it.done.countDown() }
            }
        }
    }
}
