package com.juanmaav.blueprint.infra.config

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.databind.node.TextNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.juanmaav.platform.logger.DefaultRedactor

/** A body larger than this is neither copied nor parsed. */
internal const val MAX_PARSED_BODY_BYTES = 64 * 1024

/** What of a request can be written in a log line: no credentials and no whole email addresses. */
class HttpLogSanitizer(
    allowedHeaders: List<String>,
    private val maxBodyBytes: Int,
) {
    private val allowed = allowedHeaders.map { it.trim().lowercase() }.toSet() - CREDENTIAL_HEADERS
    private val mapper = jacksonObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    /** See [maskQuery]. */
    fun query(raw: String?): String? = raw?.takeIf { it.isNotEmpty() }?.let(::maskQuery)

    /** The allowed headers as one text, since a line has no nested fields: `name=value; name=value`. */
    fun headers(headers: Iterable<Pair<String, String>>): String? =
        headers
            .map { (name, value) -> name.lowercase() to value }
            .filter { (name, _) -> name in allowed }
            .joinToString("; ") { (name, value) -> "$name=${maskHeader(name, value)}" }
            .ifEmpty { null }

    /**
     * A JSON body, masked by field name and by email and then cut. Anything else, and what is too
     * large or was not copied whole (`bytes` null or shorter than [size]), is only its type and size.
     */
    fun body(
        contentType: String?,
        bytes: ByteArray?,
        size: Long?,
    ): String {
        val type = contentType?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() } ?: "unknown"
        val whole = bytes != null && bytes.size <= MAX_PARSED_BODY_BYTES && (size == null || size == bytes.size.toLong())
        val masked = if (whole && isJson(type)) runCatching { maskedJson(bytes) }.getOrNull() else null
        return masked?.let(::cut) ?: "<${maskEmails(type)}, ${size?.let { "$it bytes" } ?: "unknown size"}>"
    }

    private fun maskedJson(bytes: ByteArray): String? {
        val tree = mapper.readTree(bytes)
        return if (tree.isMissingNode) null else mapper.writeValueAsString(mask("", tree))
    }

    private fun mask(
        key: String,
        node: JsonNode,
    ): JsonNode =
        when {
            isSensitiveKey(key) || (node.isTextual && carriesSecret(node.asText(), ::isSensitiveKey)) ->
                TextNode(DefaultRedactor.MASK)
            node is ObjectNode ->
                mapper.createObjectNode().also { masked ->
                    node.properties().forEach { (name, value) -> masked.set<JsonNode>(maskEmails(name), mask(name, value)) }
                }
            node is ArrayNode -> mapper.createArrayNode().also { masked -> node.forEach { masked.add(mask(key, it)) } }
            node.isNull -> node
            else -> {
                val value: Any =
                    if (node.isNumber) {
                        node.numberValue()
                    } else if (node.isBoolean) {
                        node.booleanValue()
                    } else {
                        node.asText()
                    }
                val safe = PersonalDataRedactor.redact(key, value)
                if (safe == value) node else TextNode(safe.toString())
            }
        }

    // Between code points. What it cuts is already masked.
    private fun cut(text: String): String {
        var bytes = 0
        var end = 0
        while (end < text.length) {
            val codePoint = text.codePointAt(end)
            bytes += String(Character.toChars(codePoint)).toByteArray().size
            if (bytes > maxBodyBytes) return text.substring(0, end) + TRUNCATED
            end += Character.charCount(codePoint)
        }
        return text
    }

    private fun isJson(type: String) = type.lowercase().let { it.endsWith("/json") || it.endsWith("+json") }

    private companion object {
        const val TRUNCATED = "… [truncated]"

        val CREDENTIAL_HEADERS =
            setOf("authorization", "proxy-authorization", "cookie", "set-cookie", "x-api-key", "x-auth-token", "x-internal-auth")
    }
}
