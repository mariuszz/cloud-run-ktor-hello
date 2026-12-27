package com.zamolski.crkhello.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CloudTraceContextTest {

    @Test
    fun `parses sampled W3C context using the sampling bit`() {
        val context = CloudTraceContext.fromTraceparent(
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-03",
        )

        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", context?.traceId)
        assertEquals("00f067aa0ba902b7", context?.spanId)
        assertTrue(context?.sampled == true)
    }

    @Test
    fun `rejects invalid or all-zero W3C identifiers`() {
        assertNull(
            CloudTraceContext.fromTraceparent(
                "00-00000000000000000000000000000000-00f067aa0ba902b7-01",
            ),
        )
        assertNull(
            CloudTraceContext.fromTraceparent(
                "00-4bf92f3577b34da6a3ce929d0e0e4736-not-hexadecimal-01",
            ),
        )
    }

    @Test
    fun `parses unsigned 64-bit Google span id`() {
        val context = CloudTraceContext.fromGoogleCloudTrace(
            "105445aa7843bc8bf206b12000100000/18446744073709551615;o=1",
        )

        assertEquals("105445aa7843bc8bf206b12000100000", context?.traceId)
        assertEquals("ffffffffffffffff", context?.spanId)
        assertTrue(context?.sampled == true)
    }

    @Test
    fun `rejects a short Google trace id instead of padding it`() {
        assertNull(CloudTraceContext.fromGoogleCloudTrace("105445aa/123;o=1"))
        assertNull(CloudTraceContext.fromGoogleCloudTrace("00000000000000000000000000000000/123;o=1"))
    }

    @Test
    fun `rejects a zero Google span id`() {
        assertNull(CloudTraceContext.fromGoogleCloudTrace("105445aa7843bc8bf206b12000100000/0;o=1"))
    }

    @Test
    fun `parses unsampled Google context`() {
        val context = CloudTraceContext.fromGoogleCloudTrace(
            "105445aa7843bc8bf206b12000100000/123;o=0",
        )

        assertEquals("000000000000007b", context?.spanId)
        assertFalse(context?.sampled ?: true)
    }
}
