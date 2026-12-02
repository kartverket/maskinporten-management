package no.kartverket.maskinportenmanagement.restserver.audit

import io.ktor.server.config.MapApplicationConfig
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class AuditConfigTest {

    private val entra = """
        {
          "name": "entra",
          "issuer": "${'$'}{AZURE_OPENID_CONFIG_ISSUER}",
          "wellKnownUrl": "${'$'}{AZURE_APP_WELL_KNOWN_URL}",
          "audiences": ["${'$'}{AZURE_APP_CLIENT_ID}"],
          "subjectClaim": "oid",
          "usernameClaim": "preferred_username",
          "clientClaim": "azp",
          "requireClaims": ["scp"]
        }
    """.trimIndent()

    private val tokendings = """
        {
          "name": "tokendings",
          "issuer": "https://tokendings.example",
          "wellKnownUrl": "https://tokendings.example/.well-known/oauth-authorization-server",
          "audiences": ["cluster:team:maskinporten-management"],
          "clientClaim": "client_id",
          "exchangeFor": ["entra"]
        }
    """.trimIndent()

    private val env = mapOf(
        "AZURE_OPENID_CONFIG_ISSUER" to "https://login.microsoftonline.com/tenant/v2.0",
        "AZURE_APP_WELL_KNOWN_URL" to "https://login.microsoftonline.com/tenant/v2.0/.well-known/openid-configuration",
        "AZURE_APP_CLIENT_ID" to "client-id",
    )

    private fun load(vararg settings: Pair<String, String>, env: Map<String, String> = this.env) =
        AuditConfig.load(MapApplicationConfig("audit.enabled" to "true", *settings), env::get)

    private fun issuers(vararg issuers: String, env: Map<String, String> = this.env) =
        tokenIssuers(issuers.joinToString(",", "[", "]"), env::get)

    private fun assertRefused(message: String, block: () -> Unit) {
        val e = assertFailsWith<IllegalStateException> { block() }
        assertContains(e.message!!, message)
    }

    @Test
    fun `audit logging is off unless turned on, and then reads nothing else`() {
        assertNull(AuditConfig.load(MapApplicationConfig("audit.tokenIssuers" to "not json")))
        assertNull(AuditConfig.load(MapApplicationConfig("audit.enabled" to "false", "audit.sink" to "nowhere")))
    }

    @Test
    fun `reads the settings and fills in references from the environment`() {
        val config = load(
            "audit.tokenIssuers" to "[$entra, $tokendings]",
            "audit.actorTokenHeader" to "X-User-Token",
            "audit.actorRequired" to "true",
            "audit.reads" to "true",
            "audit.clockSkewSeconds" to "10",
        )!!

        assertEquals("X-User-Token", config.actorTokenHeader)
        assertEquals(true, config.actorRequired)
        assertEquals(true, config.reads)
        assertEquals(Duration.ofSeconds(10), config.clockSkew)
        val (entra, tokendings) = config.tokenIssuers
        assertEquals("https://login.microsoftonline.com/tenant/v2.0", entra.issuer)
        assertEquals(listOf("client-id"), entra.audiences)
        assertEquals(listOf("entra"), tokendings.exchangeFor)
    }

    @Test
    fun `has defaults for all but the issuers`() {
        val config = load("audit.tokenIssuers" to "[$entra]")!!

        assertEquals("Authorization", config.actorTokenHeader)
        assertEquals(false, config.actorRequired)
        assertEquals(false, config.reads)
        assertEquals(Duration.ofSeconds(60), config.clockSkew)
    }

    @Test
    fun `the clock skew must fit the JWT verifier`() =
        assertRefused("audit.clockSkewSeconds must be at most 2147483647") {
            load("audit.tokenIssuers" to "[$entra]", "audit.clockSkewSeconds" to "2147483648")
        }

    @Test
    fun `the issuers are required when audit logging is on`() = assertRefused("audit.tokenIssuers") { load() }

    @Test
    fun `only the log sink is known`() =
        assertRefused("audit.sink must be one of log") { load("audit.tokenIssuers" to "[$entra]", "audit.sink" to "otlp") }

    @Test
    fun `a reference to a variable that is not set names the field`() = assertRefused(
        "audit.tokenIssuers[0].audiences[0] refers to AZURE_APP_CLIENT_ID, which is not set",
    ) { issuers(entra, env = env - "AZURE_APP_CLIENT_ID") }

    @Test
    fun `a reference must name a variable`() = assertRefused("audit.tokenIssuers[0].audiences[0] refers to \${lower}") {
        issuers(entra.replace("\${AZURE_APP_CLIENT_ID}", "\${lower}"))
    }

    @Test
    fun `a variable's value is used as text, never as JSON or another reference`() {
        val value = "\", \"exchangeFor\": [\"x\"], \"a\": \"\${AZURE_APP_CLIENT_ID}"

        val issuer = issuers(entra, env = env + ("AZURE_APP_CLIENT_ID" to value)).single()

        assertEquals(listOf(value), issuer.audiences)
        assertEquals(emptyList(), issuer.exchangeFor)
    }

    @Test
    fun `the issuers must be JSON`() = assertRefused("must be a JSON list") { issuers("{") }

    @Test
    fun `an unknown field is refused`() =
        assertRefused("not a valid list") { issuers(entra.replace("\"clientClaim\"", "\"clientClaims\"")) }

    @Test
    fun `at least one issuer is required`() = assertRefused("at least one") { tokenIssuers("[]") { null } }

    @Test
    fun `names and issuers must be unique`() {
        assertRefused("the name \"entra\"") { issuers(entra, entra.replace("\${AZURE_OPENID_CONFIG_ISSUER}", "https://other")) }
        assertRefused("the issuer") { issuers(entra, entra.replace("\"entra\"", "\"other\"")) }
    }

    @Test
    fun `a name must be lowercase letters, digits and dashes`() =
        assertRefused("[0].name") { issuers(entra.replace("\"entra\"", "\"Entra ID\"")) }

    @Test
    fun `an audience is required`() =
        assertRefused("[0].audiences") { issuers(entra.replace("[\"\${AZURE_APP_CLIENT_ID}\"]", "[]")) }

    @Test
    fun `the well-known URL must be http or https`() =
        assertRefused("[0].wellKnownUrl") { issuers(entra.replace("\${AZURE_APP_WELL_KNOWN_URL}", "file:///etc/passwd")) }

    @Test
    fun `an issuer of users' tokens must say how to read the user`() =
        assertRefused("[0].usernameClaim is required") { issuers(entra.replace("\"usernameClaim\": \"preferred_username\",", "")) }

    @Test
    fun `an exchange issuer reads the user with the claims of the original issuer`() =
        assertRefused("[1] has exchangeFor") { issuers(entra, tokendings.replace("\"clientClaim\"", "\"subjectClaim\": \"sub\", \"clientClaim\"")) }

    @Test
    fun `an exchange issuer must name a listed issuer`() =
        assertRefused("exchangeFor names \"entra\", which is not a token issuer") { issuers(tokendings) }

    @Test
    fun `a token from one exchange cannot be exchanged by another`() {
        val second = tokendings.replace("\"tokendings\"", "\"second\"").replace("https://tokendings.example", "https://second.example")
            .replace("[\"entra\"]", "[\"tokendings\"]")

        assertRefused("which is itself an exchange issuer") { issuers(entra, tokendings, second) }
    }
}
