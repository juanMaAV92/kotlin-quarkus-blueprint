package com.juanmaav.blueprint.infra.client

import com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2
import com.github.tomakehurst.wiremock.http.ResponseDefinition
import com.github.tomakehurst.wiremock.stubbing.ServeEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Orders two concurrent requests to a stub server. The one stubbed as [HELD] is not answered until
 * the test calls [open]; the one stubbed as [AFTER_HELD] only once the held one has arrived.
 */
object RequestGate : ResponseDefinitionTransformerV2 {
    const val HELD = "held"
    const val AFTER_HELD = "after-held"
    private const val ROLE = "role"

    @Volatile
    private var arrived = CountDownLatch(1)

    @Volatile
    private var opened = CountDownLatch(1)

    private val held = AtomicInteger()

    /** How many held requests arrived. The journal of the server only shows them once answered. */
    val heldRequests: Int get() = held.get()

    fun reset() {
        open()
        held.set(0)
        arrived = CountDownLatch(1)
        opened = CountDownLatch(1)
    }

    fun open() = opened.countDown()

    fun parameters(role: String): Map<String, Any> = mapOf(ROLE to role)

    override fun getName() = "request-gate"

    override fun applyGlobally() = false

    // Both waits are bounded, so that a broken test ends instead of hanging the server.
    override fun transform(serveEvent: ServeEvent): ResponseDefinition {
        when (serveEvent.transformerParameters.getString(ROLE)) {
            HELD -> {
                held.incrementAndGet()
                arrived.countDown()
                opened.await(30, TimeUnit.SECONDS)
            }
            AFTER_HELD -> check(arrived.await(10, TimeUnit.SECONDS)) { "the held request never arrived" }
        }
        return serveEvent.responseDefinition
    }
}
