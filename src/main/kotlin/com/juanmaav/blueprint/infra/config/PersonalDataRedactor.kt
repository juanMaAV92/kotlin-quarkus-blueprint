package com.juanmaav.blueprint.infra.config

import com.juanmaav.platform.logger.DefaultRedactor
import com.juanmaav.platform.logger.Redactor
import com.juanmaav.platform.logger.StructuredLogger
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span

/*
 * Keeps email addresses out of logs and spans, wherever they are written as free text. An address
 * keeps its first character and its domain: `a***@x.com`. Addresses with the @ URL-encoded are
 * recognised too (`a***%40x.com`). A quoted local part (`"ana smith"@x.com`) is not, by decision.
 */

// A character of the part before the @. The quantifier over it is lazy, so that it stops at an
// encoded %40; the lookbehind makes a match start only where such a run starts, so one pass is enough.
private const val LOCAL = """[^\s@"'<>(){}\[\],;:=&?/\\|]"""
private val EMAIL = Regex("""(?<!$LOCAL)($LOCAL)$LOCAL*?(@|%40)([\p{L}\p{N}.\-]*\.\p{L}{2,})""")

private fun mayHoldEmail(text: String) = '@' in text || "%40" in text

internal fun maskEmails(text: String): String = if (mayHoldEmail(text)) EMAIL.replace(text, "$1***$2$3") else text

/**
 * [DefaultRedactor], plus: any value with an email inside is masked, and the value of an `email`
 * attribute that is not as a whole an address is hidden entirely (`bad@address` too).
 *
 * Numbers, booleans and null are returned as such. Anything else is returned as the text that was
 * inspected: the object itself would be turned into text a second time by the logger, which may
 * not give the same.
 */
object PersonalDataRedactor : Redactor {
    override fun redact(
        key: String,
        value: Any?,
    ): Any? {
        val safe = DefaultRedactor.redact(key, value) ?: return null
        val isEmailKey = key.equals("email", ignoreCase = true)
        if (safe is Number || safe is Boolean) return if (isEmailKey) DefaultRedactor.MASK else safe
        // An object or a map is written as its text, so that is what has to be masked.
        val text = safe.toString()
        if (isEmailKey && !EMAIL.matches(text)) return DefaultRedactor.MASK
        return maskEmails(text)
    }
}

/** Masks the message of every line; the library only hands the attributes to the redactor. */
internal class MaskingLogger(
    private val delegate: StructuredLogger,
) : StructuredLogger {
    override fun fatal(
        step: String,
        message: String,
        attributes: Map<String, Any?>,
    ) = delegate.fatal(step, maskEmails(message), attributes)

    override fun error(
        step: String,
        message: String,
        error: Throwable?,
        attributes: Map<String, Any?>,
    ) = delegate.error(step, maskEmails(message), error, attributes)

    override fun warn(
        step: String,
        message: String,
        attributes: Map<String, Any?>,
    ) = delegate.warn(step, maskEmails(message), attributes)

    override fun info(
        step: String,
        message: String,
        attributes: Map<String, Any?>,
    ) = delegate.info(step, maskEmails(message), attributes)

    override fun debug(
        step: String,
        message: String,
        attributes: Map<String, Any?>,
    ) = delegate.debug(step, maskEmails(message), attributes)
}

/** As [Span.recordException], with the emails of the message and of the stack trace masked. */
internal fun Span.recordMasked(error: Throwable) {
    addEvent(
        "exception",
        Attributes.of(
            AttributeKey.stringKey("exception.type"),
            error.javaClass.name,
            AttributeKey.stringKey("exception.message"),
            maskEmails(runCatching { error.message }.getOrNull().orEmpty()),
            AttributeKey.stringKey("exception.stacktrace"),
            maskEmails(runCatching { error.stackTraceToString() }.getOrNull().orEmpty()),
        ),
    )
}
