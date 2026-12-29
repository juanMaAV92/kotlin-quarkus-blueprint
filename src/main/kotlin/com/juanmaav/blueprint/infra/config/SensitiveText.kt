package com.juanmaav.blueprint.infra.config

import com.juanmaav.platform.logger.DefaultRedactor
import java.net.URLDecoder

/*
 * What of a URL, a header or a text can be written in a log line or in a span: no credentials and
 * no whole email addresses, percent-encoded or not.
 */

/** Names that are hidden in a URL or a header besides those of [DefaultRedactor], and only if they match as a whole. */
private val SENSITIVE_PARAMETERS = setOf("token", "code", "state", "signature", "key")

private const val NOT_IN_A_NAME = " \t&?#;,\"'()"

internal fun isSensitiveKey(name: String): Boolean = DefaultRedactor.redact(name, "") == DefaultRedactor.MASK

private fun isSensitiveParameter(name: String): Boolean = name.lowercase() in SENSITIVE_PARAMETERS || isSensitiveKey(name)

/**
 * Whether there is a `name=value` anywhere in [text] whose name is [sensitive]. Not a regex: over a
 * long text without `=` it takes quadratic time.
 */
internal fun carriesSecret(
    text: String,
    sensitive: (String) -> Boolean = ::isSensitiveParameter,
): Boolean = text.split('=').dropLast(1).any { before -> sensitive(before.takeLastWhile { it !in NOT_IN_A_NAME }) }

/**
 * The raw query string, with sensitive values hidden and emails masked. Also hidden is a value
 * that carries a sensitive parameter inside, as the address to go back to does, and whatever
 * has a broken escape: nobody can tell what is in it.
 */
internal fun maskQuery(raw: String): String =
    raw.split('&').joinToString("&") { parameter ->
        val name = parameter.substringBefore('=')
        val decodedName = decode(name)
        when {
            decodedName == null -> DefaultRedactor.MASK
            '=' !in parameter -> maskEncoded(parameter)
            isSensitiveParameter(decodedName) -> "${maskEncoded(name)}=${DefaultRedactor.MASK}"
            else -> "${maskEncoded(name)}=${maskEncoded(parameter.substringAfter('='))}"
        }
    }

/** A whole URL: its query as [maskQuery] does, without the fragment, and the emails of the rest. */
internal fun maskUrl(url: String): String {
    val address = url.substringBefore('#')
    val beforeQuery = maskEncodedEmails(address.substringBefore('?'))
    return if ('?' in address) "$beforeQuery?${maskQuery(address.substringAfter('?'))}" else beforeQuery
}

/** The value of a header or a path. A `%` that is not an escape is normal there. */
internal fun maskEncodedEmails(text: String): String {
    val masked = maskEmails(text)
    val decoded = decodeLoosely(masked)
    // As it came, unless once decoded it still shows an address: then decoded and masked.
    return if (maskEmails(decoded) == decoded) masked else maskEmails(decodeLoosely(text))
}

internal fun maskHeader(
    name: String,
    value: String,
): String {
    val hidden = isSensitiveKey(name) || carriesSecret(value) || carriesSecret(decodeLoosely(value))
    return if (hidden) DefaultRedactor.MASK else maskEncodedEmails(value)
}

private fun maskEncoded(text: String): String {
    val decoded = decode(text)
    return if (decoded == null || carriesSecret(decoded)) DefaultRedactor.MASK else maskEncodedEmails(text)
}

private val STRAY_PERCENT = Regex("%(?![0-9A-Fa-f]{2})")

/** Free text, where a `%` that is not an escape stands for itself and must not hide the escapes next to it. */
private fun decodeLoosely(text: String): String = decode(STRAY_PERCENT.replace(text, "%25")) ?: text

// `+` stays: read as a space it would split an address and leave half of it unmasked.
// Null with a broken escape.
private fun decode(text: String): String? = runCatching { URLDecoder.decode(text.replace("+", "%2B"), Charsets.UTF_8) }.getOrNull()
