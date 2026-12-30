# Public hosting decision — NO-GO

DTP-025 assesses a private, simulated trading lab. No retained hosting environment was accessed. PASS refers only to the stated scope. FAIL indicates a known missing requirement. NOT TESTED requires new evidence. NOT APPLICABLE is limited to disabled features. A green PR permits review, never deployment.

|Area|Status|Evidence and next gate|
|---|---|---|
|Architecture and health|PASS|Isolated Docker registration through wallet cancellation, 1000 simulated available and zero blocked. Recheck all seven applications in their approved mode before release.|
|Authentication|PASS|56 User tests including wrong signature, issuer, expiry, algorithm, duplicate bearer, retired key and blocked/deleted users. Single-key rotation requires reauthentication.|
|Authorization and financial replay|PASS|Account and Order integration suites cover owner checks and idempotency. All four local recovery suites passed, including three-user ownership checks and unauthorized settlement requests. Repeat at the release SHA.|
|Gateway|PASS|Route allowlist, duplicate header, forwarded address, budget, timeout, size and CORS checks in GatewayTest and TrafficLimitsTest. Wire-level framing through a future ingress remains NOT TESTED.|
|Frontend|PASS|20 dashboard tests. Require packaged Playwright checks of ephemeral storage, CSP, host and cache policy for each build.|
|Internal credentials|PASS|Five restricted scopes in rendered manifests. Test retired cash credential with a pending hold in recovery.py. Live multi-party rotation remains NOT TESTED.|
|Database lab|PASS|Fresh PostgreSQL 16 bootstrap under User, 13 Flyway versions. Runtime denied table creation and history writes. No automatic upgrade of old PVCs.|
|Database hosting|FAIL|Shared DML and broad reads remain. Require service-specific grants, restricted migration process, audited backup identity and encrypted storage.|
|Secrets and RBAC|NOT TESTED|Manifest audit checks recipients, no API token mounts and restricted Pods. Obtain real access-review results, encryption and rotation inventory with owner and last successful date.|
|TLS lifecycle|PASS|Offline CA overlap, retirement, SAN, expiry and mismatched key tests. Target chain inventory and live reload remain NOT TESTED. Require all retained leaves over 30 days from expiry or approved renewal.|
|Network isolation|NOT TESTED|No shared cluster. Require enforcing CNI evidence for each policy on the target, including positive controls around the negative probe.|
|Financial queues|NOT TESTED|At cutover require no unexplained pending reservations, cancellations, unconfirmed claims, unsettled trades or clearing differences. Capture counts and oldest ages using integrity.sql and the observability runbook.|
|Kafka and Redis|NOT APPLICABLE|Disabled in the lab. Before activation measure outbox age, consumer lag, DLQ depth, offsets, broker replication, ACLs, Redis fallback and replay on a separate copy.|
|Backup and restore|PASS|Local disposable drill with cached images and revised roles measured 0.811 s dump and 44.628 s through restored User startup. 21 fingerprints matched. Prior [hosted drill](https://github.com/amitmaurya7/distributed-trading-platform/actions/runs/52665767590) included PVC replacement.|
|Disaster recovery|FAIL|No independent authenticated encrypted backup service, PITR, HA or measured site recovery. Require a verified off-volume copy under 24 hours old, last successful restore timestamp and tested recovery objectives.|
|CI and vulnerability freshness|NOT TESTED|For each promotion require successful DTP Quality Gate and GitGuardian on that exact revision, reviewed dependency changes, recorded scan database date and zero unaccepted high/critical findings. Never carry prior CI approval forward.|
|Image provenance|FAIL|Build inventory and config digests do not supply a registry signature or verified attestation. Require isolated builder and admission verification.|
|Observability and alerts|NOT TESTED|Local fault tests use Alertmanager only. Require actual on-call receipt timestamps, redaction sample, trace continuity, error-rate baseline and backlog alerts.|
|Capacity and storage|NOT TESTED|DTP-022 measured mixed p95 above two seconds. Test peak auth, gateway saturation, connection waits, PVC growth and backup exhaustion. Require measured headroom and a tested disk alert.|
|Incident response|NOT TESTED|15 incident cards prepared. Rehearse escalation, containment, key custody, forensic retention and independent reopening approval.|
|Rollout and rollback|NOT TESTED|Local manifest validation and failure policy only. Require previous verified digest set, identical compatible history, quiesced workers and successful target rehearsal. Incompatibility requires forward recovery.|
|Public perimeter|FAIL|No approved domain, HTTPS edge, host and proxy trust policy, public abuse mitigation or independent security assessment.|

## Local verification baseline

Java 21 clean verify ran 456 tests across all seven services with zero failures or skips. JaCoCo measured 96.72% lines and 97.67% branches. Frontend coverage measured 97.93% lines and 93.01% branches. Chromium exercised the dashboard on a separate loopback port because the standard development port was occupied. The expired-session recovery drill restarted the service pair with a retired reservation token, rejected that token and the expired user JWT, and reconciled the existing hold using the original reference. All 21 deployment and release tests and six CI policy tests passed. The release policy rejected absent successful CI evidence and incompatible rollback history. No actual retained target was contacted.

## Evidence to attach at review

Record Git SHA, CI run, UTC timestamps, build inventory, tool and advisory database versions, failed and skipped checks, lab allow/deny outcomes, aggregate operation counts, certificate dates and incident approvers. Never include personal data, payloads or credentials. Treat expired or missing evidence as a stop. See [operations](security-operations.md), [release gates](release-management.md), [performance evidence](performance-results.md) and [incident cards](security-incident-response.md).
