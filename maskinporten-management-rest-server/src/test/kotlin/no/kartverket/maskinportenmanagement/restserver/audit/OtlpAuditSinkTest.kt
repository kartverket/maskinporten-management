package no.kartverket.maskinportenmanagement.restserver.audit

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpServer
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.logs.data.LogRecordData
import io.opentelemetry.sdk.logs.export.LogRecordExporter
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class OtlpAuditSinkTest {

    private val event = AuditEvent(
        eventId = "event-1",
        action = "scopeaccess.granted",
        outcome = Outcome.FAILURE,
        statusCode = 409,
        errorType = null,
        target = AuditTarget.scope("kartverk:demo.read"),
        detail = mapOf("consumer_orgno" to "311718371"),
        actor = Actor.workload(WORKLOAD),
        intRequestId = "int-1",
        extRequestId = "request-1",
        digdirEnvironment = "TEST",
    )

    private fun sent(resourceAttributes: Map<String, String> = emptyMap()): LogRecordData {
        val records = mutableListOf<LogRecordData>()
        val exporter = object : LogRecordExporter {
            override fun export(logs: Collection<LogRecordData>): CompletableResultCode {
                records += logs
                return CompletableResultCode.ofSuccess()
            }

            override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()

            override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
        }
        OtlpAuditSink(exporter, resourceAttributes).use { it.emit(event) }
        return records.single()
    }

    @Test
    fun `an event is a log record with the audit fields as attributes`() {
        val record = sent()

        assertEquals(OtlpAuditSink.EVENT_NAME, record.eventName)
        assertEquals("Audit: scopeaccess.granted failure", record.bodyValue?.asString())
        assertEquals("audit", record.instrumentationScopeInfo.name)
        val attributes = record.attributes
        assertEquals("scopeaccess.granted", attributes.get(AttributeKey.stringKey("audit.action")))
        assertEquals("failure", attributes.get(AttributeKey.stringKey("audit.outcome")))
        assertEquals(409L, attributes.get(AttributeKey.longKey("audit.status_code")))
        assertEquals("311718371", attributes.get(AttributeKey.stringKey("audit.detail.consumer_orgno")))
        assertEquals(WORKLOAD, attributes.get(AttributeKey.stringKey("audit.actor.workload")))
        assertNull(attributes.get(AttributeKey.stringKey("audit.actor.uid")))
    }

    @Test
    fun `the resource names the service, with the attributes from the settings`() {
        val resource = sent(mapOf("k8s.cluster.name" to "atkv3-prod", "service.name" to "renamed")).resource

        assertEquals("atkv3-prod", resource.getAttribute(AttributeKey.stringKey("k8s.cluster.name")))
        assertEquals("renamed", resource.getAttribute(AttributeKey.stringKey("service.name")))
    }

    @Test
    fun `the service is named maskinporten-management by default`() {
        assertEquals("maskinporten-management", sent().resource.getAttribute(AttributeKey.stringKey("service.name")))
    }

    @Test
    fun `a failed export is logged as an audit failure`() {
        val failing = object : LogRecordExporter {
            override fun export(logs: Collection<LogRecordData>) = CompletableResultCode.ofFailure()

            override fun flush() = CompletableResultCode.ofSuccess()

            override fun shutdown() = CompletableResultCode.ofSuccess()
        }
        val logger = LoggerFactory.getLogger("audit.failure") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            OtlpAuditSink(failing).use { it.emit(event) }
        } finally {
            logger.detachAppender(appender)
        }

        assertEquals("Could not send 1 audit events to the OTLP endpoint", appender.list.single().formattedMessage)
    }

    @Test
    fun `an exporter that throws is logged with only the type of the error, since its message could name the user`() {
        val throwing = object : LogRecordExporter {
            override fun export(logs: Collection<LogRecordData>): CompletableResultCode =
                throw IllegalStateException("Could not send ${logs.map { it.attributes }}")

            override fun flush() = CompletableResultCode.ofSuccess()

            override fun shutdown() = CompletableResultCode.ofSuccess()
        }
        val logger = LoggerFactory.getLogger("audit.failure") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            OtlpAuditSink(throwing).use { it.emit(event) }
        } finally {
            logger.detachAppender(appender)
        }

        val line = appender.list.single()
        assertEquals("Could not send 1 audit events to the OTLP endpoint: java.lang.IllegalStateException", line.formattedMessage)
        assertNull(line.throwableProxy)
    }

    @Test
    fun `an event that does not fit in the queue is dropped, and that is logged without its details`() {
        val pending = LinkedBlockingQueue<CompletableResultCode>()
        val sent = CopyOnWriteArrayList<LogRecordData>()
        val slow = object : LogRecordExporter {
            override fun export(logs: Collection<LogRecordData>): CompletableResultCode {
                sent += logs
                return CompletableResultCode().also { pending += it }
            }

            override fun flush() = CompletableResultCode.ofSuccess()

            override fun shutdown() = CompletableResultCode.ofSuccess()
        }
        val logger = LoggerFactory.getLogger("audit.failure") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            OtlpAuditSink(slow, queueSize = 1).use { sink ->
                sink.emit(event)
                sink.emit(event.copy(eventId = "event-2"))
                assertNotNull(pending.poll(10, TimeUnit.SECONDS)).succeed()
                sink.emit(event.copy(eventId = "event-3"))
                assertNotNull(pending.poll(10, TimeUnit.SECONDS)).succeed()
            }
        } finally {
            logger.detachAppender(appender)
        }

        assertEquals(listOf("event-1", "event-3"), sent.map { it.attributes.get(AttributeKey.stringKey("audit.event_id")) })
        val message = appender.list.single().formattedMessage
        assertEquals(
            "Dropped the audit event scopeaccess.granted failure, since 1 events are waiting to be sent to the OTLP endpoint",
            message,
        )
    }

    @Test
    fun `events are sent to an http protobuf endpoint`() {
        val requests = LinkedBlockingQueue<Pair<String, String?>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                exchange.requestBody.readAllBytes()
                requests += exchange.requestURI.path to exchange.requestHeaders.getFirst("Content-Type")
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
            }
            start()
        }
        try {
            val endpoint = URI("http://127.0.0.1:${server.address.port}/v1/logs")
            OtlpAuditSink(AuditSinkConfig.Otlp(endpoint, OtlpProtocol.HTTP_PROTOBUF)).use { it.emit(event) }

            val (path, contentType) = assertNotNull(requests.poll(10, TimeUnit.SECONDS))
            assertEquals("/v1/logs", path)
            assertContains(contentType.orEmpty(), "application/x-protobuf")
        } finally {
            server.stop(0)
        }
    }
}
