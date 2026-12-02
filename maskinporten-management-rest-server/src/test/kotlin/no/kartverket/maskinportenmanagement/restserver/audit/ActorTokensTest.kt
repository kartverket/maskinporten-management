package no.kartverket.maskinportenmanagement.restserver.audit

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.PlainJWT
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import no.kartverket.maskinportenmanagement.restserver.LOCAL_AUDIENCE_ENTRA
import no.nav.security.mock.oauth2.MockOAuth2Server
import no.nav.security.mock.oauth2.OAuth2Config
import no.nav.security.mock.oauth2.token.KeyProvider
import no.nav.security.mock.oauth2.token.OAuth2TokenProvider
import java.net.InetSocketAddress
import java.time.Duration
import java.time.Instant
import java.util.Date
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ActorTokensTest {

    private val issuers = TestIssuers()
    private val tokens = ActorTokens(issuers.config().tokenIssuers, Duration.ofSeconds(60))

    @AfterTest
    fun stopIssuers() = issuers.close()

    private fun assertRefused(token: String, reason: String) {
        val e = assertFailsWith<ActorTokenException> { tokens.actorFrom(token, WORKLOAD) }
        assertContains(e.message!!, reason)
    }

    @Test
    fun `an on-behalf-of token from Entra ID names the user by oid`() {
        assertEquals(
            Actor(
                type = ActorType.USER,
                uid = "entra:$USER_OID",
                username = USERNAME,
                authAuthority = issuers.entra,
                authMode = AuthMode.DIRECT,
                client = FRONTEND,
                workload = WORKLOAD,
            ),
            tokens.actorFrom(issuers.obo(), WORKLOAD),
        )
    }

    @Test
    fun `an exchanged token names the user with the claims of the issuer in idp`() {
        assertEquals(
            Actor(
                type = ActorType.USER,
                uid = "entra:$USER_OID",
                username = USERNAME,
                authAuthority = issuers.entra,
                authMode = AuthMode.EXCHANGED,
                via = "tokendings",
                client = EXCHANGING_CLIENT,
                originClient = FRONTEND,
                workload = WORKLOAD,
            ),
            tokens.actorFrom(issuers.exchanged(), WORKLOAD),
        )
    }

    @Test
    fun `a token that expired within the clock skew is accepted`() {
        assertEquals("entra:$USER_OID", tokens.actorFrom(issuers.obo(expirySeconds = -30), null).uid)
    }

    @Test
    fun `a token that is not a JWT is refused`() = assertRefused("not-a-token", "not a JWT")

    @Test
    fun `an unsigned token is refused`() {
        val claims = JWTClaimsSet.Builder().issuer(issuers.entra).audience(LOCAL_AUDIENCE_ENTRA).build()

        assertRefused(PlainJWT(claims).serialize(), "not signed")
    }

    @Test
    fun `a token signed with a shared secret is refused`() {
        val claims = JWTClaimsSet.Builder()
            .issuer(issuers.entra)
            .audience(LOCAL_AUDIENCE_ENTRA)
            .issueTime(Date())
            .expirationTime(Date.from(Instant.now().plusSeconds(60)))
            .claim("oid", USER_OID)
            .claim("preferred_username", USERNAME)
            .claim("azp", FRONTEND)
            .claim("scp", "access")
            .build()
        val jwt = SignedJWT(JWSHeader(JWSAlgorithm.HS256), claims).apply { sign(MACSigner(ByteArray(32))) }

        assertRefused(jwt.serialize(), "refused")
    }

    @Test
    fun `a token signed with another key is refused`() {
        // mock-oauth2-server starts from the same keys every time, unless told to make new ones
        val other = MockOAuth2Server(OAuth2Config(tokenProvider = OAuth2TokenProvider(KeyProvider(emptyList())))).apply { start() }
        try {
            val token = other.issueToken("entra", "pairwise-subject", LOCAL_AUDIENCE_ENTRA, userClaims + ("iss" to issuers.entra))

            assertRefused(token.serialize(), "refused")
        } finally {
            other.shutdown()
        }
    }

    @Test
    fun `a token from an issuer that is not listed is refused`() =
        assertRefused(issuers.server.issueToken("other", "subject", LOCAL_AUDIENCE_ENTRA, userClaims).serialize(), "issuer is not accepted")

    @Test
    fun `a version 1 token from Entra ID is refused`() =
        assertRefused(issuers.obo(userClaims + ("iss" to "https://sts.windows.net/tenant/")), "issuer is not accepted")

    @Test
    fun `a token for another audience is refused`() = assertRefused(issuers.obo(audience = "another-app"), "aud claim rejected")

    @Test
    fun `an expired token is refused`() = assertRefused(issuers.obo(expirySeconds = -120), "Expired")

    @Test
    fun `a token that is not valid yet is refused`() =
        assertRefused(issuers.obo(userClaims + ("nbf" to Date.from(Instant.now().plusSeconds(120)))), "before")

    @Test
    fun `an app's token is refused`() =
        assertRefused(issuers.obo(userClaims - "preferred_username" - "scp"), "missing required claims")

    @Test
    fun `a token without a required claim is refused`() = assertRefused(issuers.obo(userClaims - "scp"), "scp")

    @Test
    fun `a guest user, who signed in with another identity provider, is refused`() =
        assertRefused(issuers.obo(userClaims + ("idp" to "https://sts.windows.net/home-tenant/")), "another identity provider")

    @Test
    fun `an exchanged token from an issuer the exchange is not listed for is refused`() =
        assertRefused(issuers.exchanged(idp = "https://sts.windows.net/home-tenant/"), "not accepted")

    @Test
    fun `an exchanged token for an exchanged token is refused`() =
        assertRefused(issuers.exchanged(idp = issuers.tokendings), "not accepted")

    @Test
    fun `an exchanged token for an app's token is refused`() =
        assertRefused(issuers.exchanged(userClaims - "preferred_username"), "not a user's token")

    @Test
    fun `an exchanged token for another audience is refused`() =
        assertRefused(issuers.exchanged(audience = LOCAL_AUDIENCE_ENTRA), "aud claim rejected")

    @Test
    fun `an issuer whose metadata names another issuer is not trusted`() {
        val entra = issuers.config().tokenIssuers.first { it.name == "entra" }
        val tokens = ActorTokens(listOf(entra.copy(issuer = "https://elsewhere")), Duration.ofSeconds(60))

        val e = assertFailsWith<TokenIssuerException> { tokens.actorFrom(issuers.obo(userClaims + ("iss" to "https://elsewhere")), null) }

        assertContains(e.message!!, "names the issuer")
    }

    @Test
    fun `an issuer that cannot be reached is a failure on our side`() {
        val entra = issuers.config().tokenIssuers.first { it.name == "entra" }
        val tokens = ActorTokens(listOf(entra.copy(wellKnownUrl = "http://localhost:1/.well-known")), Duration.ofSeconds(60))

        assertFailsWith<TokenIssuerException> { tokens.actorFrom(issuers.obo(), null) }
    }

    @Test
    fun `an issuer whose metadata has a jwks_uri that is not an http URL is a failure on our side`() {
        val entra = issuers.config().tokenIssuers.first { it.name == "entra" }
        for (jwksUri in listOf("/keys", "file:///etc/keys", "http://bad host/keys")) {
            val metadata = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
                createContext("/.well-known") {
                    val body = """{"issuer": "${entra.issuer}", "jwks_uri": "$jwksUri"}""".toByteArray()
                    it.sendResponseHeaders(200, body.size.toLong())
                    it.responseBody.use { out -> out.write(body) }
                }
                start()
            }
            try {
                val wellKnownUrl = "http://localhost:${metadata.address.port}/.well-known"
                val tokens = ActorTokens(listOf(entra.copy(wellKnownUrl = wellKnownUrl)), Duration.ofSeconds(60))

                val e = assertFailsWith<TokenIssuerException>(jwksUri) { tokens.actorFrom(issuers.obo(), null) }

                assertContains(e.message!!, "jwks_uri")
            } finally {
                metadata.stop(0)
            }
        }
    }
}
