package com.juanmaav.blueprint.infra.persistence

import io.quarkus.hibernate.orm.panache.kotlin.PanacheRepositoryBase
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

@ApplicationScoped
class UserJpaRepository : PanacheRepositoryBase<UserEntity, UUID>
