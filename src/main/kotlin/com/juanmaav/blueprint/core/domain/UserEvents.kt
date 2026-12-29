package com.juanmaav.blueprint.core.domain

import com.juanmaav.blueprint.core.port.output.DomainEvent
import com.juanmaav.blueprint.core.port.output.EventName

@EventName("user.created")
data class UserCreated(
    val id: String,
    val name: String,
    val email: String,
) : DomainEvent

@EventName("user.updated")
data class UserUpdated(
    val id: String,
    val version: Long,
) : DomainEvent
