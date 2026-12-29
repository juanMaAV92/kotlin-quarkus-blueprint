package com.juanmaav.blueprint.infra.client

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager

class WireMockAccountResource : QuarkusTestResourceLifecycleManager {
    private lateinit var server: WireMockServer

    override fun start(): Map<String, String> {
        // Templating: the stubbed account id is derived from the request's key, to tell accounts apart.
        server = WireMockServer(options().dynamicPort().globalTemplating(true))
        server.start()
        return mapOf(
            "quarkus.rest-client.account.url" to server.baseUrl(),
            // Short, so the timeout test does not wait twice five seconds.
            "quarkus.rest-client.account.read-timeout" to "1000",
        )
    }

    override fun inject(testInjector: QuarkusTestResourceLifecycleManager.TestInjector) {
        testInjector.injectIntoFields(server, QuarkusTestResourceLifecycleManager.TestInjector.MatchesType(WireMockServer::class.java))
    }

    override fun stop() {
        server.stop()
    }
}
