package com.juanmaav.blueprint.infra.config

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.MapperFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.cfg.CoercionAction
import com.fasterxml.jackson.databind.cfg.CoercionInputShape
import com.fasterxml.jackson.databind.type.LogicalType
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.juanmaav.platform.exception.ErrorResponse
import io.quarkus.jackson.ObjectMapperCustomizer
import jakarta.enterprise.context.ApplicationScoped

@ApplicationScoped
class JacksonConfig : ObjectMapperCustomizer {
    override fun customize(objectMapper: ObjectMapper) {
        objectMapper.registerKotlinModule()
        objectMapper.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        // Each field with its own type, as the other services of the platform do: "30" is not 30.
        objectMapper.disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        @Suppress("DEPRECATION")
        objectMapper.disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
        objectMapper
            .coercionConfigFor(LogicalType.Textual)
            .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
            .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
            .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail)
        objectMapper.addMixIn(ErrorResponse::class.java, WithoutEmptyDetails::class.java)
    }
}

@JsonInclude(JsonInclude.Include.NON_EMPTY)
private interface WithoutEmptyDetails
