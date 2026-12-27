# cloud-run-ktor-hello

Minimal HTTP service written in **Kotlin + Ktor**, built with Gradle (Docker or Jib) and configured for **Google Cloud Run** with structured Cloud Logging (W3C `traceparent` correlation) and custom OpenTelemetry OTLP metrics in **Cloud Monitoring**.

Companion repository for the blog series **[Cloud Run i Kotlin](https://zamolski.com/series/cloud-run-i-kotlin/)**.

## Endpoints

- `GET /` — basic hello response with build mode and resolved GCP project ID
- `GET /health` — health check (excluded from `CallLogging`)
- `GET /process` — simulates work (500–1500 ms), records custom metrics (`reports_processed_total`, `report_processing_ms`), emits a structured JSON event log, and flushes metrics on demand
- `GET /error` — logs a sample exception for Cloud Logging / Error Reporting verification

## Quick start

Run tests:

```bash
./gradlew check
```

Run locally with Gradle:

```bash
./gradlew :ktor-docker:run
```

Build container with Jib (local Docker daemon):

```bash
./gradlew :ktor-jib:jibDockerBuild
docker run -p 8080:8080 cloud-run-ktor-hello-local
```

Build container with Dockerfile:

```bash
docker build -f ktor-docker/Dockerfile -t cloud-run-ktor-hello .
docker run -p 8080:8080 cloud-run-ktor-hello
```

## Telemetry on Cloud Run (OTLP → Cloud Monitoring)

Metrics are exported over **OTLP gRPC** to Google's Telemetry API (`https://telemetry.googleapis.com`) and stored in Cloud Monitoring under Managed Service for Prometheus (`prometheus_target`):

| Instrument | Cloud Monitoring metric |
| --- | --- |
| `reports_processed_total` | `prometheus.googleapis.com/reports_processed_total/counter` |
| `report_processing_ms` | `prometheus.googleapis.com/report_processing_ms/histogram` |

Key Cloud Run design choices implemented in `ktor-app`:

- **On-demand flush (`OnDemandMetricReader`)**: Cloud Run throttles CPU between requests, so metrics are exported on the request path (`flushIfDue()`, rate-limited to `>= 5s`) and once more on Ktor's `ApplicationStopped` event instead of using `PeriodicMetricReader`.
- **Per-instance identity (`GcpRuntime`)**: Cloud Run sets `HOSTNAME=localhost` on every container; `service.instance.id`, `cloud.region`, and `gcp.project_id` are resolved from env vars / the Cloud Run metadata server.
- **Standard OTLP exporter**: uses `opentelemetry-exporter-otlp` (gRPC, cumulative temporality) instead of the deprecated `opentelemetry-operations-java` exporter.
- **Structured logs (`logback.xml`)**: JSON output with `severity`, `time`, W3C `traceparent` / `X-Cloud-Trace-Context` MDC correlation, and `<arguments/>` for `kv(...)` business events.

### GCP setup (APIs & IAM)

Enable both required APIs:

```bash
gcloud services enable monitoring.googleapis.com telemetry.googleapis.com
```

Grant the Cloud Run runtime service account the two roles required by the Telemetry API:

```bash
gcloud projects add-iam-policy-binding PROJECT_ID \
  --member="serviceAccount:cloud-run-ktor-hello@PROJECT_ID.iam.gserviceaccount.com" \
  --role="roles/telemetry.writer"

gcloud projects add-iam-policy-binding PROJECT_ID \
  --member="serviceAccount:cloud-run-ktor-hello@PROJECT_ID.iam.gserviceaccount.com" \
  --role="roles/serviceusage.serviceUsageConsumer"

gcloud run services update cloud-run-ktor-hello \
  --region europe-west1 \
  --service-account cloud-run-ktor-hello@PROJECT_ID.iam.gserviceaccount.com
```

### Environment variables

| Variable | Description |
| --- | --- |
| `PORT` | HTTP listen port (default `8080`, set automatically by Cloud Run) |
| `GOOGLE_CLOUD_PROJECT` | GCP project ID (also sent as `x-goog-user-project` quota header; falls back to metadata server) |
| `REQUEST_FLUSH_INTERVAL_SECONDS` | Minimum interval between metric exports (default `10`, clamped to `5..300`) |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | Optional OTLP endpoint override (default `https://telemetry.googleapis.com`) |
