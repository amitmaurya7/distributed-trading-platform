# Local observability

Use the [launcher prerequisites](local-development.md), allow additional CPU and memory for seven instrumented JVMs and four monitoring containers, and allow Maven Central and Docker Hub downloads. Each monitoring container has a 512 MiB memory ceiling. Reserve disk for images and retained data. Use a trusted single-user machine.

```sh
./scripts/dev/start.sh --observability --seed
./scripts/dev/status.sh
./scripts/dev/logs.sh api-gateway
./scripts/dev/stop.sh
./scripts/dev/start.sh --observability --mode full
```

Plain start stays uninstrumented. Stop before changing profiles. Review outstanding work before using the launcher's explicit full-mode resume switch. Demo runs six JVMs, never starts the engine, and has no matching target. Full runs seven. Neither command enables external publication. Only the disposable full telemetry test enables the local broker, outbox and audit consumer together.

| Local interface | Purpose | Host port override |
|---|---|---|
| [Grafana](http://127.0.0.1:3000) | Anonymous viewer, dashboards and Explore | DTP_GRAFANA_PORT |
| [Prometheus](http://127.0.0.1:9090/targets) | Targets, query and rule evaluation | DTP_PROMETHEUS_PORT |
| [Tempo](http://127.0.0.1:3200/ready) | Readiness and trace API | DTP_TEMPO_PORT |
| [Alertmanager](http://127.0.0.1:9093) | Local alert viewer, no notifications | DTP_ALERTMANAGER_PORT |

Export distinct ports from 1024 through 65535 before startup. The internal addresses stay fixed. Docker maps only to IPv4 loopback. Do not forward or publish these unauthenticated ports. Any local user with network access to these interfaces is trusted, including the ability to silence alerts. Grafana initial administrator creation, login form and signup are disabled. The gateway allowlist is unchanged.

## Design and compatibility

Spring Boot versions are 4.0.6 for User, 4.0.7 for Account, Market Data, Order, Matching and Portfolio, and 4.0.11 for Gateway. Existing Actuator health checks remain in place. A checksum-verified OpenTelemetry Java agent 2.23.0 attaches at launch, bridges Micrometer and instruments Reactor Netty, servlet HTTP, JDK HTTP clients, scheduling and Kafka. The isolated extension uses the Boot parent with OpenTelemetry BOM 1.57.0 matching the agent SDK. No tracing library is added to application classpaths. The gateway wrapper builds and tests the extension before attachment.

The launcher shares the Redis network namespace. Agent Prometheus listeners bind to 127.0.0.1 on each application port plus 2000, never published on the host. Prometheus v3.5.0 reads the generated target file every startup and scrapes every 10 seconds with a four-second timeout. Prometheus up measures reachability of the exporter. Check application health with status.sh as well. Grafana 12.3.1 uses the Prometheus and Tempo 2.9.0 datasources. Agents send directly to Tempo via loopback OTLP HTTP on 4318. There is no intermediate collector. Alertmanager v0.28.1 receives local alerts only. No monitoring container mounts the Docker socket or needs Linux capabilities.

The private .dtp-local directory keeps monitoring data across ordinary stops. Prometheus retains 24 hours or 512 MB of blocks, whichever limit comes first, plus head and WAL. Tempo compacts with 24-hour retention, 256 KiB/s ingestion budget, 512 KiB burst and 1 MiB trace limit. Alertmanager retains 24 hours. Retention is asynchronous and does not guarantee a hard disk quota. Grafana settings persist. Check free space before long runs. Logs rotate under the existing launcher limits. No automatic volume reset or historical migration is involved.

## Find a request

Register, log in and fund an account. Place a BUY LIMIT and cancel it in demo mode. Run `./scripts/dev/logs.sh api-gateway`, copy the trace ID next to the operation, then choose Explore → Tempo → Trace ID in Grafana. Alternatively GET `/api/traces/<trace-id>` on Tempo. Use order-service logs for matching and settlement traces in full mode.

The edge discards browser trace ancestry and baggage. A fresh server span parents the gateway HTTP call and downstream servlet calls. Private clients inject W3C trace context only. Order placement can include User, Market Data, Account and Portfolio. A worker poll starts an independent trace for discovery or settlement. The outbox publisher starts fresh at delivery and Kafka instrumentation propagates context in record headers. Processing may create a new root on replay or absent headers. Exported links and events are deliberately removed. There is no claim of continuous ancestry through durable queues or restarts.

- A trace ID groups spans. Span IDs identify timed work within it.
- X-Request-ID is the gateway request correlation header. It may originate with a caller and is not copied into telemetry.
- Order IDs identify durable orders. Event IDs identify durable notifications and inbox deduplication.
- An idempotency key identifies one authorized mutation attempt. Never substitute a diagnostic ID for it.

The agent extension replaces resource metadata with service name, limits metric dimensions and cardinality, assigns fixed span names, and removes span attributes, exception text, events and links before export. JSON request diagnostics contain service, operation, time, severity, environment, trace and span IDs and span status. Runtime warnings use a separate restricted JSON pattern. Raw bodies, tokens and caller strings are omitted. Keep wire logging disabled. The launcher prints only allowlisted diagnostics. Operational logs and counters are lossy and separate from durable trading audit records.

## Dashboards and interpretation

- **Platform overview** shows target availability, uptime, request and error rates, p50/p95/p99 latency, heap, CPU, GC, Hikari utilization and sample age.
- **Trading operations** shows order POST responses, reservation results, recovery failures, claims, settlements and paused work. Inspect filled quantities and receipts separately. A replay may count as another HTTP request.
- **Kafka and asynchronous processing** shows pending outbox work, publication outcomes, retries, lag, deduplication and DLQ outcomes. No data is expected for inactive clients. Outbox rows still accumulate with publication off.
- **Gateway reliability** groups results by the existing fixed destination groups. Client errors include upstream 4xx. Rate limiting and forwarding failures have separate counters.

Micrometer dotted names become underscore-separated Prometheus series. dtp_workflow_* comes from one Order Service SELECT every 30 seconds on a dedicated thread with a two-second statement timeout. Each work set is capped at 10,000 rows. A count at the cap is a lower bound. Database scans can still be expensive on large tables. Unsettled means a real execution with PENDING settlement status, including before the first worker lease. A null retry time counts as paused only on a pending execution with an existing settlement. Missing samples retain the prior values and raise a freshness alert. There are no queries on scrape, row locks or financial updates. Worker counters measure attempts, responses and retries, not unique ledger entries.

Agent startup, histograms and full local sampling cost CPU, heap and startup time. The batch processor queues 1,024 spans, batches up to 128 and uses a 1.5-second exporter timeout. Slow or unavailable telemetry may lose spans. It never authorizes an operation or participates in its commit. The local profile requires valid agent files and free ports before launch. Monitoring container readiness failures are reported separately from core readiness. A failed core service still triggers cleanup. See [runbooks](observability-runbooks.md) and [engineering targets](observability-slos.md).

## Verification

With the stack stopped, run the following from the root. The smoke test uses isolated tmpfs PostgreSQL, real clients, a seller inventory fixture only for the disposable full scenario, and no external messaging.

```sh
python3 -B -m unittest discover -s scripts/dev
python3 -B scripts/dev/smoke.py --observability
```

The smoke verifies targets, dashboards and panel queries, alerts via promtool, redaction, cross-service traces, trading during outages, restart, Kafka headers and consumer progress. Existing packaged recovery tests remain authoritative for crash behavior. Dashboard rates need at least two scrapes. An idle counter may not exist until its first event.
