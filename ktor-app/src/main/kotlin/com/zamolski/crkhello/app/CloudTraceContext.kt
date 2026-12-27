package com.zamolski.crkhello.app

import io.ktor.http.Headers

/**
 * W3C `traceparent` and Google `X-Cloud-Trace-Context` for Cloud Logging correlation.
 */
data class CloudTraceContext(
    val traceId: String,
    val spanId: String,
    val sampled: Boolean,
) {
    fun loggingTrace(projectId: String): String =
        "projects/$projectId/traces/$traceId"

    companion object {
        private const val TRACE_ID_LENGTH = 32
        private const val SPAN_ID_LENGTH = 16

        fun from(headers: Headers): CloudTraceContext? =
            fromTraceparent(headers["traceparent"])
                ?: fromGoogleCloudTrace(headers["X-Cloud-Trace-Context"])

        internal fun fromTraceparent(header: String?): CloudTraceContext? {
            val parts = header?.trim()?.split('-') ?: return null
            if (parts.size != 4 || parts[0] != "00") return null
            val traceId = parts[1].asHexId(TRACE_ID_LENGTH) ?: return null
            val spanId = parts[2].asHexId(SPAN_ID_LENGTH) ?: return null
            val flags = parts[3].toIntOrNull(16) ?: return null
            return CloudTraceContext(traceId, spanId, sampled = flags and 0x01 != 0)
        }

        internal fun fromGoogleCloudTrace(header: String?): CloudTraceContext? {
            val raw = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val traceAndSpan = raw.substringBefore(';')
            if ('/' !in traceAndSpan) return null
            val traceId = traceAndSpan.substringBefore('/').asHexId(TRACE_ID_LENGTH) ?: return null
            val spanId = traceAndSpan.substringAfter('/').asGoogleSpanId() ?: return null
            val options = raw.substringAfter(';', missingDelimiterValue = "")
            return CloudTraceContext(traceId, spanId, sampled = "o=1" in options)
        }

        /**
         * Cloud Trace always sends ids at full length. Padding a shorter value
         * would fabricate an id that no trace in Cloud Trace uses, so anything
         * else is rejected rather than silently mis-correlated.
         */
        private fun String.asHexId(length: Int): String? {
            val hex = lowercase()
            if (hex.length != length) return null
            if (!hex.all { it.isLowerHex() }) return null
            if (hex.all { it == '0' }) return null
            return hex
        }

        /** Google sends SPAN_ID as an unsigned 64-bit decimal; Cloud Logging wants hex. */
        private fun String.asGoogleSpanId(): String? =
            toULongOrNull()
                ?.takeIf { it != 0uL }
                ?.toString(16)
                ?.padStart(SPAN_ID_LENGTH, '0')

        private fun Char.isLowerHex(): Boolean = this in '0'..'9' || this in 'a'..'f'
    }
}
