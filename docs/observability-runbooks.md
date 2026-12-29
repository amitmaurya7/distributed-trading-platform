# Local observability runbooks

Start with `./scripts/dev/status.sh`, the Prometheus Targets and Alerts pages and `./scripts/dev/logs.sh <service>`. Confirm the selected mode, sample age and timestamps before taking action. Keep secrets and raw requests out of incident notes. Collect trace IDs and alert windows. Use authorized read-only queries for financial evidence. Never change balances, delete retries, reset offsets blindly or replay a mutation with a new key to clear an alert.

## Service

For ServiceDown, GatewayErrors or SlowRequests, compare the individual target with Docker health. Verify private ports, downstream availability and gateway timeout counters. Separate 429 throttling from 5xx. Inspect p95 with request volume. For HeapPressure compare GC pauses, CPU and container memory limits. Capture filtered diagnostics before restarting. Restore one dependency at a time and verify a safe read through the gateway. Avoid restarting the entire stack during known in-flight work.

## Reservation

For StalledRecovery inspect RESERVING and RELEASING counts and overdue retry deadlines. Compare the original reservation reference with the corresponding wallet or share hold and accepted placement. Check internal service authentication, timeout failures and recovery attempts. Restore connectivity and allow automatic recovery. Do not compensate an accepted placement manually.

For CANCELLING inspect the durable cancellation intent, remaining quantity and accepted-order release evidence. Distinguish committed unsettled slices from the cancellable remainder. A null retry deadline or contradictory receipts requires reconciliation by the owner. After recovery verify the authoritative order and both available and blocked amounts.

## Matching

For StuckClaims confirm full mode and the due time of unconfirmed claims. Check discovery versus recovery failures, Order connectivity and a matching credential shared only by Order and Engine. Compare trade evidence with confirmation for the original execution. Pause new discovery per the matching service guide if inconsistencies persist. Preserve both reservations and escalate exhausted claims.

## Settlement

For StaleSettlement compare pending execution age, paused count and step retries. Follow the trace from the engine to CAPTURE, TRANSFER, PAYOUT or FILL. Inspect settlement_progress and durable receipts for the same execution. Restore the failing service and wait for idempotent replay. Escalate conflicting proofs. Verify SETTLED on both sides before closure.

## Database

For PoolExhaustion or SamplerStale inspect PostgreSQL health, Hikari active versus max, wait events, long transactions, connection errors and disk. Confirm User Service migration readiness. A sampling timeout preserves stale values. Restore capacity and verify the sample timestamp advances before trusting backlog panels. Never reset the volume or edit Flyway history.

## Kafka

For OutboxGrowth or AuditDelivery verify publication and consumer enablement, broker health, topic availability, security protocol, leases, lag and retry patterns. A disabled publisher intentionally accumulates outbox rows. Check delivery acknowledgements separately from inbox records. For DLQ growth inspect redacted reason, partition and offset metadata under access controls. Stop a bad rollout, correct schema or transport problems and use reviewed replay procedures with original event identities. Never include raw payloads in tickets.

## Monitoring outage

Check disk, memory, port collisions and Docker state. From the repository root use the generated project identity to restart only affected monitoring containers. For example:

```sh
docker compose -p "$(cat .dtp-local/project)" -f .dtp-local/compose.json restart prometheus
```

For Prometheus check /-/ready, targets, generated target mode and scrape errors. Validate /etc/dtp/prometheus.yml with promtool inside the container. For Tempo check /ready, receiver availability and WAL space. Allow time for ingester readiness after restart. Dropped spans cannot be reconstructed from business records. Verify a new instrument-read trace and the Grafana datasource URLs. Check Alertmanager readiness and active alerts locally. No external delivery is configured. Financial processing should continue while monitoring is unavailable.
