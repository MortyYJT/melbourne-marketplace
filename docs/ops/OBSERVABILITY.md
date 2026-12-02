# Local tracing and metrics (M5-01)

Micrometer Tracing's OpenTelemetry bridge instruments Boot HTTP observations;
OTLP/HTTP exports to Jaeger. Prometheus scrapes private `/actuator/prometheus`
endpoints. The application health endpoints and public health aggregate retain
their existing paths. Gateway route predicates only forward public `/api/v1/...`
paths, not actuator paths. nginx serves no actuator route. Do not publish service
ports or their metrics on a public interface; these are unauthenticated private
scrape endpoints, not user APIs. No IDs/emails/correlation IDs are metric labels.

## Start the local inspection stack

Requirements are the normal Docker/JDK21 local demo prerequisites. Copy the
tracked `.env.example` to ignored `.env` and choose local Grafana credentials if
not already configured. Existing infrastructure `obs` profile supplies
Prometheus, Grafana and Jaeger; no new server-lite containers are added.

```sh
OBS_ENABLED=true scripts/dev-up.sh
scripts/obs-up.sh
scripts/e2e.sh
```

The first command creates the isolated `marketplace-dev_backend` network and
starts the application stack; `obs-up.sh` attaches Prometheus/Jaeger to that
private network. Traces generated before the collector starts may be dropped;
run the E2E after both commands. `OBS_ENABLED=true` overrides the deployment's
explicit tracing-off flags only in the generated local Compose file. Default
startup without it remains off. The local override uses 100% sampling and HTTP
latency histograms, which cost memory and are intended for experiments only.

- Prometheus: http://localhost:19090/targets — gateway/user/listing/trade should be UP.
- Grafana: http://localhost:3000 — log in with your `.env` credentials; open
  **Marketplace observability** dashboard. Prometheus and Jaeger data sources are provisioned. Set `GRAFANA_PORT=13000`
  when starting obs if port3000 is already in use.
- Jaeger: http://localhost:16686 — choose marketplace-gateway, find a
  `POST /api/v1/listings/.../publish` request and inspect its downstream Listing
  and Trade spans. User login/register requests demonstrate gateway -> user.
  Accept/payment/handover are separate HTTP traces; use structured logs to map correlationId/eventId to traceId
  and use trade history to follow the whole workflow rather than expecting one trace
  to span every independent browser command. Each command's outbox publication
  and resulting inbox consumption continue that command's original trace.

The service name is `spring.application.name`. Structured ECS logs contain
Micrometer traceId/spanId plus the existing correlationId. Gateway restores the
correlationId from Reactor Context for each signal; never keep MDC values on a
shared reactive thread. Listing uses Boot's configured RestClient builder so
outbound HTTP observations inject W3C headers.

## Durable asynchronous context

Trade V4 adds `outbox.trace_context` JSONB. It stores W3C traceparent/tracestate
metadata beside, not inside, the versioned business payload in the original
business transaction. Older rows default to `{}` and start a new publish trace.
The publisher extracts that saved parent, starts a producer span and injects its
context and correlationId into RocketMQ user properties. Listing and expiry
listeners extract them around the transactional inbox call, including commit,
then restore the previous thread scope before reusing a consumer thread.
Retries keep the original outbox metadata; repeated sends may have different
producer span IDs in the same trace. CorrelationId remains distinct from traceId.
Tracing is diagnostic and never determines ACK, idempotency or business outcomes.

## Metrics and semantics

The default Boot binders provide HTTP server latency/counts, Hikari connections,
JVM memory, GC and threads. The dashboard adds:

| Prometheus name | Meaning |
|---|---|
| marketplace_outbox_pending | PENDING + leased SENDING rows, measured at scrape |
| marketplace_outbox_failed | Terminal FAILED rows, measured at scrape |
| marketplace_outbox_oldest_age_seconds | Age of oldest unsent pending/leased row; zero if empty |
| marketplace_outbox_publish_seconds | Per-send latency, outcome sent/failed; retries are separate attempts |
| marketplace_inbox_total | Committed processed/duplicate inbox calls, consumer listing/trade; rolled-back checks don't increment |
| marketplace_expiry_scan_total | Bounded scan candidate outcomes expired/unchanged/not_due/busy/error |

A committed older snapshot is processed even if its projection version guard
makes no change; duplicate means eventId was already recorded. Metrics are not
business audit records. Grafana counters may appear only after their first event.
Gauge scrapes execute aggregate queries; no extra polling thread is
created for backlog metrics. Latency histograms are opt-in locally.

## Production defaults and stopping

Every service defaults to tracing disabled, sampling0 and OTLP export disabled.
Server-lite explicitly fixes all three settings off, retains the existing JVM
flags and 384 MiB application caps (2288 MiB total container caps), and includes no
collector/scraper/dashboard containers. The shared environment post-processor excludes Boot's OTel tracing SDK auto-configuration
when tracing is off (Boot otherwise still creates a span batch processor). No span
processor/exporter is created; Boot's pre-existing OTel log-record batch processor
is unchanged; the shared message helper falls back to no-op tracing.
Micrometer meters and private scrape endpoints add modest bookkeeping, not a new
server-side observability stack. This is not an assertion of zero byte overhead.

```sh
docker compose -p marketplace-observability --env-file .env -f infrastructure/compose.yaml \
  -f infrastructure/compose.obs-local.yaml --profile obs down
scripts/dev-compose.sh down
```

Both commands preserve volumes. Running services directly on the host instead
requires adapting Prometheus targets and OTLP endpoint to the host topology;
the documented configuration targets the Docker local demo, not dev core ports.
