package com.zamolski.crkhello.app

import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

/**
 * Cloud Run / GCP environment: env vars first, then the metadata server.
 * Placeholder image values such as "local" are ignored so Cloud Run can still
 * resolve the real project via metadata.
 */
object GcpRuntime {
    private val logger = LoggerFactory.getLogger("cloud-run-ktor-hello")

    val cloudRun: Boolean = !env("K_SERVICE").isNullOrBlank()

    val serviceName: String =
        env("SERVICE_NAME") ?: env("K_SERVICE") ?: "cloud-run-ktor-hello"

    val serviceVersion: String =
        env("SERVICE_VERSION") ?: env("K_REVISION") ?: "1.0.0"

    val revision: String? = env("K_REVISION")

    /** Null when no project could be resolved; callers must not invent one. */
    val projectId: String? by lazy { resolveProjectId() }

    val region: String? by lazy {
        env("CLOUD_RUN_REGION") ?: metadata("instance/region")?.substringAfterLast('/')
    }

    /**
     * Must be unique per instance: Cloud Monitoring rejects two writes to the
     * same time series within 5 seconds, so instances sharing an id would drop
     * each other's points. Cloud Run sets the container hostname to "localhost"
     * for every instance, which is why HOSTNAME is never used here.
     */
    val instanceId: String by lazy {
        env("SERVICE_INSTANCE_ID")
            ?: metadata("instance/id")
            ?: UUID.randomUUID().toString()
    }

    private fun resolveProjectId(): String? {
        PROJECT_ENV_VARS
            .firstNotNullOfOrNull { name -> env(name)?.takeIf { it !in PLACEHOLDERS } }
            ?.let { return it }

        metadata("project/project-id")?.let { return it }

        if (cloudRun) {
            logger.warn("Could not resolve GCP project id (env + metadata)")
        }
        return null
    }

    private fun env(name: String): String? =
        System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }

    private fun metadata(path: String): String? {
        if (!cloudRun) return null

        val request = HttpRequest.newBuilder(URI.create("$METADATA_BASE/$path"))
            .timeout(METADATA_TIMEOUT)
            .header("Metadata-Flavor", "Google")
            .GET()
            .build()

        return try {
            val response = client.send(request, HttpResponse.BodyHandlers.ofString())
            response.body().trim().takeIf { response.statusCode() == 200 && it.isNotEmpty() }
        } catch (e: IOException) {
            logger.warn("GCP metadata {} unavailable: {}", path, e.message)
            null
        } catch (e: InterruptedException) {
            // Shutdown may interrupt us mid-lookup; leave the flag for the caller.
            Thread.currentThread().interrupt()
            logger.warn("GCP metadata {} lookup interrupted", path)
            null
        }
    }

    private val PROJECT_ENV_VARS = listOf("GOOGLE_CLOUD_PROJECT", "GCLOUD_PROJECT", "PROJECT_ID")
    private val PLACEHOLDERS = setOf("unknown", "local")
    private val METADATA_TIMEOUT: Duration = Duration.ofSeconds(1)
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(METADATA_TIMEOUT)
        .build()
    private const val METADATA_BASE = "http://metadata.google.internal/computeMetadata/v1"
}
