package com.juanmaav.blueprint.core.usecase

import jakarta.inject.Qualifier

/**
 * Qualifies the application-wide coroutine scope used for fire-and-forget work
 * (e.g. async saga steps). A qualifier is required because Quarkus already exposes
 * its own unqualified [kotlinx.coroutines.CoroutineScope] beans.
 */
@Qualifier
@Retention(AnnotationRetention.RUNTIME)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.FIELD,
    AnnotationTarget.VALUE_PARAMETER,
)
annotation class BackgroundScope
