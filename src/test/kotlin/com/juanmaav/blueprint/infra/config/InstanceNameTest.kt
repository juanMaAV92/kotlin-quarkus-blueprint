package com.juanmaav.blueprint.infra.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.net.UnknownHostException

class InstanceNameTest {
    @Test
    fun `HOSTNAME names the instance`() {
        assertEquals("pod-1", instanceName(mapOf("HOSTNAME" to "pod-1")) { "host" })
    }

    @Test
    fun `without HOSTNAME it is the name of the host`() {
        assertEquals("host", instanceName(emptyMap()) { "host" })
        assertEquals("host", instanceName(mapOf("HOSTNAME" to " ")) { "host" })
    }

    @Test
    fun `without either it is unknown`() {
        assertEquals("unknown", instanceName(emptyMap()) { throw UnknownHostException() })
        assertEquals("unknown", instanceName(emptyMap()) { "" })
    }
}
