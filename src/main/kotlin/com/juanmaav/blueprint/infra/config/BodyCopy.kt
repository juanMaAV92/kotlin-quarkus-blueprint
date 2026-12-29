package com.juanmaav.blueprint.infra.config

import java.io.ByteArrayOutputStream

/** Counts the bytes of a body as they pass and, if [keep], copies them while they are few enough to be parsed. */
class BodyCopy(
    keep: Boolean = true,
) {
    private var copy = if (keep) ByteArrayOutputStream() else null

    var size = 0L
        private set

    fun add(
        bytes: ByteArray,
        off: Int,
        len: Int,
    ) {
        size += len
        if (size > MAX_PARSED_BODY_BYTES) copy = null
        copy?.write(bytes, off, len)
    }

    /** All that passed, or null if it was not kept or was too much. */
    fun bytes(): ByteArray? = copy?.toByteArray()
}
