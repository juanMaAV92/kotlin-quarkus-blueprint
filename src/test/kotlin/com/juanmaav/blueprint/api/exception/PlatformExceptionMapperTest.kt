package com.juanmaav.blueprint.api.exception

import com.juanmaav.platform.exception.ErrorKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PlatformExceptionMapperTest {
    @Test
    fun `every kind has its status`() {
        val expected =
            mapOf(
                ErrorKind.VALIDATION to 400,
                ErrorKind.UNAUTHORIZED to 401,
                ErrorKind.FORBIDDEN to 403,
                ErrorKind.NOT_FOUND to 404,
                ErrorKind.CONFLICT to 409,
                ErrorKind.INTERNAL to 500,
                ErrorKind.UNAVAILABLE to 503,
                ErrorKind.TIMEOUT to 504,
            )
        assertEquals(ErrorKind.entries.toSet(), expected.keys)
        expected.forEach { (kind, status) -> assertEquals(status, statusFor(kind), "kind $kind") }
    }
}
