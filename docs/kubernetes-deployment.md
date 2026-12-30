# Kubernetes foundation

This is a disposable simulation. No ingress, public DNS, production certificates, image publishing, autoscaling or managed infrastructure is configured. Use the [launcher](local-development.md) for persistent development and the [image guide](containerization.md) for builds. Never apply the local overlay to a shared cluster.

## Isolated smoke

Use a dedicated Linux amd64 runner with working Docker cgroups, at least four CPUs and 8 GiB free memory, ports 18080 and ephemeral loopback ports free, Java 21 and the frontend's pinned Node and npm. First build the eight images and install the pinned tools as in the image guide.

```sh
kubectl kustomize infrastructure/k8s/base
kubectl kustomize infrastructure/k8s/local
python3 -B scripts/deploy/validate.py
(cd frontend && npm ci && npx --no-install playwright install --with-deps chromium)
python3 -Bu scripts/deploy/smoke.py kind
```

Raw Kustomize output deliberately uses unbuilt tags. The smoke script renders with the current Git SHA and loads local images into a random single-node Kind 0.30.0 cluster running Kubernetes 1.34.0. It creates its own kubeconfig and namespace, applies restricted Pod Security, provisions temporary secrets, starts PostgreSQL and User Service, seeds simulated instruments, starts the dependent APIs and finally the gateway and web frontend. The test uses a loopback-only port-forward at http://127.0.0.1:18080, exercises the API and browser, restarts Order Service, checks durable balances, then deletes only its own cluster. No existing context or personal trading data is needed. If interrupted, inspect the printed random name with kind get clusters before removing only that disposable cluster. Kind needs a privileged Docker node to host Kubernetes. Application Pods have no such permissions.

## Configuration and trust

The base in infrastructure/k8s/base contains ClusterIP services, per-workload deployments, common hardening, migration wait and web patches, runtime and database ConfigMaps and network policies. See apps.yaml for the precise environment mapping. Local adds a single non-root PostgreSQL 16 Deployment and overrides only its JDBC transport. One shared schema holds cross-service constraints and immutable execution evidence. Splitting it requires a separate data migration and transaction design.

Provision the following Secrets externally. The test generates random values in a private temporary directory and sends them on stdin. Do not log them, mount a CA signing key into Pods or commit rendered Secrets.

| Secret | Keys and permitted readers |
|---|---|
| db-login | DB_USERNAME and DB_PASSWORD for schema clients and the disposable DB. Separate migration and restricted application roles before production |
| jwt | JWT_SECRET_BASE64 for User only |
| cash | ORDER_RESERVATION_TOKEN for Order and Account |
| shares | ORDER_SHARE_TOKEN for Order and Portfolio |
| eligibility | PORTFOLIO_ACCOUNT_TOKEN for Portfolio and Account |
| matching | MATCHING_TOKEN for Matching and Order |
| settlement | SETTLEMENT_TOKEN for Matching, Account, Portfolio and Order |
| service-trust | ca.crt and ca.jks with public trust anchors only |
| each Java service name suffixed with -tls | tls.crt and PKCS#8 tls.key for that server only |

Each Java server presents a distinct PEM certificate. The test CA signs short service DNS and namespace-qualified service SANs. HTTPS clients use fixed service origins, JVM trust and normal hostname checks. Nginx validates api-gateway using the CA and SNI. No new HTTP exemptions, redirect following or TLS verification overrides are needed. This is server TLS with existing application credentials, not mTLS. The shared browser entry is loopback HTTP only. The local DB transport is explicitly plaintext on a disposable cluster. The base expects verify-full PostgreSQL TLS and a separately operated postgres Service with a matching certificate. Adapt the default-deny database policy to the approved target before use. Production would need HTTPS ingress, authentication and rate-limit review, encrypted storage, dedicated roles, automated certificate and credential rotation with overlapping trust, encrypted Secrets and access controls.

NetworkPolicy denies ingress and egress by default and permits DNS to kube-system kube-dns, web to gateway, gateway to the five API origins and only the named service graph and database ports. Service names are not proof of identity. Port-forwarding uses the Kubernetes API and requires separate RBAC protection. The test probes a forbidden User-to-Gateway path. Stock Kind networking can accept policies without enforcing them. An OPEN result is a gap, even when functionality passes. Require a policy-enforcing CNI and repeat allow and deny tests before any shared use. Adapt DNS selectors for other cluster DNS topologies.

## Startup and recovery

Only User owns Flyway. The other database clients use Hibernate validation and an init container that invokes curl from the pinned application image against User health with the correct CA. Its only mount is trust material. Wait for the new User revision before upgrading dependents. A ready old User revision cannot prove that a new schema is installed. Recreate and one replica trade temporary downtime for avoiding overlapping unverified workers. TCP startup allows five minutes. TCP liveness checks the listener without tying restarts to downstream storage. HTTPS readiness uses the supported aggregate Actuator health endpoint with details hidden. User's unused Redis indicator is disabled in this cache-off deployment. Kubelet HTTPS probes do not authenticate the peer. The init gate and application clients do. Nginx readiness checks /healthz. Confirm real API functionality independently. A ready gateway does not imply healthy workers.

Java requests 200m CPU and 384 MiB, limits two CPUs and 768 MiB with a 384 MiB heap ceiling. Hikari maximum is six per database client. Web requests 25m and 32 MiB with 250m and 96 MiB limits. PostgreSQL requests 150m and 192 MiB with one CPU and 512 MiB limits. The 256 MiB memory-backed PGDATA counts against memory and disappears on Pod replacement. Never use this for persistence. Application scratch is bounded to 64 MiB. The 45-second grace period covers Spring's 20-second shutdown phase and drain time. These are starting values, not DTP-022 capacity guarantees.

Keep Matching at zero replicas. MATCHING_ENABLED, MATCHING_PARTIAL_ENABLED, SETTLEMENT_ENABLED, OUTBOX_ENABLED and AUDIT_ENABLED stay false where applicable. Order placement and cancellation recovery are live and must remain single-replica until tested under scaling. Treat Matching, settlement, outbox and audit as singletons too. Claim fencing, receipt replay and inbox deduplication do not prove safe arbitrary scale.

For a separately approved full simulation, confirm Flyway history, service credentials and dependency readiness. Review open orders, unconfirmed match_claims, pending trades, partial fills, holds and outbox backlog with the reconciliation owner. Enable Order matching support first, then start the one matching and settlement worker only after review. No activation overlay is provided. Never release funds on shutdown. To roll back, drain the entry, quiesce discovery and writers, inspect pending receipts and retry identities, verify schema compatibility with the prior image digests and restore compatible revisions in dependency order. Preserve the database, claims, offsets and receipts. Use a forward migration when rollback is incompatible.

Kafka and Redis are optional and absent here. Before enabling Kafka provision protected brokers and topics externally, set KAFKA_BOOTSTRAP_SERVERS, OUTBOX_SECURITY_PROTOCOL and AUDIT_SECURITY_PROTOCOL using supported TLS settings, supply appropriate trust and broker ACLs, and add narrowly scoped egress. For Market Data use MARKET_CACHE_ENABLED, REDIS_HOST, REDIS_PORT and REDIS_TLS only after verifying endpoint trust and fallback. Do not reuse developer volumes. Plan PostgreSQL backup and restore drills, durable broker storage and Redis lifecycle separately.

## Diagnostics and observability

Against the isolated test context use kubectl get pods, describe pod and logs with -n dtp-lab. Inspect readiness, Flyway errors and TLS trust without dumping environment, Secret contents, request bodies or balances. The full [DTP-021 stack](observability.md) remains a separate launcher option. Telemetry is not installed in these Pods. For a future overlay stage the checksum-pinned agent and Policy extension on read-only mounts, preserve the privacy settings in scripts/dev/monitoring.py and append the agent to JAVA_TOOL_OPTIONS without replacing JVM trust. Set OTEL_SERVICE_NAME per deployment, OTEL_EXPORTER_PROMETHEUS_HOST to the Pod IP and the same dedicated metrics ports as the launcher. Allow only the monitoring namespace's Prometheus Pods to scrape those Pod IPs. Replace OTEL_EXPORTER_OTLP_ENDPOINT loopback with the approved TLS Tempo receiver, allow only that egress and mount its CA. Reuse tracecontext propagation, bounded queues, sanitized console pattern, Grafana dashboards and alerts. Collect stdout through a restricted log pipeline. Test redaction, worker freshness and telemetry outages again. Omit disabled engine targets and watch the age of pending settlements and claims, not just Pod availability.

## Separate persistent lab

See [persistent infrastructure](persistent-infrastructure.md), [backup and restore](backup-restore.md) and [release management](release-management.md). The local overlay stays disposable. Never use its cleanup procedure on retained storage.

## Security gate

See [security operations](security-operations.md) for operator separation and credential changes. The manifest audit checks rendered objects without querying Secret values. The Kind drill checks the same Account Pod IP from Order, then User, then Order again. A certificate or DNS error is inconclusive. Preserve the network result with the cluster version and verify CNI enforcement again before any shared use. Follow the [persistent role contract](persistent-infrastructure.md) before starting a persistent namespace.
