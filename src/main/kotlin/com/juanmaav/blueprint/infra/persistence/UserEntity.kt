package com.juanmaav.blueprint.infra.persistence

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version
import org.hibernate.annotations.DynamicUpdate
import java.util.UUID

/** JPA mapping of `users`. Never leaves this package: the core works with [User] only. */
@Entity
@Table(name = "users")
@DynamicUpdate
class UserEntity {
    @Id
    var id: UUID? = null

    @Column(nullable = false)
    var name: String = ""

    @Column(nullable = false)
    var email: String = ""

    @Column(nullable = false)
    var age: Int = 0

    @Version
    @Column(nullable = false)
    var version: Long = 0

    @Column(name = "account_id", length = 64)
    var accountId: String? = null
}
