package com.juanmaav.blueprint.core.port.output

import com.juanmaav.platform.exception.ErrorKind
import com.juanmaav.platform.exception.PlatformException

/**
 * The only way to open a database transaction. Keep the block short and local: no HTTP calls
 * inside (a client filter rejects them), since the block holds a connection until it returns.
 *
 * In a [read] the database rejects every write. In both [write] and [read], loaded data is
 * read-only: nothing becomes dirty by being read, and only the repository's explicit writes
 * reach the database.
 *
 * Nesting: a call inside another one joins the outer transaction and never opens a second one.
 * A [read] inside a [write] leaves it writable. If a nested block fails, the whole transaction
 * rolls back, even when the caller catches the exception; from then on, and after a timeout,
 * further nested calls fail with [IllegalStateException].
 *
 * An error first raised at commit (a constraint, an optimistic lock) reaches the caller
 * untranslated: adapters flush inside the block, so they can translate it there.
 *
 * When the database is saturated, both fail fast with [DatabaseBusyException] instead of queueing.
 */
interface Transactions {
    /** Commits when [block] returns; rolls back on any exception, checked ones included. */
    fun <T> write(block: () -> T): T

    /** Read-only, in the database too. A [write] inside a [read] fails with [IllegalStateException]. */
    fun <T> read(block: () -> T): T
}

/** No database capacity for this request right now: the caller may try again shortly. */
class DatabaseBusyException(
    cause: Throwable? = null,
) : PlatformException(
        code = "DATABASE_BUSY",
        message = "The database is busy, try again shortly",
        kind = ErrorKind.UNAVAILABLE,
        cause = cause,
    )
