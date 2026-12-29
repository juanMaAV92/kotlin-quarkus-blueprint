package com.juanmaav.blueprint.infra.config

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTimeout
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration

class HttpLogSanitizerTest {
    private val sanitizer = HttpLogSanitizer(listOf("User-Agent", "content-type", "Authorization", "cookie", "x-api-key"), 2048)

    private fun json(
        body: String,
        sanitizer: HttpLogSanitizer = this.sanitizer,
    ): String = body.toByteArray().let { sanitizer.body("application/json", it, it.size.toLong()) }

    @Test
    fun `emails in the query are masked, encoded or not`() {
        assertEquals("q=a***@x.com&page=2", sanitizer.query("q=ana@x.com&page=2"))
        assertEquals("q=a***%40x.com", sanitizer.query("q=ana%40x.com"))
        // The domain encoded too: only the decoded value shows there is an address.
        assertFalse(sanitizer.query("q=ana%40x%2Ecom")!!.contains("ana"))
        assertFalse(sanitizer.query("q=ana+spam%40x.com")!!.contains("ana"))
        assertFalse(sanitizer.query("ana@x.com")!!.contains("ana@"))
    }

    @Test
    fun `sensitive parameters are hidden entirely`() {
        assertEquals(
            "token=***&CODE=***&state=***&signature=***&key=***&access_token=***&client%5Fsecret=***&Password=***&keyword=a",
            sanitizer.query(
                "token=abc&CODE=1&state=2&signature=3&key=4&access_token=5&client%5Fsecret=6&Password=7&keyword=a",
            ),
        )
    }

    @Test
    fun `no query is no field, and what has a broken escape is hidden`() {
        assertNull(sanitizer.query(null))
        assertNull(sanitizer.query(""))
        // It cannot be decoded, so nobody can tell what it carries.
        assertEquals("a=***&token=***&b=1", sanitizer.query("a=ana%40x%2Ecom%zz&token=%&b=1"))
        assertEquals("***&***", sanitizer.query("tok%zzen=abc&ana%40x%2Ecom%zz"))
    }

    @Test
    fun `a value that carries a sensitive parameter is hidden, encoded or not`() {
        assertEquals("next=***&page=2", sanitizer.query("next=/cb?token=abc&page=2"))
        assertEquals("next=***", sanitizer.query("next=%2Fcb%3Fa%3D1%26access_token%3Dabc"))
        assertEquals("***", sanitizer.query("token%3Dabc"))
        assertEquals("next=%2Fcb%3Fpage%3D2", sanitizer.query("next=%2Fcb%3Fpage%3D2"))
    }

    @Test
    fun `an allowed header that carries a secret is hidden`() {
        val sanitizer = HttpLogSanitizer(listOf("x-csrf-token", "x-client-secret", "referer", "x-discount"), 2048)

        assertEquals(
            "x-csrf-token=***; x-client-secret=***; referer=***; referer=***; referer=https://x.com/?page=2; x-discount=100%",
            sanitizer.headers(
                listOf(
                    "X-CSRF-Token" to "abc",
                    "X-Client-Secret" to "abc",
                    "Referer" to "https://x.com/cb?a=1&code=abc",
                    "Referer" to "https://x.com/?next=%2Fcb%3Ftoken%3Dabc",
                    "Referer" to "https://x.com/?page=2",
                    "X-Discount" to "100%",
                ),
            ),
        )
        assertEquals("referer=https://x.com/?q=a***@x.com", sanitizer.headers(listOf("Referer" to "https://x.com/?q=ana%40x%2Ecom")))
        assertEquals("referer=50% listo; a***@x.com", sanitizer.headers(listOf("Referer" to "50% listo; ana%40x%2Ecom")))
    }

    @Test
    fun `a text of a JSON body that carries a credential is hidden`() {
        assertEquals(
            """{"detail":"***","cause":"code=42 page=2","api_key":"***"}""",
            json("""{"detail":"refused: access_token=abc","cause":"code=42 page=2","api_key":"abc"}"""),
        )
    }

    @Test
    fun `only allowed headers are written, whatever their case, and credentials never are`() {
        val headers =
            sanitizer.headers(
                listOf(
                    "USER-AGENT" to "curl/8 (ana@x.com)",
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer abc",
                    "Cookie" to "session=1",
                    "X-API-Key" to "k",
                    "X-Other" to "other",
                ),
            )

        assertEquals("user-agent=curl/8 (a***@x.com); content-type=application/json", headers)
    }

    @Test
    fun `a long text without anything to hide does not take long`() {
        val long = listOf("a", "a.", "a@", "%61").map { it.repeat(16_000 / it.length) }

        assertTimeout(Duration.ofMillis(500)) {
            long.forEach {
                sanitizer.query("q=$it")
                sanitizer.headers(listOf("user-agent" to it))
            }
        }
    }

    @Test
    fun `sensitive fields and emails of a JSON body are masked at any depth`() {
        val masked =
            json(
                """{"user":{"Password":"p1","email":"ana@x.com","contacts":[{"email":"bob@x.com","note":"write to eve@x.com"}]},
                   "token":{"value":"t1"},"age":30,"eva@x.com":true,"backup":{"email":"not-an-address"}}""",
            )

        val node = ObjectMapper().readTree(masked)
        assertEquals("***", node.at("/user/Password").asText())
        assertEquals("a***@x.com", node.at("/user/email").asText())
        assertEquals("b***@x.com", node.at("/user/contacts/0/email").asText())
        assertEquals("write to e***@x.com", node.at("/user/contacts/0/note").asText())
        assertEquals("***", node.at("/token").asText())
        assertEquals(30, node.at("/age").asInt())
        assertEquals("***", node.at("/backup/email").asText())
        assertFalse(masked.contains("eva@"), masked)
    }

    @Test
    fun `a body is cut after masking, so no half address is left`() {
        val body = """{"note":"${"x".repeat(10)} ana.maria@example.com"}"""
        // Wherever the cut falls.
        for (max in 1..body.length) {
            val cut = json(body, HttpLogSanitizer(emptyList(), max))
            assertFalse(cut.contains("na.m"), "max=$max: $cut")
        }
        val cut = json("""{"note":"ñññññññññ"}""", HttpLogSanitizer(emptyList(), 12))
        assertTrue(cut.endsWith("… [truncated]"), cut)
        assertTrue(cut.removeSuffix("… [truncated]").toByteArray().size <= 12, cut)
    }

    @Test
    fun `what is not JSON is only its type and size`() {
        val text = "password=abc ana@x.com".toByteArray()

        assertEquals("<text/plain, 22 bytes>", sanitizer.body("text/plain", text, 22))
        assertEquals("<application/json, 22 bytes>", sanitizer.body("application/json", text, 22))
        // Valid JSON followed by something else is not JSON.
        assertEquals("<application/json, 12 bytes>", json("""{"a":1} oops"""))
        // Too large, or not copied, or copied in part.
        assertEquals("<application/json, 70000 bytes>", sanitizer.body("application/json", null, 70000))
        assertEquals("<application/json, 90 bytes>", sanitizer.body("application/json", "{}".toByteArray(), 90))
        assertEquals("<unknown, unknown size>", sanitizer.body(null, null, null))
        assertEquals("<application/json, 65545 bytes>", json("""{"a":"${"x".repeat(65537)}"}"""))
    }
}
