package com.juanmaav.blueprint.api.exception

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.exc.MismatchedInputException
import com.juanmaav.platform.exception.ErrorResponse
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.ExceptionMapper
import jakarta.ws.rs.ext.Provider

internal fun invalidBody(e: JsonProcessingException): Response {
    val field = (e as? MismatchedInputException)?.path?.joinToString(".") { it.fieldName ?: "[${it.index}]" }
    val message = if (field.isNullOrEmpty()) "Malformed request body" else "Invalid field: $field"
    return Response
        .status(400)
        .type(MediaType.APPLICATION_JSON)
        .entity(ErrorResponse(code = "INVALID_REQUEST_BODY", messages = listOf(message)))
        .build()
}

/** Fields of another type. A missing one is not an error of the body: the rules of the domain reject it. */
@Provider
class MismatchedInputExceptionMapper : ExceptionMapper<MismatchedInputException> {
    override fun toResponse(e: MismatchedInputException): Response = invalidBody(e)
}

/** Malformed JSON. */
@Provider
class JsonProcessingExceptionMapper : ExceptionMapper<JsonProcessingException> {
    override fun toResponse(e: JsonProcessingException): Response = invalidBody(e)
}
