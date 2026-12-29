package com.juanmaav.blueprint.api.jobs

import io.quarkus.scheduler.ScheduledExecution
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock

class JobsDisabledTest {
    private val execution = mock<ScheduledExecution>()

    @Test
    fun `skips every execution when jobs are disabled`() {
        assertTrue(JobsDisabled(enabled = false).test(execution))
    }

    @Test
    fun `runs when jobs are enabled`() {
        assertFalse(JobsDisabled(enabled = true).test(execution))
    }
}
