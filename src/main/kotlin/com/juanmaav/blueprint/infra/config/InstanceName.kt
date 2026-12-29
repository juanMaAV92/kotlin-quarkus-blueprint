package com.juanmaav.blueprint.infra.config

import org.eclipse.microprofile.config.spi.ConfigSource
import java.net.InetAddress

/**
 * The `instance` of every line: `HOSTNAME`, which containers set; else the name of this host, since a
 * shell may not export it; else `unknown`.
 */
internal fun instanceName(
    env: Map<String, String> = System.getenv(),
    hostName: () -> String = { InetAddress.getLocalHost().hostName },
): String =
    env["HOSTNAME"]?.takeIf { it.isNotBlank() }
        ?: runCatching(hostName).getOrNull()?.takeIf { it.isNotBlank() }
        ?: "unknown"

/**
 * [instanceName] as the property `app.instance`, for the lines quarkus-logging-json writes while the
 * app starts. Registered in META-INF/services.
 */
class InstanceConfigSource : ConfigSource {
    private val instance by lazy { instanceName() }

    override fun getName(): String = "instance-name"

    // Below every other source: any of them may still set the property.
    override fun getOrdinal(): Int = 1

    override fun getPropertyNames(): Set<String> = setOf(PROPERTY)

    override fun getValue(propertyName: String): String? = if (propertyName == PROPERTY) instance else null

    private companion object {
        const val PROPERTY = "app.instance"
    }
}
