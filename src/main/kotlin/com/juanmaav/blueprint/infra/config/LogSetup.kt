package com.juanmaav.blueprint.infra.config

import io.quarkus.runtime.ShutdownEvent
import io.quarkus.runtime.StartupEvent
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import jakarta.interceptor.Interceptor
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logmanager.ExtHandler
import org.jboss.logmanager.ExtLogRecord
import org.jboss.logmanager.Level
import org.jboss.logmanager.LogContext
import org.jboss.logmanager.handlers.AsyncHandler
import org.jboss.logmanager.handlers.ConsoleHandler
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.logging.Filter
import java.util.logging.Handler
import java.util.logging.Logger

/**
 * Gives every console handler the [ContractFormatter], whatever category it hangs from, so that the framework and our logger write
 * one contract. Not where the console is meant for people (`quarkus.log.console.json.enabled: false`,
 * the dev profile).
 *
 * What is logged before this runs, such as the migrations, keeps the JSON of quarkus-logging-json.
 *
 * It also writes, when the application stops, the lines still pending: an asynchronous handler
 * writes from a daemon thread that the end of the JVM does not wait for.
 */
@ApplicationScoped
class LogSetup(
    @param:ConfigProperty(name = "quarkus.application.name") private val service: String,
    @param:ConfigProperty(name = "quarkus.log.console.json.enabled", defaultValue = "true") private val json: Boolean,
    private val httpLogs: HttpLogWriter,
) {
    // Before any other observer, which may log. Safe to repeat: the event fires again on a reload.
    fun install(
        @Observes @Priority(1) event: StartupEvent,
    ) {
        if (!json) return
        val formatter = ContractFormatter(service)
        handlers().filterIsInstance<ConsoleHandler>().forEach { it.formatter = formatter }
    }

    // After the other observers, DefaultEvents among them: nothing is left to log but the framework's.
    fun flush(
        @Observes @Priority(AFTER_THE_OTHERS) event: ShutdownEvent,
    ) {
        val deadline = System.nanoTime() + FLUSH_TIMEOUT.toNanos()
        httpLogs.drain(FLUSH_TIMEOUT)
        handlers().filterIsInstance<AsyncHandler>().forEach { drain(it, deadline) }
    }

    // Every handler of every category: one may belong to a category only, one that does not pass its
    // records on. The console handlers hang from the delayed handler of Quarkus or from an
    // asynchronous one, not from the logger itself. The root logger is not among the names listed.
    private fun handlers(): List<Handler> {
        fun tree(handler: Handler): List<Handler> =
            listOf(handler) + if (handler is ExtHandler) handler.handlers.flatMap(::tree) else emptyList()
        val categories =
            LogContext
                .getLogContext()
                .loggerNames
                .asSequence()
                .toList()
        return (listOf("") + categories).flatMap { Logger.getLogger(it).handlers.toList() }.flatMap(::tree).distinct()
    }

    private companion object {
        /** Later than the default priority of an observer. */
        const val AFTER_THE_OTHERS = Interceptor.Priority.LIBRARY_AFTER + 500
        val FLUSH_TIMEOUT: Duration = Duration.ofSeconds(2)
    }
}

private const val FLUSH_MARKER = "com.juanmaav.blueprint.log-flush"

/**
 * Waits until everything queued in [handler] has been written: the queue keeps the order, so it
 * has when a record put in now reaches the handlers behind it, which drop it. Given up at
 * [deadline]: an output that has stopped must not keep the application from ending.
 */
internal fun drain(
    handler: AsyncHandler,
    deadline: Long,
) {
    val reached = CountDownLatch(1)
    handler.handlers.forEach { behind ->
        val previous = behind.filter
        behind.filter =
            Filter { record ->
                if (record.loggerName != FLUSH_MARKER) return@Filter previous == null || previous.isLoggable(record)
                reached.countDown()
                false
            }
    }
    // On its own thread: putting it in the queue waits too, when the queue is full.
    Thread.ofVirtual().start { handler.publish(ExtLogRecord(Level.FATAL, "", FLUSH_MARKER).apply { loggerName = FLUSH_MARKER }) }
    reached.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
}
