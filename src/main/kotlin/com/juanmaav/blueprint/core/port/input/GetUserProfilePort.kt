package com.juanmaav.blueprint.core.port.input

import com.juanmaav.blueprint.core.domain.UserProfile

interface GetUserProfilePort {
    fun execute(userId: String): UserProfile
}
