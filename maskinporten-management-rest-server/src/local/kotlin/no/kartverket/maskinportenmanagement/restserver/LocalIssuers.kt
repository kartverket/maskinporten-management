package no.kartverket.maskinportenmanagement.restserver

import no.kartverket.maskinportenmanagement.restserver.audit.AuditConfig
import no.kartverket.maskinportenmanagement.restserver.audit.TokenIssuerConfig
import no.nav.security.mock.oauth2.MockOAuth2Server
import no.nav.security.mock.oauth2.OAuth2Config
import no.nav.security.mock.oauth2.token.RequestMapping
import no.nav.security.mock.oauth2.token.RequestMappingTokenCallback

internal const val LOCAL_ISSUER_PORT = 8081
internal const val LOCAL_AUDIENCE_ENTRA = "maskinporten-management"
internal const val LOCAL_AUDIENCE_TOKENDINGS = "local:team:maskinporten-management"

// Plays Entra ID and Tokendings, so a local run can audit log changes with a user. Ask either for a token with the
// client credentials grant: scope "obo" at /entra/token gives an on-behalf-of token, scope "exchanged" at
// /tokendings/token gives an exchanged one for the same user, and scope "app" at /entra/token gives an app's token,
// which is refused
internal fun localIssuers(port: Int = LOCAL_ISSUER_PORT): MockOAuth2Server {
    val entra = "http://localhost:$port/entra"
    val user = mapOf(
        "sub" to "pairwise-subject",
        "oid" to "00000000-0000-0000-0000-000000000001",
        "preferred_username" to "ola.nordmann@kartverket.no",
        "azp" to "local-frontend",
        "scp" to "access",
    )
    val callbacks = setOf(
        RequestMappingTokenCallback(
            issuerId = "entra",
            requestMappings = listOf(
                RequestMapping("scope", "obo", user + mapOf("aud" to LOCAL_AUDIENCE_ENTRA)),
                RequestMapping(
                    "scope",
                    "app",
                    mapOf("sub" to "app", "oid" to "app", "azp" to "\${clientId}", "roles" to listOf("x"), "aud" to LOCAL_AUDIENCE_ENTRA),
                ),
            ),
        ),
        RequestMappingTokenCallback(
            issuerId = "tokendings",
            requestMappings = listOf(
                RequestMapping(
                    "scope",
                    "exchanged",
                    user + mapOf("idp" to entra, "client_id" to "local:team:\${clientId}", "aud" to LOCAL_AUDIENCE_TOKENDINGS),
                ),
            ),
        ),
    )
    val server = MockOAuth2Server(OAuth2Config(tokenCallbacks = callbacks))
    server.start(port)
    check(server.issuerUrl("entra").toString() == entra) { "Expected the local Entra ID at $entra, not ${server.issuerUrl("entra")}" }
    return server
}

internal fun localAuditConfig(server: MockOAuth2Server, actorRequired: Boolean, reads: Boolean, intent: Boolean): AuditConfig {
    val entra = TokenIssuerConfig(
        name = "entra",
        issuer = server.issuerUrl("entra").toString(),
        wellKnownUrl = server.wellKnownUrl("entra").toString(),
        audiences = listOf(LOCAL_AUDIENCE_ENTRA),
        clientClaim = "azp",
        subjectClaim = "oid",
        usernameClaim = "preferred_username",
        requireClaims = listOf("scp"),
    )
    val tokendings = TokenIssuerConfig(
        name = "tokendings",
        issuer = server.issuerUrl("tokendings").toString(),
        wellKnownUrl = server.wellKnownUrl("tokendings").toString(),
        audiences = listOf(LOCAL_AUDIENCE_TOKENDINGS),
        clientClaim = "client_id",
        exchangeFor = listOf("entra"),
    )
    return AuditConfig(listOf(entra, tokendings), actorRequired = actorRequired, reads = reads, intent = intent)
}
