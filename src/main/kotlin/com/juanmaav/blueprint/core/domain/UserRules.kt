package com.juanmaav.blueprint.core.domain

import com.juanmaav.platform.validation.validate

/** Business rules shared by create and update. */
object UserRules {
    fun ensureValid(
        name: String,
        email: String,
        age: Int,
    ) {
        validate(Triple(name, email, age)) {
            check(name.isNotBlank()) { "Name is required" }
            check(email.contains("@")) { "Invalid email format" }
            check(age >= 18) { "User must be at least 18 years old" }
        }
    }
}
