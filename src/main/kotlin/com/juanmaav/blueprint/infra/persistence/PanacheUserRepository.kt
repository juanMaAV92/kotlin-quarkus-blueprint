package com.juanmaav.blueprint.infra.persistence

import com.juanmaav.blueprint.core.domain.Page
import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.domain.UserEmailTakenException
import com.juanmaav.blueprint.core.domain.UserNotFoundException
import com.juanmaav.blueprint.core.domain.UserVersionConflictException
import com.juanmaav.blueprint.core.port.output.UserRepository
import io.quarkus.panache.common.Sort
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.OptimisticLockException
import org.hibernate.Session
import org.hibernate.StaleStateException
import org.hibernate.exception.ConstraintViolationException
import io.quarkus.panache.common.Page as PanachePage

@ApplicationScoped
class PanacheUserRepository(
    private val jpa: UserJpaRepository,
) : UserRepository {
    override fun insert(user: User): User {
        val entity = user.toNewEntity()
        jpa.persist(entity)
        flushTranslatingTakenEmail()
        return entity.toDomain()
    }

    override fun update(user: User): User {
        val entity = parseId(user.id)?.let { jpa.findById(it) } ?: throw UserNotFoundException(user.id)
        val loadedVersion = entity.version
        if (user.version != null && user.version != loadedVersion) {
            throw UserVersionConflictException(user.id, user.version, loadedVersion)
        }
        // The session is read-only by default. Make the entity writable BEFORE changing it:
        // Hibernate snapshots its state at this point, so the changes below are what gets flushed.
        jpa.getEntityManager().unwrap(Session::class.java).setReadOnly(entity, false)
        entity.name = user.name
        entity.email = user.email
        entity.age = user.age
        entity.accountId = user.accountId
        try {
            // Flush here so a concurrent write surfaces as a domain conflict, not at commit time.
            flushTranslatingTakenEmail()
        } catch (e: OptimisticLockException) {
            throw concurrentWrite(user, loadedVersion)
        } catch (e: StaleStateException) {
            throw concurrentWrite(user, loadedVersion)
        }
        return entity.toDomain()
    }

    // Conditional updates, not the entity: the database checks and writes in one step, on the
    // current row, with no version read beforehand to go stale.
    override fun linkAccount(
        id: String,
        accountId: String,
    ): Boolean {
        val userId = parseId(id) ?: return false
        return jpa.update("accountId = ?1, version = version + 1 where id = ?2 and accountId is null", accountId, userId) == 1
    }

    override fun unlinkAccount(
        id: String,
        accountId: String,
    ) {
        val userId = parseId(id) ?: return
        jpa.update("accountId = null, version = version + 1 where id = ?1 and accountId = ?2", userId, accountId)
    }

    // The database decides whether an email is free: asking first would leave a window between the
    // question and the write. Flushing here makes its answer surface inside the adapter.
    private fun flushTranslatingTakenEmail() {
        try {
            jpa.flush()
        } catch (e: ConstraintViolationException) {
            throw if (e.constraintName == EMAIL_CONSTRAINT) UserEmailTakenException(e) else e
        }
    }

    // Another transaction committed between our load and our flush. The session is now
    // rollback-only, so the current version is not re-read: the conflict carries no currentVersion.
    private fun concurrentWrite(
        user: User,
        loadedVersion: Long,
    ) = UserVersionConflictException(user.id, user.version ?: loadedVersion, null)

    override fun findById(id: String): User? = parseId(id)?.let { jpa.findById(it) }?.toDomain()

    override fun findAll(
        page: Int,
        limit: Int,
    ): Page<User> {
        val safePage = page.coerceAtLeast(1)
        val safeLimit = limit.coerceIn(1, MAX_LIMIT)
        val items =
            jpa
                .findAll(Sort.by("id"))
                .page(PanachePage.of(safePage - 1, safeLimit))
                .list()
                .map { it.toDomain() }
        return Page(items = items, page = safePage, limit = safeLimit, total = jpa.count())
    }

    private companion object {
        const val MAX_LIMIT = 100

        /** As named in the migration. */
        const val EMAIL_CONSTRAINT = "uq_users_email"
    }
}
