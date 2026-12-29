package com.juanmaav.blueprint.infra.config

import com.juanmaav.platform.logger.DefaultRedactor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import java.time.Duration

class PersonalDataRedactorTest {
    private fun redact(
        key: String,
        value: Any?,
    ) = PersonalDataRedactor.redact(key, value)

    @Test
    fun `an email inside any text keeps its first letter and its domain`() {
        assertEquals("a***@x.com", redact("to", "ana@x.com"))
        assertEquals(
            "Key (email)=(j***@mail.example.co) and <b***@x.org>.",
            redact("detail", "Key (email)=(john.doe+news@mail.example.co) and <bob@x.org>."),
        )
        assertEquals("/users?email=a***%40x.com&page=1", redact("path", "/users?email=ana%40x.com&page=1"))
        assertEquals("ñ***@correo.es", redact("to", "ñandú@correo.es"))
    }

    @Test
    fun `an object is masked by what would be written of it`() {
        data class Contact(
            val email: String,
        )

        assertEquals("Contact(email=a***@x.com)", redact("contact", Contact("ana@x.com")))
        assertEquals("{to=a***@x.com}", redact("details", mapOf("to" to "ana@x.com")))
    }

    @Test
    fun `an email attribute that is not an email is hidden entirely`() {
        assertEquals(DefaultRedactor.MASK, redact("email", "not-an-address"))
        assertEquals(DefaultRedactor.MASK, redact("Email", 42))
        assertNull(redact("email", null))
    }

    @Test
    fun `an email attribute is hidden entirely unless the whole of it is an address`() {
        assertEquals(DefaultRedactor.MASK, redact("email", "bad@address"))
        assertEquals(DefaultRedactor.MASK, redact("email", "bad@address, ana@x.com"))
        assertEquals("a***@x.com", redact("email", "ana@x.com"))
        assertEquals("a***%40x.com", redact("email", "ana%40x.com"))
    }

    @Test
    fun `a URL-encoded address is recognised in free text`() {
        assertEquals("GET /users/a***%40x.com failed", redact("detail", "GET /users/ana%40x.com failed"))
    }

    @Test
    fun `an object is read once and replaced by what was read`() {
        var reads = 0
        val changing =
            object {
                override fun toString() = if (reads++ == 0) "no address" else "ana@x.com"
            }

        assertEquals("no address", redact("contact", changing))
        assertEquals(1, reads)
    }

    @Test
    fun `the rest is left to the default redactor`() {
        assertEquals(DefaultRedactor.MASK, redact("password", "ana@x.com"))
        assertEquals("at java.lang.Object@1a2b3c", redact("trace", "at java.lang.Object@1a2b3c"))
        assertEquals("@Inject", redact("note", "@Inject"))
        assertEquals(7, redact("count", 7))
        assertEquals(true, redact("ok", true))
    }

    @Test
    fun `a long text is masked in one pass`() {
        val text = "a".repeat(200_000) + " @ " + "b@".repeat(20_000)

        assertTimeoutPreemptively(Duration.ofSeconds(2)) { redact("stack_trace", text) }
    }
}
