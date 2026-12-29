package com.juanmaav.blueprint.api.jobs

import io.quarkus.scheduler.ScheduledExecution
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock

class OutboxRelayDisabledTest {
    private val execution = mock<ScheduledExecution>()

    @Test
    fun `skips every execution when the relay is disabled`() {
        assertTrue(OutboxRelayDisabled(enabled = false).test(execution))
    }

    @Test
    fun `runs when the relay is enabled`() {
        assertFalse(OutboxRelayDisabled(enabled = true).test(execution))
    }
}
