package com.juanmaav.blueprint.core.domain

import com.juanmaav.platform.exception.PlatformException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows

class UserRulesTest {
    @Test
    fun `should pass with valid data`() {
        assertDoesNotThrow { UserRules.ensureValid(name = "Juan", email = "juan@test.com", age = 25) }
    }

    @Test
    fun `should fail with all validation errors`() {
        val ex = assertThrows<PlatformException> { UserRules.ensureValid(name = "", email = "invalid", age = 15) }

        assertEquals("VALIDATION_FAILED", ex.code)
        assertEquals(3, ex.messages.size)
    }
}
