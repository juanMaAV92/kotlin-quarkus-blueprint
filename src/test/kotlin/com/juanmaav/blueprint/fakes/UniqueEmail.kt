package com.juanmaav.blueprint.fakes

import java.util.UUID

/** Emails are unique and the test database is shared between classes: never reuse a literal one. */
fun uniqueEmail(prefix: String = "user"): String = "$prefix-${UUID.randomUUID()}@test.com"
