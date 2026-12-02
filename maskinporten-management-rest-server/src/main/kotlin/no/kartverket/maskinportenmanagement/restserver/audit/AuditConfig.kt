package no.kartverket.maskinportenmanagement.restserver.audit

import io.ktor.http.HttpHeaders
import io.ktor.server.config.ApplicationConfig
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import no.kartverket.maskinportenmanagement.restserver.config.boolean
import no.kartverket.maskinportenmanagement.restserver.config.optional
import no.kartverket.maskinportenmanagement.restserver.config.required
import no.kartverket.maskinportenmanagement.restserver.config.seconds
import java.net.URI
import java.time.Duration

internal class AuditConfig(
    val tokenIssuers: List<TokenIssuerConfig>,
    val actorTokenHeader: String = HttpHeaders.Authorization,
    val actorRequired: Boolean = false,
    val reads: Boolean = false,
    val clockSkew: Duration = DEFAULT_CLOCK_SKEW,
) {
    // The JWT verifier takes the clock skew as an Int
    init {
        check(clockSkew.seconds <= Int.MAX_VALUE) {
            "audit.clockSkewSeconds must be at most ${Int.MAX_VALUE}, but was ${clockSkew.seconds} (see .env.example)"
        }
    }

    companion object {
        private val DEFAULT_CLOCK_SKEW: Duration = Duration.ofSeconds(60)
        private val headerName = Regex("[A-Za-z0-9-]+")
        private val sinks = setOf("log")

        fun load(config: ApplicationConfig, env: (String) -> String? = System::getenv): AuditConfig? {
            if (!config.boolean("audit.enabled", default = false)) return null
            val sink = config.optional("audit.sink") ?: "log"
            check(sink in sinks) { "audit.sink must be one of ${sinks.joinToString()}, but was \"$sink\" (see .env.example)" }
            val header = config.optional("audit.actorTokenHeader") ?: HttpHeaders.Authorization
            check(headerName.matches(header)) {
                "audit.actorTokenHeader must be a header name, but was \"$header\" (see .env.example)"
            }
            return AuditConfig(
                tokenIssuers = tokenIssuers(config.required("audit.tokenIssuers"), env),
                actorTokenHeader = header,
                actorRequired = config.boolean("audit.actorRequired", default = false),
                reads = config.boolean("audit.reads", default = false),
                clockSkew = config.seconds("audit.clockSkewSeconds", default = DEFAULT_CLOCK_SKEW),
            )
        }
    }
}

// An issuer with exchangeFor is a token exchange service, such as Tokendings: its tokens name the issuer of the
// user's original token in idp, and the user is read with that issuer's claims
@Serializable
internal data class TokenIssuerConfig(
    val name: String,
    val issuer: String,
    val wellKnownUrl: String,
    val audiences: List<String>,
    val clientClaim: String,
    val subjectClaim: String? = null,
    val usernameClaim: String? = null,
    val requireClaims: List<String> = emptyList(),
    val exchangeFor: List<String> = emptyList(),
) {
    val isExchange: Boolean get() = exchangeFor.isNotEmpty()

    val wellKnownUri: URI get() = URI(wellKnownUrl)
}

private const val TOKEN_ISSUERS = "audit.tokenIssuers"
private const val SEE = "(see .env.example)"

private val strictJson = Json { ignoreUnknownKeys = false }
private val reference = Regex("""\$\{([^}]*)}""")
private val variableName = Regex("[A-Z0-9_]+")
private val issuerName = Regex("[a-z0-9-]+")

internal fun tokenIssuers(raw: String, env: (String) -> String?): List<TokenIssuerConfig> {
    val json = try {
        Json.parseToJsonElement(raw)
    } catch (e: IllegalArgumentException) {
        error("$TOKEN_ISSUERS must be a JSON list of token issuers: ${e.message} $SEE")
    }
    val issuers = try {
        strictJson.decodeFromJsonElement(ListSerializer(TokenIssuerConfig.serializer()), expand(json, TOKEN_ISSUERS, env))
    } catch (e: IllegalArgumentException) {
        error("$TOKEN_ISSUERS is not a valid list of token issuers: ${e.message} $SEE")
    }
    check(issuers.isNotEmpty()) { "$TOKEN_ISSUERS must list at least one token issuer $SEE" }
    issuers.forEachIndexed { i, issuer -> issuer.validate("$TOKEN_ISSUERS[$i]") }
    checkUnique(issuers.map { it.name }, "name")
    checkUnique(issuers.map { it.issuer }, "issuer")
    val byName = issuers.associateBy { it.name }
    issuers.forEachIndexed { i, issuer ->
        issuer.exchangeFor.forEach { name ->
            val target = byName[name] ?: error("$TOKEN_ISSUERS[$i].exchangeFor names \"$name\", which is not a token issuer $SEE")
            check(!target.isExchange) {
                "$TOKEN_ISSUERS[$i].exchangeFor names \"$name\", which is itself an exchange issuer. Only issuers of " +
                    "users' original tokens can be exchanged for $SEE"
            }
        }
    }
    return issuers
}

// References are expanded after the JSON is parsed, so a value can never change the structure around it
private fun expand(element: JsonElement, path: String, env: (String) -> String?): JsonElement = when (element) {
    is JsonObject -> JsonObject(element.mapValues { (key, value) -> expand(value, "$path.$key", env) })
    is JsonArray -> JsonArray(element.mapIndexed { i, value -> expand(value, "$path[$i]", env) })
    is JsonPrimitive -> if (element.isString) JsonPrimitive(expand(element.content, path, env)) else element
}

private fun expand(value: String, path: String, env: (String) -> String?): String = reference.replace(value) { match ->
    val name = match.groupValues[1]
    check(variableName.matches(name)) {
        "$path refers to \${$name}, but a reference must be \${NAME}, with A-Z, 0-9 and _ in the name $SEE"
    }
    env(name)?.trim()?.takeIf { it.isNotEmpty() } ?: error("$path refers to $name, which is not set $SEE")
}

private fun TokenIssuerConfig.validate(path: String) {
    check(issuerName.matches(name)) { "$path.name must be lowercase letters, digits and -, but was \"$name\" $SEE" }
    check(issuer.isNotBlank()) { "$path.issuer must not be blank $SEE" }
    val url = runCatching { URI(wellKnownUrl) }.getOrNull()
    check(url != null && url.scheme?.lowercase() in setOf("http", "https") && !url.host.isNullOrEmpty()) {
        "$path.wellKnownUrl must be an http or https URL, but was \"$wellKnownUrl\" $SEE"
    }
    check(audiences.isNotEmpty() && audiences.none(String::isBlank)) {
        "$path.audiences must list at least one audience, and none can be blank $SEE"
    }
    check(clientClaim.isNotBlank()) { "$path.clientClaim must not be blank $SEE" }
    check(requireClaims.none(String::isBlank)) { "$path.requireClaims must not have blank claims $SEE" }
    if (isExchange) {
        check(subjectClaim == null && usernameClaim == null) {
            "$path has exchangeFor, so it must not have subjectClaim or usernameClaim: the user is read with the " +
                "claims of the issuer its idp claim names $SEE"
        }
    } else {
        check(!subjectClaim.isNullOrBlank()) { "$path.subjectClaim is required $SEE" }
        check(!usernameClaim.isNullOrBlank()) { "$path.usernameClaim is required $SEE" }
    }
}

private fun checkUnique(values: List<String>, field: String) {
    val duplicate = values.groupBy { it }.entries.firstOrNull { it.value.size > 1 }?.key
    check(duplicate == null) { "Two of $TOKEN_ISSUERS have the $field \"$duplicate\", but each must have its own $SEE" }
}
