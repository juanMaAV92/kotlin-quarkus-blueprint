package com.juanmaav.blueprint.infra.config

import com.fasterxml.jackson.databind.JsonNode

/** The lines of a step that match, once there are [count] of them and no more are coming. */
fun CapturedLogs.await(
    step: String,
    count: Int = 1,
    matching: (JsonNode) -> Boolean = { true },
): List<JsonNode> {
    fun found() = lines.filter { it.path("step").asText() == step && matching(it) }
    val deadline = System.nanoTime() + 10_000_000_000L
    while (found().size < count) {
        check(System.nanoTime() < deadline) { "$count line(s) of $step never written: ${found()}" }
        Thread.sleep(20)
    }
    // Time for one that should not be there.
    Thread.sleep(300)
    return found().also { check(it.size == count) { "expected $count line(s) of $step: $it" } }
}
