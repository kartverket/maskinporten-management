package no.kartverket.maskinportenmanagement.restserver.audit

import net.logstash.logback.marker.Markers
import no.kartverket.maskinportenmanagement.client.OrganizationNumber
import no.kartverket.maskinportenmanagement.client.Scope
import org.slf4j.LoggerFactory

internal enum class Outcome(val value: String) {
    ATTEMPTED("attempted"),
    SUCCESS("success"),
    FAILURE("failure"),
}

internal data class AuditTarget(val type: String, val id: String?) {
    companion object {
        val scopes = AuditTarget("scope", null)

        fun scope(name: String) = AuditTarget("scope", name)

        fun scope(scope: Scope) = scope(scope.value)

        fun organization(orgnr: OrganizationNumber) = AuditTarget("organization", orgnr.value)
    }
}

internal data class AuditEvent(
    val eventId: String,
    val action: String,
    val outcome: Outcome,
    val statusCode: Int?,
    val errorType: String?,
    val target: AuditTarget,
    val detail: Map<String, String>,
    val actor: Actor,
    val intRequestId: String?,
    val extRequestId: String?,
    val digdirEnvironment: String?,
) {
    fun fields(): Map<String, Any> = buildMap {
        put("audit.event_id", eventId)
        put("audit.version", VERSION)
        put("audit.action", action)
        put("audit.outcome", outcome.value)
        statusCode?.let { put("audit.status_code", it) }
        errorType?.let { put("audit.error_type", it) }
        put("audit.target.type", target.type)
        target.id?.let { put("audit.target.id", it) }
        detail.forEach { (key, value) -> put("audit.detail.$key", value) }
        put("audit.actor.type", actor.type.value)
        actor.uid?.let { put("audit.actor.uid", it) }
        actor.username?.let { put("audit.actor.username", it) }
        actor.authAuthority?.let { put("audit.actor.auth_authority", it) }
        actor.authMode?.let { put("audit.actor.auth_mode", it.value) }
        actor.via?.let { put("audit.actor.via", it) }
        actor.client?.let { put("audit.actor.client", it) }
        actor.originClient?.let { put("audit.actor.origin_client", it) }
        actor.workload?.let { put("audit.actor.workload", it) }
        intRequestId?.let { put("audit.context.int_request_id", it) }
        extRequestId?.let { put("audit.context.ext_request_id", it) }
        digdirEnvironment?.let { put("audit.context.digdir_environment", it) }
    }

    private companion object {
        const val VERSION = "1"
    }
}

internal fun interface AuditSink {
    fun emit(event: AuditEvent)
}

internal object LogbackAuditSink : AuditSink {
    private val log = LoggerFactory.getLogger("audit")

    override fun emit(event: AuditEvent) {
        log.info(
            Markers.appendEntries(mapOf("log_type" to "audit") + event.fields()),
            "Audit: {} {}",
            event.action,
            event.outcome.value,
        )
    }
}
