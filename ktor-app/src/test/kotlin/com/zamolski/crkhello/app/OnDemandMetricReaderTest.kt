package com.zamolski.crkhello.app

import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.metrics.Aggregation
import io.opentelemetry.sdk.metrics.InstrumentType
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.metrics.data.AggregationTemporality
import io.opentelemetry.sdk.metrics.data.MetricData
import io.opentelemetry.sdk.metrics.export.AggregationTemporalitySelector
import io.opentelemetry.sdk.metrics.export.DefaultAggregationSelector
import io.opentelemetry.sdk.metrics.export.MetricExporter
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OnDemandMetricReaderTest {

    @Test
    fun `exports collected metrics only when explicitly flushed`() {
        val exporter = RecordingMetricExporter()
        val reader = OnDemandMetricReader(exporter)
        val provider = SdkMeterProvider.builder()
            .registerMetricReader(reader)
            .build()
        val counter = provider.get("test").counterBuilder("processed").build()

        counter.add(1)
        assertEquals(0, exporter.exportCalls)

        val result = reader.forceFlush().join(1, TimeUnit.SECONDS)

        assertTrue(result.isSuccess)
        assertEquals(1, exporter.exportCalls)
        assertEquals(1, exporter.lastExport.size)

        provider.shutdown().join(1, TimeUnit.SECONDS)
        assertTrue(exporter.closed)
    }

    @Test
    fun `reports the exporter temporality so points land as cumulative`() {
        val reader = OnDemandMetricReader(RecordingMetricExporter())

        assertEquals(
            AggregationTemporality.CUMULATIVE,
            reader.getAggregationTemporality(InstrumentType.COUNTER),
        )
        assertEquals(
            AggregationTemporality.CUMULATIVE,
            reader.getAggregationTemporality(InstrumentType.HISTOGRAM),
        )
    }

    @Test
    fun `does not export after shutdown`() {
        val exporter = RecordingMetricExporter()
        val reader = OnDemandMetricReader(exporter)

        reader.shutdown().join(1, TimeUnit.SECONDS)
        val result = reader.forceFlush().join(1, TimeUnit.SECONDS)

        assertFalse(result.isSuccess)
        assertEquals(0, exporter.exportCalls)
    }
}

private class RecordingMetricExporter : MetricExporter {
    var exportCalls: Int = 0
    var lastExport: Collection<MetricData> = emptyList()
    var closed: Boolean = false

    override fun export(metrics: Collection<MetricData>): CompletableResultCode {
        exportCalls += 1
        lastExport = metrics
        return CompletableResultCode.ofSuccess()
    }

    override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()

    override fun shutdown(): CompletableResultCode {
        closed = true
        return CompletableResultCode.ofSuccess()
    }

    override fun getAggregationTemporality(
        instrumentType: InstrumentType,
    ): AggregationTemporality =
        AggregationTemporalitySelector.alwaysCumulative()
            .getAggregationTemporality(instrumentType)

    override fun getDefaultAggregation(
        instrumentType: InstrumentType,
    ): Aggregation =
        DefaultAggregationSelector.getDefault()
            .getDefaultAggregation(instrumentType)
}
