package com.zamolski.crkhello.app

import com.google.auth.oauth2.GoogleCredentials
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.exporter.otlp.metrics.OtlpGrpcMetricExporter
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.metrics.export.AggregationTemporalitySelector
import io.opentelemetry.sdk.metrics.export.MetricExporter
import io.opentelemetry.sdk.metrics.export.MetricReader
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.semconv.ServiceAttributes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * Metrics for Cloud Run without "CPU always allocated".
 *
 * There is no background scheduler, because an idle instance gets almost no
 * CPU. Metrics leave the process on the request path while CPU is still
 * allocated ([flushIfDue]) and once more on SIGTERM ([shutdown]).
 *
 * Points go to the Telemetry (OTLP) API and are stored by Managed Service for
 * Prometheus as `prometheus.googleapis.com/<name>/<kind>` against the
 * `prometheus_target` monitored resource.
 */
object OpenTelemetryConfig {

    /**
     * Cloud Monitoring accepts one point per time series per 5 seconds, and the
     * Telemetry API inherits that limit. Exporting faster earns
     * "points were written more frequently than the maximum sampling period".
     */
    private val MIN_WRITE_INTERVAL = 5.seconds
    private val REQUEST_EXPORT_WAIT = 4.seconds
    private val SHUTDOWN_EXPORT_WAIT = 2.seconds

    /** Must stay below the request wait so a slow export is reported, not guessed. */
    private val EXPORTER_DEADLINE = 3.seconds

    // Order matters: object initializers run top-down, so this must stay below
    // MIN_WRITE_INTERVAL or the lower bound would read as zero.
    private val exportInterval: Duration = System.getenv("REQUEST_FLUSH_INTERVAL_SECONDS")
        ?.toLongOrNull()
        ?.seconds
        ?.coerceIn(MIN_WRITE_INTERVAL, 5.minutes)
        ?: 10.seconds

    private val endpoint: String =
        System.getenv("OTEL_EXPORTER_OTLP_ENDPOINT") ?: "https://telemetry.googleapis.com"

    private val logger = LoggerFactory.getLogger("cloud-run-ktor-hello")
    private val initLock = Any()

    /**
     * Earliest `System.nanoTime()` at which an export may start. Kept as a raw
     * Long because a `ValueTimeMark` in an `AtomicReference` would be boxed and
     * compared by identity, so `compareAndSet` could never succeed.
     */
    private val nextExportAtNanos = AtomicLong(System.nanoTime())

    // Written under initLock, read from request threads without it.
    @Volatile
    private var sdk: OpenTelemetrySdk? = null

    @Volatile
    private var metricReader: MetricReader? = null

    fun initialize(projectId: String?): OpenTelemetrySdk =
        synchronized(initLock) { sdk ?: createSdk(projectId).also { sdk = it } }

    /**
     * Exports buffered metrics while this request still holds CPU.
     *
     * Returns immediately when another request already exported within the
     * interval: that export snapshotted metrics before this request recorded
     * anything, so waiting for it would add latency without delivering our
     * points.
     */
    suspend fun flushIfDue() {
        val reader = metricReader ?: return
        if (!claimExportSlot(exportInterval)) return

        // export() blocks, so the response waits for it. The RPC itself is
        // capped by EXPORTER_DEADLINE; a token refresh is not, which is why the
        // first token is fetched at startup. If auth is broken the refresh is
        // retried and slow, but the claimed slot above means at most one
        // request per interval pays for it.
        withContext(Dispatchers.IO) {
            export(reader, REQUEST_EXPORT_WAIT, "request")
        }
    }

    /**
     * Called from `ApplicationStopped`, so the HTTP engine has already drained
     * and no handler can still be recording.
     */
    fun shutdown() {
        synchronized(initLock) {
            val instance = sdk ?: return
            try {
                val reader = metricReader
                when {
                    reader == null -> Unit
                    claimExportSlot(MIN_WRITE_INTERVAL) ->
                        export(reader, SHUTDOWN_EXPORT_WAIT, "shutdown")

                    else -> logger.info(
                        "Skipping final export: a write happened less than {} ago",
                        MIN_WRITE_INTERVAL,
                    )
                }

                val result = instance.shutdown().join(
                    SHUTDOWN_EXPORT_WAIT.inWholeMilliseconds,
                    TimeUnit.MILLISECONDS,
                )
                if (result.isSuccess) {
                    logger.info("OpenTelemetry shut down")
                } else {
                    logger.warn(
                        "OpenTelemetry shutdown did not finish within {}",
                        SHUTDOWN_EXPORT_WAIT,
                    )
                }
            } catch (e: Exception) {
                logger.error("Error during OpenTelemetry shutdown", e)
            } finally {
                sdk = null
                metricReader = null
            }
        }
    }

    private fun createSdk(projectId: String?): OpenTelemetrySdk {
        val meterProvider = SdkMeterProvider.builder().setResource(buildResource(projectId))
        createExporter(projectId)?.let { exporter ->
            val reader = OnDemandMetricReader(exporter)
            meterProvider.registerMetricReader(reader)
            metricReader = reader
        }

        nextExportAtNanos.set(System.nanoTime())
        val instance = OpenTelemetrySdk.builder()
            .setMeterProvider(meterProvider.build())
            .build()

        logger.info(
            "OpenTelemetry initialized: service={}, version={}, project={}, instance={}, " +
                "region={}, cloudRun={}, exporter={}, exportInterval={}",
            GcpRuntime.serviceName,
            GcpRuntime.serviceVersion,
            projectId ?: "unresolved",
            GcpRuntime.instanceId,
            GcpRuntime.region ?: "unresolved",
            GcpRuntime.cloudRun,
            if (metricReader != null) "otlp/$endpoint" else "none",
            exportInterval,
        )

        return instance
    }

    /**
     * Reserves the right to export. This is both the rate limit that keeps
     * writes within the one-point-per-5s rule and the guard that stops
     * concurrent requests from exporting at the same time.
     */
    private fun claimExportSlot(interval: Duration): Boolean {
        val intervalNanos = interval.inWholeNanoseconds
        while (true) {
            val nextAt = nextExportAtNanos.get()
            val now = System.nanoTime()
            // Compare a difference, not the values: nanoTime() may wrap around.
            if (now - nextAt < 0) return false
            if (nextExportAtNanos.compareAndSet(nextAt, now + intervalNanos)) return true
        }
    }

    private fun export(reader: MetricReader, wait: Duration, phase: String) {
        try {
            val result = reader.forceFlush().join(wait.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            if (!result.isSuccess) {
                logger.warn("Metric export on {} failed or exceeded {}", phase, wait)
            }
        } catch (e: Exception) {
            logger.error("Metric export on $phase failed", e)
        }
    }

    /**
     * OTLP over gRPC, which Google recommends for in-process SDK export because
     * the HTTP exporters in most SDKs cannot refresh the auth token between
     * exports.
     */
    private fun createExporter(projectId: String?): MetricExporter? {
        if (projectId == null) {
            // Every write carries the quota project, so there is nothing to send to.
            check(!GcpRuntime.cloudRun) {
                "No GCP project resolved on Cloud Run, cannot set x-goog-user-project"
            }
            logger.info("Skipping OTLP metric exporter: no GCP project resolved")
            return null
        }

        val credentials = try {
            applicationDefaultCredentials()
        } catch (e: IOException) {
            if (GcpRuntime.cloudRun) {
                throw IllegalStateException(
                    "No Application Default Credentials on Cloud Run (no silent fallback)",
                    e,
                )
            }
            logger.warn("Skipping OTLP metric exporter, no local credentials: {}", e.message)
            return null
        }

        // Fetch the first token while the container is still starting and has
        // CPU, so the first request does not pay for it.
        try {
            authHeaders(credentials, projectId)
        } catch (e: IOException) {
            logger.warn("Could not pre-fetch a Google access token: {}", e.message)
        }

        return OtlpGrpcMetricExporter.builder()
            .setEndpoint(endpoint)
            .setTimeout(EXPORTER_DEADLINE.toJavaDuration())
            // Cumulative keeps the Prometheus-native /counter and /histogram
            // suffixes. Delta series are documented to query poorly when they
            // are sparse, which is what a scale-to-zero service produces.
            .setAggregationTemporalitySelector(AggregationTemporalitySelector.alwaysCumulative())
            .setHeaders { authHeaders(credentials, projectId) }
            .build()
    }

    private fun applicationDefaultCredentials(): GoogleCredentials {
        val credentials = GoogleCredentials.getApplicationDefault()
        return if (credentials.createScopedRequired()) {
            credentials.createScoped(listOf(CLOUD_PLATFORM_SCOPE))
        } else {
            credentials
        }
    }

    /**
     * Called before every export, which is what keeps the bearer token fresh:
     * [GoogleCredentials] refreshes it when it is missing or expired.
     */
    private fun authHeaders(
        credentials: GoogleCredentials,
        projectId: String,
    ): Map<String, String> = buildMap {
        credentials.getRequestMetadata(URI.create(endpoint)).forEach { (header, values) ->
            values.firstOrNull()?.let { put(header, it) }
        }
        put("x-goog-user-project", projectId)
    }

    internal fun buildResource(projectId: String?): Resource {
        val builder = Resource.getDefault().toBuilder()
            // job=service.name and instance=service.instance.id on prometheus_target.
            .put(ServiceAttributes.SERVICE_NAME, GcpRuntime.serviceName)
            .put(ServiceAttributes.SERVICE_VERSION, GcpRuntime.serviceVersion)
            .put(ServiceAttributes.SERVICE_INSTANCE_ID, GcpRuntime.instanceId)

        projectId?.let {
            // The Telemetry API rejects a point outright when the resource has
            // no gcp.project_id ("Resource is missing required attribute"),
            // even though the documented prometheus_target mapping never
            // mentions it and claims the project is taken from credentials.
            builder.put(GCP_PROJECT_ID, it)
            builder.put(CLOUD_ACCOUNT_ID, it)
        }

        if (GcpRuntime.cloudRun) {
            // prometheus_target.location has no fallback value: a point without
            // it is rejected outright, so refuse to start rather than export
            // into a black hole.
            val region = checkNotNull(GcpRuntime.region) {
                "Could not resolve the Cloud Run region, prometheus_target.location would be empty"
            }
            builder.put(CLOUD_REGION, region)
            builder.put(CLOUD_PROVIDER, "gcp")
            // Resolves prometheus_target.cluster to "__run__".
            builder.put(CLOUD_PLATFORM, "gcp_cloud_run")
            builder.put(FAAS_NAME, GcpRuntime.serviceName)
            builder.put(FAAS_INSTANCE, GcpRuntime.instanceId)
            GcpRuntime.revision?.let { builder.put(FAAS_VERSION, it) }
        }

        return builder.build()
    }

    private const val CLOUD_PLATFORM_SCOPE = "https://www.googleapis.com/auth/cloud-platform"

    /** Required by the Telemetry API, not part of any semconv artifact. */
    private val GCP_PROJECT_ID = AttributeKey.stringKey("gcp.project_id")

    // cloud.* and faas.* still ship only in the incubating semconv artifact.
    private val CLOUD_PROVIDER = AttributeKey.stringKey("cloud.provider")
    private val CLOUD_PLATFORM = AttributeKey.stringKey("cloud.platform")
    private val CLOUD_ACCOUNT_ID = AttributeKey.stringKey("cloud.account.id")
    private val CLOUD_REGION = AttributeKey.stringKey("cloud.region")
    private val FAAS_NAME = AttributeKey.stringKey("faas.name")
    private val FAAS_VERSION = AttributeKey.stringKey("faas.version")
    private val FAAS_INSTANCE = AttributeKey.stringKey("faas.instance")
}
