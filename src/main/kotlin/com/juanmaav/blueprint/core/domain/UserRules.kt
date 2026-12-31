package com.juanmaav.blueprint.core.domain

import com.juanmaav.platform.validation.validate

/** Business rules shared by create and update. */
object UserRules {
    /** As wide as the columns, which count characters (code points). */
    private const val MAX_LENGTH = 255

    private fun String.fits() = codePointCount(0, length) <= MAX_LENGTH

    fun ensureValid(
        name: String,
        email: String,
        age: Int,
    ) {
        validate(Triple(name, email, age)) {
            check(name.isNotBlank()) { "Name is required" }
            check(name.fits()) { "Name must have at most 255 characters" }
            check(name.none(Char::isISOControl)) { "Name has characters that are not allowed" }
            check(email.contains("@")) { "Invalid email format" }
            check(email.fits()) { "Email must have at most 255 characters" }
            check(email.none(Char::isISOControl)) { "Email has characters that are not allowed" }
            check(age >= 18) { "User must be at least 18 years old" }
        }
    }
}
