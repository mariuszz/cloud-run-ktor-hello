package com.zamolski.crkhello.app

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.semconv.ServiceAttributes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Managed Service for Prometheus derives `prometheus_target.job` from
 * `service.name` and `prometheus_target.instance` from `service.instance.id`,
 * and rejects any point whose instance label is empty.
 */
class MetricResourceTest {

    @Test
    fun `resource carries the identity that prometheus_target requires`() {
        val resource = OpenTelemetryConfig.buildResource("demo-project")

        assertEquals(
            GcpRuntime.serviceName,
            resource.getAttribute(ServiceAttributes.SERVICE_NAME),
        )

        val instanceId = resource.getAttribute(ServiceAttributes.SERVICE_INSTANCE_ID)
        assertNotNull(instanceId, "service.instance.id must be set or the point is rejected")
        assertEquals(GcpRuntime.instanceId, instanceId)
    }

    /**
     * Without this attribute the Telemetry API answers "Resource is missing
     * required attribute" and drops every point, so it is worth a test even
     * though no exporter is involved here.
     */
    @Test
    fun `resource carries the project id the Telemetry API requires`() {
        val resource = OpenTelemetryConfig.buildResource("demo-project")

        assertEquals("demo-project", resource.getAttribute(GCP_PROJECT_ID))
        assertEquals("demo-project", resource.getAttribute(CLOUD_ACCOUNT_ID))
    }

    @Test
    fun `project id is only attached when it was resolved`() {
        val resource = OpenTelemetryConfig.buildResource(null)

        assertNull(resource.getAttribute(GCP_PROJECT_ID))
        assertNull(resource.getAttribute(CLOUD_ACCOUNT_ID))
    }

    private companion object {
        val GCP_PROJECT_ID = AttributeKey.stringKey("gcp.project_id")
        val CLOUD_ACCOUNT_ID = AttributeKey.stringKey("cloud.account.id")
    }
}
