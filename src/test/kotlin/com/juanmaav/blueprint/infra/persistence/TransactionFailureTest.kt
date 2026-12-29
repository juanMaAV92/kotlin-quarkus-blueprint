package com.juanmaav.blueprint.infra.persistence

import io.quarkus.narayana.jta.QuarkusTransactionException
import jakarta.transaction.SystemException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import java.io.IOException

class TransactionFailureTest {
    @Test
    fun `the block's exception is restored when Quarkus only wrapped it`() {
        val thrown = IOException("checked")

        assertSame(thrown, failureToRethrow(thrown, QuarkusTransactionException(thrown)))
    }

    @Test
    fun `a rollback failure is not hidden by the block's exception`() {
        val thrown = IOException("checked")
        val rollbackFailed = QuarkusTransactionException(SystemException("rollback failed"))

        val result = failureToRethrow(thrown, rollbackFailed)

        assertSame(rollbackFailed, result)
        assertEquals(listOf<Throwable>(thrown), result.suppressed.toList())
    }

    @Test
    fun `a commit failure is kept as is when the block did not fail`() {
        val commitFailed = QuarkusTransactionException(SystemException("commit failed"))

        val result = failureToRethrow(null, commitFailed)

        assertSame(commitFailed, result)
        assertEquals(0, result.suppressed.size)
    }
}
