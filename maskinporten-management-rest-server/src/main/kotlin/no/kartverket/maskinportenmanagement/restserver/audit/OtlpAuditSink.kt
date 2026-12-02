package no.kartverket.maskinportenmanagement.restserver.audit

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.logs.Logger
import io.opentelemetry.api.logs.Severity
import io.opentelemetry.exporter.otlp.http.logs.OtlpHttpLogRecordExporter
import io.opentelemetry.exporter.otlp.logs.OtlpGrpcLogRecordExporter
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.logs.SdkLoggerProvider
import io.opentelemetry.sdk.logs.data.LogRecordData
import io.opentelemetry.sdk.logs.export.BatchLogRecordProcessor
import io.opentelemetry.sdk.logs.export.LogRecordExporter
import io.opentelemetry.sdk.resources.Resource
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant

internal class OtlpAuditSink(
    exporter: LogRecordExporter,
    resourceAttributes: Map<String, String> = emptyMap(),
) : AuditSink,
    AutoCloseable {

    constructor(config: AuditSinkConfig.Otlp) : this(exporterFor(config), config.resourceAttributes)

    private val provider: SdkLoggerProvider = SdkLoggerProvider.builder()
        .setResource(resource(resourceAttributes))
        .addLogRecordProcessor(BatchLogRecordProcessor.builder(FailureLoggingExporter(exporter)).build())
        .build()

    private val logger: Logger = provider.get("audit")

    override fun emit(event: AuditEvent) {
        logger.logRecordBuilder()
            .setTimestamp(Instant.now())
            .setSeverity(Severity.INFO)
            .setSeverityText("INFO")
            .setEventName(EVENT_NAME)
            .setBody("Audit: ${event.action} ${event.outcome.value}")
            .setAllAttributes(attributes(event))
            .emit()
    }

    // Sends what is still batched, so stopping the server does not lose events
    override fun close() = provider.close()

    private class FailureLoggingExporter(private val delegate: LogRecordExporter) : LogRecordExporter by delegate {
        override fun export(logs: Collection<LogRecordData>): CompletableResultCode {
            val result = delegate.export(logs)
            result.whenComplete {
                if (!result.isSuccess) failureLog.error("Could not send ${logs.size} audit events to the OTLP endpoint")
            }
            return result
        }
    }

    companion object {
        const val EVENT_NAME = "audit.log"
        private const val SERVICE_NAME = "maskinporten-management"
        private val TIMEOUT: Duration = Duration.ofSeconds(10)
        private val failureLog = LoggerFactory.getLogger("audit.failure")

        private fun exporterFor(config: AuditSinkConfig.Otlp): LogRecordExporter = when (config.protocol) {
            OtlpProtocol.GRPC -> OtlpGrpcLogRecordExporter.builder()
                .setEndpoint(config.endpoint.toString())
                .setTimeout(TIMEOUT)
                .build()

            OtlpProtocol.HTTP_PROTOBUF -> OtlpHttpLogRecordExporter.builder()
                .setEndpoint(config.endpoint.toString())
                .setTimeout(TIMEOUT)
                .build()
        }

        private fun resource(attributes: Map<String, String>): Resource {
            val builder = Attributes.builder().put("service.name", SERVICE_NAME)
            attributes.forEach { (key, value) -> builder.put(key, value) }
            return Resource.getDefault().merge(Resource.create(builder.build()))
        }

        private fun attributes(event: AuditEvent): Attributes {
            val builder = Attributes.builder()
            event.fields().forEach { (key, value) ->
                when (value) {
                    is Int -> builder.put(AttributeKey.longKey(key), value.toLong())
                    else -> builder.put(AttributeKey.stringKey(key), value.toString())
                }
            }
            return builder.build()
        }
    }
}
