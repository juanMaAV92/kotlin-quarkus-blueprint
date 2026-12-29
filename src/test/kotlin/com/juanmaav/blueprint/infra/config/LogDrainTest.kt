package com.juanmaav.blueprint.infra.config

import org.jboss.logmanager.ExtHandler
import org.jboss.logmanager.ExtLogRecord
import org.jboss.logmanager.Level
import org.jboss.logmanager.handlers.AsyncHandler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LogDrainTest {
    private val written = CopyOnWriteArrayList<String>()

    private fun behind(write: (ExtLogRecord) -> Unit) =
        object : ExtHandler() {
            override fun doPublish(record: ExtLogRecord) = write(record)
        }

    private fun queued(
        behind: ExtHandler,
        lines: Int,
    ) = AsyncHandler(lines).apply {
        addHandler(behind)
        repeat(lines) { publish(ExtLogRecord(Level.INFO, "line $it", "test")) }
    }

    private fun drainWithin(
        handler: AsyncHandler,
        millis: Long,
    ) = drain(handler, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis))

    @Test
    fun `what is queued has been written when the drain returns, and nothing else`() {
        val slow =
            behind {
                Thread.sleep(1)
                written.add(it.message)
            }

        drainWithin(queued(slow, 300), 10_000)

        assertEquals(List(300) { "line $it" }, written.toList())
    }

    @Test
    fun `an output that is stuck is given up on`() {
        val release = CountDownLatch(1)
        val stuck = behind { release.await() }
        val handler = queued(stuck, 4)
        val started = System.nanoTime()

        drainWithin(handler, 200)

        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5))
        release.countDown()
    }
}
