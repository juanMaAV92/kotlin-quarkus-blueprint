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

    // As wide as the columns, which count characters: one emoji is one.
    @Test
    fun `should fail with what the database cannot store`() {
        val fits = "😀".repeat(255)
        assertDoesNotThrow { UserRules.ensureValid(name = fits, email = "@".repeat(255), age = 18) }

        val ex = assertThrows<PlatformException> { UserRules.ensureValid(name = "a$fits", email = "@$fits", age = 18) }
        assertEquals(listOf("Name must have at most 255 characters", "Email must have at most 255 characters"), ex.messages)

        val control = assertThrows<PlatformException> { UserRules.ensureValid(name = "a\u0000", email = "a@\nb", age = 18) }
        assertEquals(listOf("Name has characters that are not allowed", "Email has characters that are not allowed"), control.messages)
    }
}
