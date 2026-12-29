package com.juanmaav.blueprint.infra.client

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager

/** One server standing for both services a profile asks: their paths do not overlap. */
class WireMockProfileResource : QuarkusTestResourceLifecycleManager {
    private lateinit var server: WireMockServer

    override fun start(): Map<String, String> {
        server = WireMockServer(options().dynamicPort().extensions(RequestGate))
        server.start()
        return mapOf(
            "quarkus.rest-client.account.url" to server.baseUrl(),
            "quarkus.rest-client.notification.url" to server.baseUrl(),
        )
    }

    override fun inject(testInjector: QuarkusTestResourceLifecycleManager.TestInjector) {
        testInjector.injectIntoFields(server, QuarkusTestResourceLifecycleManager.TestInjector.MatchesType(WireMockServer::class.java))
    }

    override fun stop() {
        server.stop()
    }
}
