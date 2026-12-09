package no.kartverket.maskinportenmanagement.restserver.scopes

import no.kartverket.maskinportenmanagement.restserver.InvalidRequestException
import no.kartverket.maskinportenmanagement.restserver.MalformedRequestException
import no.kartverket.maskinportenmanagement.restserver.problem.FieldError
import no.kartverket.maskinportenmanagement.restserver.problem.ValidationCode
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

@JvmInline
internal value class ScopeJson private constructor(val value: String) {
    override fun toString(): String = value

    // The scope Digdir makes from prefix and subscope
    fun name(): String = strictJson.readTree(value).let { "${it["prefix"].stringValue()}:${it["subscope"].stringValue()}" }

    companion object {
        val FIELDS = setOf(
            "prefix", "subscope", "description", "long_description", "active", "allowed_integration_types", "owner_orgno",
            "token_type", "visibility", "requires_user_consent", "requires_user_authentication",
            "requires_pseudonymous_tokens", "delegation_source", "at_max_age", "authorization_max_lifetime",
            "accessible_for_all", "enforced_aud_for_access_token", "protected", "supports_european_businesses",
            "description#en", "description#nn", "description#se",
            "long_description#en", "long_description#nn", "long_description#se",
        )

        private val NAME_FIELDS = listOf("prefix", "subscope")

        // Unlike kotlinx, Jackson can refuse a name given twice, so the access check in front of us and Digdir cannot
        // read different scopes from the body
        private val strictJson = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build()

        fun of(value: String): ScopeJson {
            val json = try {
                strictJson.readTree(value)
            } catch (e: JacksonException) {
                throw MalformedRequestException("The body is not valid JSON: ${e.originalMessage}")
            }
            if (json !is ObjectNode) throw MalformedRequestException("Expected a scope as a JSON object")
            val errors = json.propertyNames().filter { it !in FIELDS }.map {
                FieldError(it, ValidationCode.NOT_ALLOWED, "$it is not allowed")
            } + NAME_FIELDS.mapNotNull { nameFieldError(it, json[it]) }
            if (errors.isNotEmpty()) throw InvalidRequestException(errors)
            return ScopeJson(value)
        }

        private fun nameFieldError(field: String, node: JsonNode?): FieldError? = when {
            node == null || node.isNull || (node.isString && node.stringValue().isBlank()) ->
                FieldError(field, ValidationCode.MISSING, "$field is required")

            !node.isString -> FieldError(field, ValidationCode.INVALID_FORMAT, "$field must be text")

            else -> null
        }
    }
}
