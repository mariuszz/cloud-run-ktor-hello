package com.zamolski.crkhello.app

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.OutputStreamAppender
import ch.qos.logback.core.read.ListAppender
import net.logstash.logback.argument.StructuredArguments.kv
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Guards the JSON encoder configuration: without the `<arguments/>` provider in
 * logback.xml, `kv(...)` fields are silently dropped and business events lose
 * their payload.
 */
class StructuredLoggingTest {

    @Test
    fun `structured arguments are serialized into the json log`() {
        val context = LoggerFactory.getILoggerFactory() as LoggerContext
        val root = context.getLogger(Logger.ROOT_LOGGER_NAME)

        val captured = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(captured)
        try {
            LoggerFactory.getLogger("cloud-run-ktor-hello").info(
                "Report processed",
                kv("event", "report_processed"),
                kv("processing_ms", 1234L),
            )
        } finally {
            root.detachAppender(captured)
        }

        @Suppress("UNCHECKED_CAST")
        val jsonAppender = root.getAppender("JSON_CONSOLE") as OutputStreamAppender<ILoggingEvent>
        val json = String(jsonAppender.encoder.encode(captured.list.single()))

        assertTrue(json.contains("\"event\":\"report_processed\""), "missing event field in: $json")
        assertTrue(json.contains("\"processing_ms\":1234"), "missing processing_ms field in: $json")
        assertTrue(json.contains("\"severity\":\"INFO\""), "missing Cloud Logging severity in: $json")
    }
}
