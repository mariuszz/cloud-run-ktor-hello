package com.zamolski.crkhello.app

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.request.path
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import kotlinx.coroutines.delay
import net.logstash.logback.argument.StructuredArguments.kv
import org.slf4j.LoggerFactory
import kotlin.random.Random
import kotlin.random.nextInt
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlin.time.measureTime

private val cloudTraceKey = AttributeKey<CloudTraceContext>("cloudTrace")

fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    val buildMode = System.getenv("BUILD_MODE") ?: "UNKNOWN"
    val logger = LoggerFactory.getLogger("cloud-run-ktor-hello")
    val projectId = GcpRuntime.projectId

    val server = embeddedServer(Netty, port = port) {
        configureLogging(projectId)
        val sdk = OpenTelemetryConfig.initialize(projectId)

        // start() installs Ktor's own JVM shutdown hook, so registering a second
        // one would run both concurrently with no ordering. ApplicationStopped is
        // raised after the engine has drained, which is the order we need.
        monitor.subscribe(ApplicationStopped) { OpenTelemetryConfig.shutdown() }

        val meter = sdk.getMeter("cloud-run-ktor-hello")
        val processedCounter = meter.counterBuilder("reports_processed_total")
            .setDescription("Processed reports counter")
            .build()
        val processingTime = meter.histogramBuilder("report_processing_ms")
            .setDescription("Report processing time in milliseconds")
            .setUnit("ms")
            .build()

        routing {
            get("/") {
                call.respondText(
                    "Hello from Cloud Run! [$buildMode], project id: ${projectId ?: "unresolved"}",
                )
            }
            get("/health") {
                call.respondText("OK")
            }
            get("/error") {
                logger.error("Thrown exception", RuntimeException())
                call.respondText("ERROR")
            }
            get("/process") {
                val elapsed = measureTime {
                    delay(Random.nextInt(500..1500).milliseconds)
                }
                processedCounter.add(1)
                processingTime.record(elapsed.toDouble(DurationUnit.MILLISECONDS))
                // Durable record of the business event. Metrics are aggregated
                // telemetry and may be dropped; this log line is not.
                logger.info(
                    "Report processed",
                    kv("event", "report_processed"),
                    kv("processing_ms", elapsed.inWholeMilliseconds),
                )
                OpenTelemetryConfig.flushIfDue()
                call.respondText("Processed in ${elapsed.inWholeMilliseconds}ms")
            }
        }
    }

    // Cloud Run sends SIGKILL 10s after SIGTERM. Keep engine shutdown short so
    // the final metric export still fits in that budget.
    server.engineConfig.shutdownGracePeriod = 1.seconds.inWholeMilliseconds
    server.engineConfig.shutdownTimeout = 3.seconds.inWholeMilliseconds

    server.start(wait = true)
}

fun Application.configureLogging(projectId: String?) {
    install(CallLogging) {
        filter { call -> call.request.path() != "/health" }

        // Ktor colorizes the default format unconditionally, which would leave
        // raw ANSI escapes inside the JSON message field in Cloud Logging.
        disableDefaultColors()

        mdc("logging.googleapis.com/trace") { call ->
            projectId?.let { project -> call.cloudTrace()?.loggingTrace(project) }
        }
        mdc("logging.googleapis.com/spanId") { call ->
            call.cloudTrace()?.spanId
        }
        mdc("logging.googleapis.com/trace_sampled") { call ->
            call.cloudTrace()?.sampled?.toString() ?: "false"
        }
    }
}

private fun ApplicationCall.cloudTrace(): CloudTraceContext? {
    attributes.getOrNull(cloudTraceKey)?.let { return it }
    val parsed = CloudTraceContext.from(request.headers) ?: return null
    attributes.put(cloudTraceKey, parsed)
    return parsed
}
