package com.juanmaav.blueprint.infra.persistence

import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.port.output.UserRepository
import io.opentelemetry.api.trace.Span
import jakarta.annotation.Priority
import jakarta.decorator.Decorator
import jakarta.decorator.Delegate
import jakarta.enterprise.inject.Any
import jakarta.inject.Inject
import jakarta.transaction.Status
import jakarta.transaction.TransactionSynchronizationRegistry
import java.util.concurrent.ConcurrentHashMap

/** Where a `findById` ran: recorded on the persistence path of the real endpoints. */
data class PersistenceObservation(
    val virtualThread: Boolean,
    val traceId: String,
    val inTransaction: Boolean,
)

object PersistenceObservations {
    val byUserId = ConcurrentHashMap<String, PersistenceObservation>()
}

/** Test-only observer around the real repository. It changes nothing: it only records. */
@Decorator
@Priority(1)
class ObservingUserRepository
    @Inject
    constructor(
        @param:Delegate @param:Any private val delegate: UserRepository,
        private val registry: TransactionSynchronizationRegistry,
    ) : UserRepository by delegate {
        override fun findById(id: String): User? {
            PersistenceObservations.byUserId[id] =
                PersistenceObservation(
                    virtualThread = Thread.currentThread().isVirtual,
                    traceId = Span.current().spanContext.traceId,
                    inTransaction = registry.transactionStatus == Status.STATUS_ACTIVE,
                )
            return delegate.findById(id)
        }
    }
