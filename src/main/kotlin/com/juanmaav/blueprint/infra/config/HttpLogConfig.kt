package com.juanmaav.blueprint.infra.config

import io.smallrye.config.ConfigMapping
import io.smallrye.config.WithDefault

/** The lines written for each HTTP request, incoming (`http.server`) and outgoing (`http.client`). */
@ConfigMapping(prefix = "app.http-log")
interface HttpLogConfig {
    /** Whether incoming requests are logged. Outgoing ones have their own switches, [clients]. */
    @WithDefault("true")
    fun enabled(): Boolean

    /** By the `configKey` of each REST client. The calls of one that is not listed are not logged. */
    fun clients(): Map<String, Client>

    /** The headers that are written. Those that carry credentials never are, listed or not. */
    @WithDefault("user-agent,content-type")
    fun headers(): List<String>

    /** Whether the body of a request answered with 400 or more is written, masked. */
    @WithDefault("false")
    fun errorBody(): Boolean

    @WithDefault("2048")
    fun errorBodyMaxBytes(): Int

    interface Client {
        @WithDefault("false")
        fun enabled(): Boolean
    }
}
