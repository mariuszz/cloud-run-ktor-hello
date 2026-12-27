package com.zamolski.crkhello.app

import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.common.export.MemoryMode
import io.opentelemetry.sdk.metrics.Aggregation
import io.opentelemetry.sdk.metrics.InstrumentType
import io.opentelemetry.sdk.metrics.data.AggregationTemporality
import io.opentelemetry.sdk.metrics.export.CollectionRegistration
import io.opentelemetry.sdk.metrics.export.MetricExporter
import io.opentelemetry.sdk.metrics.export.MetricReader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A metric reader without a background scheduler.
 *
 * Cloud Run with request-based CPU cannot reliably run periodic tasks while
 * idle. Collection therefore happens only when [forceFlush] is called from a
 * request or the SIGTERM path.
 */
class OnDemandMetricReader(
    private val exporter: MetricExporter,
) : MetricReader {
    @Volatile
    private var registration: CollectionRegistration = CollectionRegistration.noop()
    private val closed = AtomicBoolean(false)

    override fun register(registration: CollectionRegistration) {
        this.registration = registration
    }

    override fun getAggregationTemporality(
        instrumentType: InstrumentType,
    ): AggregationTemporality = exporter.getAggregationTemporality(instrumentType)

    override fun getDefaultAggregation(
        instrumentType: InstrumentType,
    ): Aggregation = exporter.getDefaultAggregation(instrumentType)

    override fun getMemoryMode(): MemoryMode = exporter.memoryMode

    override fun forceFlush(): CompletableResultCode {
        if (closed.get()) return CompletableResultCode.ofFailure()

        val metrics = registration.collectAllMetrics()
        if (metrics.isEmpty()) return CompletableResultCode.ofSuccess()
        return exporter.export(metrics)
    }

    override fun shutdown(): CompletableResultCode {
        if (!closed.compareAndSet(false, true)) {
            return CompletableResultCode.ofSuccess()
        }
        return exporter.shutdown()
    }
}
