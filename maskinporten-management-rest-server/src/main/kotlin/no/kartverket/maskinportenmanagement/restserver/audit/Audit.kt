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
        val result = try {
            block()
        } catch (e: DigdirErrorResponseException) {
            val outcome = if (e.statusCode in 400..499) Outcome.REJECTED else Outcome.ERROR
            emit(call, action, outcome, e.statusCode, target, detail, actor)
            throw e
        } catch (e: Throwable) {
            emit(call, action, Outcome.ERROR, null, target, detail, actor)
            throw e
        }
        emit(call, action, Outcome.SUCCESS, null, target, detail, actor)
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

    private fun emit(
        call: ApplicationCall,
        action: String,
        outcome: Outcome,
        statusCode: Int?,
        target: AuditTarget,
        detail: Map<String, String>,
        actor: Actor,
    ) {
        val event = AuditEvent(
            eventId = UUID.randomUUID().toString(),
            action = action,
            outcome = outcome,
            statusCode = statusCode,
            target = target,
            detail = detail,
            actor = actor,
            intRequestId = call.callId,
            extRequestId = externalRequestId(call),
            digdirEnvironment = digdirEnvironment,
        )
        // The change is already made in Digdir, so a failure to log it must not turn the answer into an error
        try {
            sink.emit(event)
        } catch (e: Exception) {
            failureLog.error("Could not write audit event ${event.eventId} for ${event.action} ${event.outcome.value}", e)
        }
    }

    companion object {
        val Off = Audit(null, null, { }, null)

        private val failureLog = LoggerFactory.getLogger("audit.failure")
        private val bearer = Regex("Bearer +([^ ]+)", RegexOption.IGNORE_CASE)

        private fun bearerToken(value: String): String? = bearer.matchEntire(value.trim())?.groupValues?.get(1)
    }
}
