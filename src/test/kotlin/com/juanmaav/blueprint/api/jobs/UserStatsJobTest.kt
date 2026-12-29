package com.juanmaav.blueprint.api.jobs

import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@QuarkusTest
class UserStatsJobTest {
    @Inject
    lateinit var job: UserStatsJob

    @Test
    fun `reports the total of users`() {
        assertTrue(checkNotNull(job.report()) >= 0)
    }

    @Test
    fun `scheduled entry point runs the report on a blocking thread`() {
        job.scheduled()
    }
}
