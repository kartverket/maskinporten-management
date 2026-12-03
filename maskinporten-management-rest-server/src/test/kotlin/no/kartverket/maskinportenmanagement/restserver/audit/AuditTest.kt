package no.kartverket.maskinportenmanagement.restserver.audit

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import net.logstash.logback.encoder.LogstashEncoder
import no.kartverket.maskinportenmanagement.client.OrganizationNumber
import no.kartverket.maskinportenmanagement.client.digdirScope
import no.kartverket.maskinportenmanagement.client.digdirScopeAccess
import no.kartverket.maskinportenmanagement.client.http.OutgoingRequest
import no.kartverket.maskinportenmanagement.client.http.OutgoingResponse
import no.kartverket.maskinportenmanagement.client.http.json
import no.kartverket.maskinportenmanagement.client.http.recording
import no.kartverket.maskinportenmanagement.client.jsonList
import no.kartverket.maskinportenmanagement.restserver.CLIENT_CERTIFICATE
import no.kartverket.maskinportenmanagement.restserver.errorResponse
import no.kartverket.maskinportenmanagement.restserver.filtering.CLIENT_CERTIFICATE_HEADER
import no.kartverket.maskinportenmanagement.restserver.filtering.ExternalFiltering
import no.kartverket.maskinportenmanagement.restserver.filtering.ExternalFilteringClient
import no.kartverket.maskinportenmanagement.restserver.problem.ProblemType
import no.kartverket.maskinportenmanagement.restserver.testServer
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.URI
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuditTest {

    private val issuers = TestIssuers()
    private val sent = mutableListOf<OutgoingRequest>()
    private val events = mutableListOf<AuditEvent>()
    private val filteringCalls = mutableListOf<OutgoingRequest>()
    private val failingFiltering =
        ExternalFiltering(ExternalFilteringClient(URI("https://filtering.test/scopes"), recording(filteringCalls) { json(500, "{}") }))

    @AfterTest
    fun stopIssuers() = issuers.close()

    private fun auditTest(
        actorRequired: Boolean = false,
        reads: Boolean = false,
        intent: Boolean = false,
        audit: Audit = Audit(issuers.config(actorRequired, reads, intent), { events += it }, "TEST"),
        digdir: (OutgoingRequest) -> OutgoingResponse = { json(200, digdirScope("kartverk:demo.read")) },
        filtering: ExternalFiltering = ExternalFiltering(null),
        block: suspend ApplicationTestBuilder.() -> Unit,
    ) = testServer(recording(sent, digdir), filtering, audit, block)

    private fun HttpRequestBuilder.fromApp(token: String? = null) {
        header(CLIENT_CERTIFICATE_HEADER, CLIENT_CERTIFICATE)
        header(HttpHeaders.XRequestId, "request-1")
        token?.let { bearerAuth(it) }
    }

    @Test
    fun `a change is logged with the user in the token`() = auditTest {
        assertEquals(HttpStatusCode.OK, client.delete("/api/scopes?scope=kartverk:demo.read") { fromApp(issuers.obo()) }.status)

        val event = events.single()
        assertEquals("scope.deleted", event.action)
        assertEquals(Outcome.SUCCESS, event.outcome)
        assertEquals(AuditTarget.scope("kartverk:demo.read"), event.target)
        assertEquals("entra:$USER_OID", event.actor.uid)
        assertEquals(AuthMode.DIRECT, event.actor.authMode)
        assertEquals(WORKLOAD, event.actor.workload)
        assertNotNull(event.intRequestId)
        assertEquals("request-1", event.extRequestId)
        assertEquals("TEST", event.digdirEnvironment)
    }

    @Test
    fun `an exchanged token logs the same user`() = auditTest {
        client.delete("/api/scopes?scope=kartverk:demo.read") { fromApp(issuers.exchanged()) }

        val actor = events.single().actor
        assertEquals("entra:$USER_OID", actor.uid)
        assertEquals(AuthMode.EXCHANGED, actor.authMode)
        assertEquals("tokendings", actor.via)
    }

    @Test
    fun `without a token, a change is logged with the calling app`() = auditTest {
        assertEquals(HttpStatusCode.OK, client.delete("/api/scopes?scope=kartverk:demo.read") { fromApp() }.status)

        assertEquals(Actor.workload(WORKLOAD), events.single().actor)
    }

    @Test
    fun `a missing token is refused without calling Digdir, when it is required`() = auditTest(actorRequired = true) {
        val response = client.delete("/api/scopes?scope=kartverk:demo.read") { fromApp() }

        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertEquals(ProblemType.UNAUTHENTICATED, response.errorResponse().type)
        assertEquals("Bearer", response.headers[HttpHeaders.WWWAuthenticate])
        assertTrue(sent.isEmpty())
        assertTrue(events.isEmpty())
    }

    @Test
    fun `a refused token is answered 401 without calling Digdir, even when the token is not required`() = auditTest {
        val response = client.delete("/api/scopes?scope=kartverk:demo.read") { fromApp(issuers.obo(audience = "another-app")) }

        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertTrue(sent.isEmpty())
        assertTrue(events.isEmpty())
    }

    @Test
    fun `a token that is not a bearer token is refused`() = auditTest {
        val response = client.delete("/api/scopes?scope=kartverk:demo.read") {
            fromApp()
            header(HttpHeaders.Authorization, "Basic dXNlcjpwYXNz")
        }

        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `a change Digdir answers with an error is logged as a failure, with Digdir's status`() =
        auditTest(digdir = { json(409, """{"error": "conflict"}""") }) {
            client.delete("/api/scopes?scope=kartverk:demo.read") { fromApp(issuers.obo()) }

            val event = events.single()
            assertEquals(Outcome.FAILURE, event.outcome)
            assertEquals(409, event.statusCode)
            assertNull(event.errorType)
        }

    @Test
    fun `a change Digdir does not answer is logged as a failure, with the type of the error`() =
        auditTest(digdir = { throw IOException("Connection refused") }) {
            assertEquals(HttpStatusCode.BadGateway, client.delete("/api/scopes?scope=kartverk:demo.read") { fromApp(issuers.obo()) }.status)

            val event = events.single()
            assertEquals(Outcome.FAILURE, event.outcome)
            assertNull(event.statusCode)
            assertEquals("DigdirException", event.errorType)
        }

    @Test
    fun `with intent on, the attempt is logged before Digdir is called, and then its result`() {
        val calledBefore = mutableListOf<Boolean>()
        val audit = Audit(issuers.config(intent = true), { calledBefore += sent.isNotEmpty(); events += it }, "TEST")
        auditTest(audit = audit) {
            client.delete("/api/scopes?scope=kartverk:demo.read") { fromApp(issuers.obo()) }
        }

        assertEquals(listOf(Outcome.ATTEMPTED, Outcome.SUCCESS), events.map { it.outcome })
        assertEquals(listOf(false, true), calledBefore)
        assertEquals(1, events.map { it.intRequestId }.distinct().size)
        assertEquals(events[0].actor, events[1].actor)
        assertEquals(events[0].target, events[1].target)
    }

    @Test
    fun `with intent on, a failed change is logged as attempted and then failed`() =
        auditTest(intent = true, digdir = { json(409, """{"error": "conflict"}""") }) {
            client.delete("/api/scopes?scope=kartverk:demo.read") { fromApp(issuers.obo()) }

            assertEquals(listOf(Outcome.ATTEMPTED, Outcome.FAILURE), events.map { it.outcome })
        }

    @Test
    fun `with intent on, a refused token logs no attempt`() = auditTest(intent = true) {
        client.delete("/api/scopes?scope=kartverk:demo.read") { fromApp(issuers.obo(audience = "another-app")) }

        assertTrue(events.isEmpty())
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `a new scope is logged with the name Digdir makes from prefix and subscope`() = auditTest {
        client.post("/api/scopes") {
            fromApp(issuers.obo())
            contentType(ContentType.Application.Json)
            setBody("""{"prefix": "kartverk", "subscope": "demo.read", "description": "Secret plans"}""")
        }

        val event = events.single()
        assertEquals("scope.created", event.action)
        assertEquals(AuditTarget.scope("kartverk:demo.read"), event.target)
        assertEquals(emptyMap(), event.detail)
    }

    @Test
    fun `an update logs which fields it sends, but not their values`() = auditTest {
        client.put("/api/scopes?scope=kartverk:demo.read") {
            fromApp(issuers.obo())
            contentType(ContentType.Application.Json)
            setBody("""{"description": "Secret plans", "active": true}""")
        }

        assertEquals(mapOf("fields" to "active,description"), events.single().detail)
    }

    @Test
    fun `an update names only Digdir's fields, and counts the others, since their names could hold anything`() = auditTest {
        client.put("/api/scopes?scope=kartverk:demo.read") {
            fromApp(issuers.obo())
            contentType(ContentType.Application.Json)
            setBody("""{"description": "Secret plans", "Bearer secret-token": null, "x": 1}""")
        }

        assertEquals(mapOf("fields" to "description", "unknown_fields" to "2"), events.single().detail)
    }

    @Test
    fun `giving and removing access is logged with the consumer`() =
        auditTest(digdir = { json(200, digdirScopeAccess("kartverk:demo.read")) }) {
            client.put("/api/scopeaccess/311718371?scope=kartverk:demo.read") { fromApp(issuers.obo()) }
            client.delete("/api/scopeaccess/311718371?scope=kartverk:demo.read") { fromApp(issuers.obo()) }

            assertEquals(listOf("scopeaccess.granted", "scopeaccess.removed"), events.map { it.action })
            events.forEach {
                assertEquals(AuditTarget.scope("kartverk:demo.read"), it.target)
                assertEquals(mapOf("consumer_orgno" to "311718371"), it.detail)
            }
        }

    @Test
    fun `reads are not logged unless asked for`() = auditTest(digdir = { json(200, jsonList()) }) {
        assertEquals(HttpStatusCode.OK, client.get("/api/scopeaccess/orgs?scope=kartverk:demo.read") { fromApp(issuers.obo()) }.status)

        assertTrue(events.isEmpty())
    }

    @Test
    fun `reads are logged when asked for`() = auditTest(reads = true, digdir = { json(200, jsonList()) }) {
        client.get("/api/scopes") { fromApp(issuers.obo()) }
        client.get("/api/scopeaccess/orgs?scope=kartverk:demo.read") { fromApp(issuers.obo()) }
        client.get("/api/scopeaccess/scopes?orgnr=311718371") { fromApp(issuers.obo()) }

        assertEquals(listOf("scope.listed", "scopeaccess.listed", "scopeaccess.listed"), events.map { it.action })
        assertEquals(AuditTarget.organization(OrganizationNumber.of("311718371")), events[2].target)
    }

    @Test
    fun `a read whose filtering fails is logged as a failure`() =
        auditTest(reads = true, filtering = failingFiltering, digdir = { json(200, jsonList()) }) {
            client.get("/api/scopes") { fromApp(issuers.obo()) }
            client.get("/api/scopeaccess/scopes?orgnr=311718371") { fromApp(issuers.obo()) }

            assertEquals(listOf("scope.listed", "scopeaccess.listed"), events.map { it.action })
            assertEquals(listOf(Outcome.FAILURE, Outcome.FAILURE), events.map { it.outcome })
            assertEquals(listOf("ExternalFilteringException", "ExternalFilteringException"), events.map { it.errorType })
        }

    @Test
    fun `a read checks the token before asking for the filter`() =
        auditTest(actorRequired = true, reads = true, filtering = failingFiltering) {
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/scopes") { fromApp() }.status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/scopeaccess/scopes?orgnr=311718371") { fromApp() }.status)

            assertTrue(filteringCalls.isEmpty())
        }

    @Test
    fun `an audit log that is down does not fail the change, and the failure is logged without the user`() {
        val failure = LoggerFactory.getLogger("audit.failure") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        failure.addAppender(appender)
        try {
            val audit = Audit(issuers.config(intent = true), { error("Could not send ${it.fields()}") }, null)
            auditTest(audit = audit) {
                assertEquals(HttpStatusCode.OK, client.delete("/api/scopes?scope=kartverk:demo.read") { fromApp(issuers.obo()) }.status)
            }
        } finally {
            failure.detachAppender(appender)
        }

        assertEquals(1, sent.size)
        val lines = appender.list.map { it.formattedMessage }
        assertEquals(2, lines.size, "expected the attempt and the result, got: $lines")
        assertTrue(lines.all { "scope.deleted" in it && "IllegalStateException" in it }, "got: $lines")
        assertTrue(lines.none { USERNAME in it || USER_OID in it }, "got: $lines")
        assertTrue(appender.list.all { it.throwableProxy == null })
    }

    @Test
    fun `with audit logging off, a token is not read`() = auditTest(audit = Audit.Off) {
        val response = client.delete("/api/scopes?scope=kartverk:demo.read") {
            fromApp()
            header(HttpHeaders.Authorization, "Bearer not-a-token")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertNull(response.headers[HttpHeaders.WWWAuthenticate])
    }

    @Test
    fun `the token is never logged`() {
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(appender)
        val token = issuers.obo()
        try {
            auditTest(audit = Audit(issuers.config(), LogbackAuditSink, "TEST")) {
                client.delete("/api/scopes?scope=kartverk:demo.read") { fromApp(token) }
                client.delete("/api/scopes?scope=kartverk:demo.read") { fromApp(issuers.obo(audience = "another-app")) }
            }
        } finally {
            root.detachAppender(appender)
        }
        val encoder = LogstashEncoder().apply {
            context = root.loggerContext
            start()
        }

        val lines = appender.list.map { encoder.encode(it).decodeToString() }
        assertTrue(lines.any { "\"log_type\":\"audit\"" in it })
        val signature = token.substringAfterLast('.')
        assertTrue(lines.none { signature in it || token.substringBefore('.') in it })
    }
}
