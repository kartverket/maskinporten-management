package no.kartverket.maskinportenmanagement.restserver.audit

import com.nimbusds.jose.JOSEObjectType
import no.kartverket.maskinportenmanagement.restserver.LOCAL_AUDIENCE_ENTRA
import no.kartverket.maskinportenmanagement.restserver.LOCAL_AUDIENCE_TOKENDINGS
import no.kartverket.maskinportenmanagement.restserver.localAuditConfig
import no.nav.security.mock.oauth2.MockOAuth2Server
import no.nav.security.mock.oauth2.token.DefaultOAuth2TokenCallback

internal const val USER_OID = "00000000-0000-0000-0000-000000000001"
internal const val USERNAME = "ola.nordmann@kartverket.no"
internal const val FRONTEND = "frontend-client-id"
internal const val EXCHANGING_CLIENT = "cluster:team:app"
internal const val WORKLOAD = "spiffe://cluster.local/ns/team/sa/app"

internal val userClaims: Map<String, Any> = mapOf(
    "oid" to USER_OID,
    "preferred_username" to USERNAME,
    "azp" to FRONTEND,
    "scp" to "access",
)

// Plays Entra ID and Tokendings, with the tokens they would give for the same user
internal class TestIssuers : AutoCloseable {
    val server = MockOAuth2Server().apply { start() }

    val entra: String get() = server.issuerUrl("entra").toString()

    val tokendings: String get() = server.issuerUrl("tokendings").toString()

    fun config(actorRequired: Boolean = false, reads: Boolean = false, intent: Boolean = false) =
        localAuditConfig(server, actorRequired, reads, intent)

    fun obo(claims: Map<String, Any> = userClaims, audience: String = LOCAL_AUDIENCE_ENTRA, expirySeconds: Long = 3600): String =
        issue("entra", audience, claims, expirySeconds)

    fun exchanged(
        claims: Map<String, Any> = userClaims,
        idp: String = entra,
        audience: String = LOCAL_AUDIENCE_TOKENDINGS,
    ): String = issue("tokendings", audience, claims + mapOf("idp" to idp, "client_id" to EXCHANGING_CLIENT))

    // mock-oauth2-server sets azp to the client that asks for the token, whatever the claims say
    private fun issue(issuerId: String, audience: String, claims: Map<String, Any>, expirySeconds: Long = 3600): String =
        server.issueToken(
            issuerId,
            claims["azp"]?.toString() ?: "default",
            DefaultOAuth2TokenCallback(issuerId, "pairwise-subject", JOSEObjectType.JWT.type, listOf(audience), claims, expirySeconds),
        ).serialize()

    override fun close() = server.shutdown()
}
