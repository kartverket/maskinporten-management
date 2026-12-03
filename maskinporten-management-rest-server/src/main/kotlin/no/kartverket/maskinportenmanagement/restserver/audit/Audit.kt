package no.kartverket.maskinportenmanagement.restserver.audit

import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.callid.callId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import no.kartverket.maskinportenmanagement.client.DigdirErrorResponseException
import no.kartverket.maskinportenmanagement.restserver.filtering.CLIENT_CERTIFICATE_HEADER
import no.kartverket.maskinportenmanagement.restserver.observability.externalRequestId
import no.kartverket.maskinportenmanagement.restserver.observability.workloadFrom
import org.slf4j.LoggerFactory
import java.util.UUID

class Audit internal constructor(
    private val config: AuditConfig?,
    private val tokens: ActorTokens?,
    private val sink: AuditSink,
    private val digdirEnvironment: String?,
) {
    internal constructor(config: AuditConfig, sink: AuditSink, digdirEnvironment: String?) :
        this(config, ActorTokens(config.tokenIssuers, config.clockSkew), sink, digdirEnvironment)

    // Resolves the actor before block calls Digdir, so a refused token changes nothing
    internal suspend fun <T> write(
        call: ApplicationCall,
        action: String,
        target: AuditTarget,
        detail: Map<String, String> = emptyMap(),
        block: suspend () -> T,
    ): T {
        if (config == null) return block()
        val actor = actorFor(call, config)
        val event = Event(call, action, target, detail, actor)
        if (config.intent) emit(event, Outcome.ATTEMPTED)
        val result = try {
            block()
        } catch (e: DigdirErrorResponseException) {
            emit(event, Outcome.FAILURE, statusCode = e.statusCode)
            throw e
        } catch (e: Throwable) {
            emit(event, Outcome.FAILURE, errorType = e::class.simpleName ?: e.javaClass.name)
            throw e
        }
        emit(event, Outcome.SUCCESS)
        return result
    }

    internal suspend fun <T> read(
        call: ApplicationCall,
        action: String,
        target: AuditTarget,
        detail: Map<String, String> = emptyMap(),
        block: suspend () -> T,
    ): T = if (config?.reads == true) write(call, action, target, detail, block) else block()

    private suspend fun actorFor(call: ApplicationCall, config: AuditConfig): Actor {
        val workload = workloadFrom(call.request.headers[CLIENT_CERTIFICATE_HEADER])
        val header = config.actorTokenHeader
        val values = call.request.headers.getAll(header).orEmpty()
        if (values.isEmpty()) {
            if (config.actorRequired) throw ActorTokenException("The $header header, with a token for the user, is required")
            return Actor.workload(workload)
        }
        val token = values.singleOrNull()?.let(::bearerToken)
            ?: throw ActorTokenException("The $header header must be sent once, as \"Bearer\" and a token")
        val tokens = checkNotNull(tokens)
        return withContext(Dispatchers.IO) { tokens.actorFrom(token, workload) }
    }

    private class Event(
        val call: ApplicationCall,
        val action: String,
        val target: AuditTarget,
        val detail: Map<String, String>,
        val actor: Actor,
    )

    private fun emit(event: Event, outcome: Outcome, statusCode: Int? = null, errorType: String? = null) {
        val auditEvent = AuditEvent(
            eventId = UUID.randomUUID().toString(),
            action = event.action,
            outcome = outcome,
            statusCode = statusCode,
            errorType = errorType,
            target = event.target,
            detail = event.detail,
            actor = event.actor,
            intRequestId = event.call.callId,
            extRequestId = externalRequestId(event.call),
            digdirEnvironment = digdirEnvironment,
        )
        // An audit log that is down must never fail the call. Only the exception's class is logged, since its message
        // could hold the event's fields, and they can name the user
        try {
            sink.emit(auditEvent)
        } catch (e: Exception) {
            failureLog.error(
                "Could not write the audit event {} for {} {}: {}",
                auditEvent.eventId,
                auditEvent.action,
                outcome.value,
                e.javaClass.name,
            )
        }
    }

    companion object {
        val Off = Audit(null, null, { }, null)

        private val failureLog = LoggerFactory.getLogger("audit.failure")
        private val bearer = Regex("Bearer +([^ ]+)", RegexOption.IGNORE_CASE)

        private fun bearerToken(value: String): String? = bearer.matchEntire(value.trim())?.groupValues?.get(1)
    }
}
