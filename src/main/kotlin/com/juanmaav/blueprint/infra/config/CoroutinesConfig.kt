package com.juanmaav.blueprint.infra.config

import com.juanmaav.blueprint.core.usecase.BackgroundScope
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Disposes
import jakarta.enterprise.inject.Produces
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Application-wide coroutine scope for fire-and-forget work (e.g. async saga steps).
 * SupervisorJob so one failed task never cancels its siblings; cancelled on shutdown.
 */
@ApplicationScoped
class CoroutinesConfig {
    @Produces
    @BackgroundScope
    @ApplicationScoped
    fun backgroundScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun dispose(
        @Disposes @BackgroundScope scope: CoroutineScope,
    ) {
        scope.cancel()
    }
}
