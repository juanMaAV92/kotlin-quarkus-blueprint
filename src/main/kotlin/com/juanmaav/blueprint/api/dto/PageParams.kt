package com.juanmaav.blueprint.api.dto

import com.juanmaav.platform.exception.ErrorKind
import com.juanmaav.platform.exception.PlatformException

/** The page that a list request asks for. */
data class PageParams(
    val page: Int,
    val limit: Int,
) {
    companion object {
        private const val DEFAULT_LIMIT = 10
        private const val MAX_LIMIT = 100

        /**
         * Reads the query parameters; a missing or empty one takes its default. They come as text because
         * JAX-RS answers 404 to a number it cannot read. What is wrong fails as `VALIDATION_FAILED`.
         */
        fun of(
            page: String?,
            limit: String?,
        ): PageParams {
            val messages = mutableListOf<String>()
            val params = PageParams(messages.read("page", page, 1, Int.MAX_VALUE), messages.read("limit", limit, DEFAULT_LIMIT, MAX_LIMIT))
            // The database takes the offset as an Int.
            if (messages.isEmpty() && (params.page - 1).toLong() * params.limit > Int.MAX_VALUE) messages += "page is too large"
            if (messages.isNotEmpty()) throw PlatformException("VALIDATION_FAILED", messages, ErrorKind.VALIDATION)
            return params
        }

        private fun MutableList<String>.read(
            name: String,
            raw: String?,
            default: Int,
            max: Int,
        ): Int {
            val value = if (raw.isNullOrEmpty()) default else raw.toIntOrNull()
            when {
                value == null -> this += "$name must be an integer"
                value < 1 -> this += "$name must be at least 1"
                value > max -> this += "$name must be at most $max"
            }
            return value ?: default
        }
    }
}
