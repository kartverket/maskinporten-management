package no.kartverket.maskinportenmanagement.restserver.observability

import io.ktor.http.HttpHeaders
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.callid.CallId
import io.ktor.server.plugins.callid.callIdMdc
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.request.path
import io.ktor.server.response.header
import no.kartverket.maskinportenmanagement.restserver.filtering.CLIENT_CERTIFICATE_HEADER
import org.slf4j.LoggerFactory
import java.util.UUID

internal fun Application.installCallLogging(accessLog: Boolean, accessLogHealth: Boolean) {
    // The call id is always ours, so it is unique. The caller's own request id is logged next to it, and sent back
    install(CallId) {
        generate { UUID.randomUUID().toString() }
        reply { call, id -> call.response.header(HttpHeaders.XRequestId, externalRequestId(call) ?: id) }
    }
    install(CallLogging) {
        mdc("workload") { workloadFrom(it.request.headers[CLIENT_CERTIFICATE_HEADER]) }
        mdc("ext_request_id", ::externalRequestId)
        callIdMdc("int_request_id")

        logger = LoggerFactory.getLogger("access")
        disableDefaultColors()
        filter { accessLog && (accessLogHealth || !it.request.path().startsWith("/health/")) }
    }
}

// The proxy appends its entry after any the caller sent, so only the last entry can be trusted.
internal fun workloadFrom(clientCertificate: String?): String? =
    clientCertificate
        ?.substringAfterLast(',')
        ?.split(';')
        ?.map { it.trim() }
        ?.lastOrNull { it.startsWith("URI=spiffe://") }
        ?.removePrefix("URI=")

internal fun externalRequestId(call: ApplicationCall): String? = call.request.headers[HttpHeaders.XRequestId]?.takeIf(::isSafeRequestId)

private val safeRequestId = Regex("[A-Za-z0-9._:-]{1,128}")

internal fun isSafeRequestId(requestId: String): Boolean = safeRequestId.matches(requestId)
