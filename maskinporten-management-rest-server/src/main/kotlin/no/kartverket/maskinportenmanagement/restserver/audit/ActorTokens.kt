package no.kartverket.maskinportenmanagement.restserver.audit

import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.KeySourceException
import com.nimbusds.jose.jwk.JWK
import com.nimbusds.jose.jwk.JWKSelector
import com.nimbusds.jose.jwk.source.JWKSource
import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.jwk.source.RateLimitReachedException
import com.nimbusds.jose.proc.BadJOSEException
import com.nimbusds.jose.proc.JWSVerificationKeySelector
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jose.util.DefaultResourceRetriever
import com.nimbusds.jose.util.ResourceRetriever
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.JWTParser
import com.nimbusds.jwt.SignedJWT
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier
import com.nimbusds.jwt.proc.DefaultJWTProcessor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.net.MalformedURLException
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.text.ParseException
import java.time.Duration

// Says why a caller's token was refused. The message is shown to the caller, so it must never hold the token
internal class ActorTokenException(message: String) : RuntimeException(message)

internal class TokenIssuerException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

internal class ActorTokens(
    private val issuers: List<TokenIssuerConfig>,
    clockSkew: Duration,
    jwkSource: (TokenIssuerConfig) -> JWKSource<SecurityContext> = ::discoveredJwkSource,
) {
    private val byIssuer = issuers.associateBy { it.issuer }
    private val byName = issuers.associateBy { it.name }
    private val processors = issuers.associate { it.issuer to processor(it, jwkSource(it), clockSkew) }

    fun actorFrom(token: String, workload: String?): Actor {
        val jwt = try {
            JWTParser.parse(token)
        } catch (e: ParseException) {
            throw ActorTokenException("The token is not a JWT")
        }
        if (jwt !is SignedJWT) throw ActorTokenException("The token is not signed")
        val issuerClaim = try {
            jwt.jwtClaimsSet.issuer
        } catch (e: ParseException) {
            throw ActorTokenException("The token's claims could not be read")
        }
        val issuer = byIssuer[issuerClaim] ?: throw ActorTokenException("The token's issuer is not accepted")
        val claims = try {
            processors.getValue(issuer.issuer).process(jwt, null)
        } catch (e: RateLimitReachedException) {
            throw ActorTokenException("The token was refused: no key from its issuer matches it")
        } catch (e: KeySourceException) {
            throw TokenIssuerException("Could not get the keys of ${issuer.name}: ${e.message}", e)
        } catch (e: BadJOSEException) {
            throw ActorTokenException("The token was refused: ${e.message}")
        } catch (e: JOSEException) {
            throw ActorTokenException("The token was refused: ${e.message}")
        }
        return if (issuer.isExchange) exchanged(issuer, claims, workload) else direct(issuer, claims, workload)
    }

    private fun direct(issuer: TokenIssuerConfig, claims: JWTClaimsSet, workload: String?): Actor {
        val idp = claims.textOrNull(IDP)
        // Entra ID puts the home tenant of a guest user in idp. Such users are not ours to name
        if (idp != null && idp != issuer.issuer) {
            throw ActorTokenException("The user signed in with another identity provider, which is not accepted")
        }
        return Actor(
            type = ActorType.USER,
            uid = "${issuer.name}:${claims.text(issuer.subjectClaim!!)}",
            username = claims.text(issuer.usernameClaim!!),
            authAuthority = issuer.issuer,
            authMode = AuthMode.DIRECT,
            client = claims.text(issuer.clientClaim),
            workload = workload,
        )
    }

    private fun exchanged(exchange: TokenIssuerConfig, claims: JWTClaimsSet, workload: String?): Actor {
        val idp = claims.text(IDP)
        val origin = exchange.exchangeFor.map(byName::getValue).find { it.issuer == idp }
            ?: throw ActorTokenException("The token was exchanged for a token from an issuer that is not accepted")
        val subjectClaim = origin.subjectClaim!!
        val usernameClaim = origin.usernameClaim!!
        val missing = (listOf(subjectClaim, usernameClaim) + origin.requireClaims).filter { claims.getClaim(it) == null }
        if (missing.isNotEmpty()) {
            throw ActorTokenException("The token is missing the claims $missing, so it is not a user's token")
        }
        return Actor(
            type = ActorType.USER,
            uid = "${origin.name}:${claims.text(subjectClaim)}",
            username = claims.text(usernameClaim),
            authAuthority = idp,
            authMode = AuthMode.EXCHANGED,
            via = exchange.name,
            client = claims.text(exchange.clientClaim),
            // The exchange service replaces the claim with the client that exchanged the token, if they share it
            originClient = if (origin.clientClaim == exchange.clientClaim) null else claims.textOrNull(origin.clientClaim),
            workload = workload,
        )
    }

    private companion object {
        const val IDP = "idp"
    }
}

private fun processor(issuer: TokenIssuerConfig, jwkSource: JWKSource<SecurityContext>, clockSkew: Duration) =
    DefaultJWTProcessor<SecurityContext>().apply {
        jwsKeySelector = JWSVerificationKeySelector(JWSAlgorithm.RS256, jwkSource)
        val required = if (issuer.isExchange) {
            setOf("idp", issuer.clientClaim)
        } else {
            setOf(issuer.subjectClaim!!, issuer.usernameClaim!!, issuer.clientClaim)
        }
        jwtClaimsSetVerifier = DefaultJWTClaimsVerifier<SecurityContext>(
            issuer.audiences.toSet(),
            JWTClaimsSet.Builder().issuer(issuer.issuer).build(),
            setOf("iat", "exp") + required + issuer.requireClaims,
            null,
        ).apply { maxClockSkew = clockSkew.seconds.toInt() }
    }

private fun JWTClaimsSet.textOrNull(name: String): String? = try {
    getStringClaim(name)?.takeIf { it.isNotBlank() }
} catch (e: ParseException) {
    throw ActorTokenException("The token's $name claim must be text")
}

private fun JWTClaimsSet.text(name: String): String =
    textOrNull(name) ?: throw ActorTokenException("The token's $name claim must not be blank")

// Reads the issuer's metadata on first use rather than at startup, so the server starts while the issuer is down. A
// failed read is tried again on the next token
internal fun discoveredJwkSource(issuer: TokenIssuerConfig): JWKSource<SecurityContext> =
    DiscoveredJwkSource(issuer.issuer, issuer.wellKnownUri, DefaultResourceRetriever(2_000, 5_000, 512 * 1024))

private class DiscoveredJwkSource(
    private val issuer: String,
    private val wellKnownUrl: URI,
    private val retriever: ResourceRetriever,
) : JWKSource<SecurityContext> {
    @Volatile
    private var source: JWKSource<SecurityContext>? = null

    override fun get(jwkSelector: JWKSelector, context: SecurityContext?): List<JWK> = source().get(jwkSelector, context)

    private fun source(): JWKSource<SecurityContext> = source ?: synchronized(this) {
        source ?: discover().also { source = it }
    }

    private fun discover(): JWKSource<SecurityContext> {
        val metadata = try {
            Json.parseToJsonElement(retriever.retrieveResource(wellKnownUrl.toURL()).content).jsonObject
        } catch (e: IOException) {
            throw KeySourceException("Could not read $wellKnownUrl: $e", e)
        } catch (e: IllegalArgumentException) {
            throw KeySourceException("$wellKnownUrl did not answer with JSON metadata", e)
        }
        val discoveredIssuer = (metadata["issuer"] as? JsonPrimitive)?.content
        if (discoveredIssuer != issuer) {
            throw KeySourceException("$wellKnownUrl names the issuer \"$discoveredIssuer\", not \"$issuer\"")
        }
        val jwksUri = (metadata["jwks_uri"] as? JsonPrimitive)?.content
            ?: throw KeySourceException("$wellKnownUrl has no jwks_uri")
        return JWKSourceBuilder.create<SecurityContext>(jwksUrl(jwksUri), retriever).retrying(false).build()
    }

    private fun jwksUrl(jwksUri: String): URL {
        val uri = try {
            URI(jwksUri)
        } catch (e: URISyntaxException) {
            null
        }
        if (uri == null || uri.scheme !in setOf("http", "https") || uri.host == null) {
            throw KeySourceException("$wellKnownUrl names the jwks_uri \"$jwksUri\", which is not an http or https URL")
        }
        return try {
            uri.toURL()
        } catch (e: MalformedURLException) {
            throw KeySourceException("$wellKnownUrl names the jwks_uri \"$jwksUri\", which is not a URL", e)
        }
    }
}
