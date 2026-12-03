package no.kartverket.maskinportenmanagement.restserver.audit

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import net.logstash.logback.encoder.LogstashEncoder
import org.slf4j.LoggerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class LogbackAuditSinkTest {

    private val event = AuditEvent(
        eventId = "event-1",
        action = "scope.deleted",
        outcome = Outcome.FAILURE,
        statusCode = 409,
        errorType = null,
        target = AuditTarget.scope("kartverk:demo.read"),
        detail = mapOf("fields" to "active"),
        actor = Actor.workload(WORKLOAD),
        intRequestId = "int-1",
        extRequestId = "request-1",
        digdirEnvironment = "TEST",
    )

    private fun logged(): JsonObject {
        val logger = LoggerFactory.getLogger("audit") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            LogbackAuditSink.emit(event)
        } finally {
            logger.detachAppender(appender)
        }
        val encoder = LogstashEncoder().apply {
            context = logger.loggerContext
            start()
        }
        return Json.parseToJsonElement(encoder.encode(appender.list.single()).decodeToString()).jsonObject
    }

    @Test
    fun `an event is a JSON log line with the audit fields at the top`() {
        val json = logged()

        assertEquals(JsonPrimitive("audit"), json["log_type"])
        assertEquals(JsonPrimitive("audit"), json["logger_name"])
        assertEquals(JsonPrimitive("Audit: scope.deleted failure"), json["message"])
        assertEquals(JsonPrimitive("scope.deleted"), json["audit.action"])
        assertEquals(JsonPrimitive("failure"), json["audit.outcome"])
        assertEquals(JsonPrimitive(409), json["audit.status_code"])
        assertEquals(JsonPrimitive("kartverk:demo.read"), json["audit.target.id"])
        assertEquals(JsonPrimitive("active"), json["audit.detail.fields"])
        assertEquals(JsonPrimitive("workload"), json["audit.actor.type"])
        assertEquals(JsonPrimitive(WORKLOAD), json["audit.actor.workload"])
        assertEquals(JsonPrimitive("int-1"), json["audit.context.int_request_id"])
        assertEquals(JsonPrimitive("request-1"), json["audit.context.ext_request_id"])
    }

    @Test
    fun `fields without a value are left out`() {
        val json = logged()

        assertFalse("audit.actor.uid" in json)
        assertFalse("audit.actor.username" in json)
    }
}
