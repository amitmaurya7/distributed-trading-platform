# Trading audit consumer

Matching Engine already hosts the Kafka relay and owns execution evidence.
Its optional audit worker is an independent subscriber to the [v1 contract](events.md).
It works with any combination of relay, matching and settlement switches. No new
service, public endpoint, write to the financial model or event backfill is required.

## Storage and guarantees

User Service applies V13 after V12. Existing outbox rows are untouched. On first
subscription Kafka starts at the earliest retained record for a new group.
A valid event inserts its first source coordinates into audit_inbox and the
allowlisted v1 envelope into trading_event_audit in one local transaction.
Only after commit may the poll thread commit that partition's next offset.
A concurrent unique-key loser reads the committed projection at READ COMMITTED.
The entire validated envelope is compared by PostgreSQL JSONB equality. This
ignores object field order, whitespace and equivalent JSON escapes. Exact
four-place decimal strings, normalized UUIDs, six-place UTC timestamps, integer
version and sequence, and all other fields must match. Duplicate JSON field
names and trailing input are rejected. The Kafka offset is provenance, not identity.

The result is effectively-once database effects per (group, eventId) under
at-least-once Kafka delivery. A new group creates a new independent audit history.
Keep the group stable. Do not prune the inbox while replay is possible.
Rows are immutable. Sequence 2 can be the first observed event. A late sequence
1 adds history without replacing a newer state. Distinct execution UUIDs can
reference the same order. There is no total ordering across aggregates.

Example internal investigation with read-only database access

```sql
select event_type, aggregate_sequence, occurred_at, processed_at, source_topic,
       source_partition, source_offset, event_id, envelope->'payload' as facts
from trading_event_audit join audit_inbox using (consumer_name,event_id)
where consumer_name='dtp.trading-audit.v1' and aggregate_type='ORDER'
  and aggregate_id='42'
order by aggregate_sequence, occurred_at, event_id;
```

## Deployment and safety

Apply V13 before enabling the consumer. Precreate the four distinct topics,
keep source retention longer than outage detection plus replay time, and
restrict group access, source reads and DLQ writes to trusted internal principals.
Use TLS with externally mounted JVM key and trust stores. Only use PLAINTEXT
on isolated development networks. No raw Kafka key, payload, source headers,
exception text or client credentials are copied into DLQ messages. Enforce
broker record limits too. The consumer rejects envelopes over 16 KiB. Restrict
audit table access to authorized operators. For stronger isolation run the same
binary with only the audit worker enabled and an insert/select-only audit
role plus schema validation access. In a shared JVM the existing connection
pool and service permissions remain shared.

| Environment | Default |
| --- | --- |
| AUDIT_ENABLED | false |
| KAFKA_BOOTSTRAP_SERVERS | required when enabled |
| AUDIT_SECURITY_PROTOCOL | SSL |
| AUDIT_GROUP | dtp.trading-audit.v1 |
| AUDIT_ORDERS_TOPIC / AUDIT_TRADES_TOPIC | dtp.orders.v1 / dtp.trades.v1 |
| AUDIT_ORDERS_DLQ / AUDIT_TRADES_DLQ | dtp.orders.dlq.v1 / dtp.trades.dlq.v1 |
| AUDIT_CONCURRENCY | 1, bounded 1–8 independent clients per instance |
| AUDIT_POLL_MS | 250, bounded 50–1000 |
| AUDIT_MAX_POLL_RECORDS | 1, bounded 1–5 |
| AUDIT_MAX_POLL_INTERVAL_MS | 300000, at least 60000 per batch record |
| AUDIT_ATTEMPTS | 4 including first delivery, bounded 1–10 |
| AUDIT_BACKOFF_MS / AUDIT_MAX_BACKOFF_MS | 500 / 30000 |
| AUDIT_SHUTDOWN_MS | 15000 before interrupting remaining workers |

Use short JDBC pool acquisition, connect and socket timeouts within the poll
budget. The transaction timeout is five seconds. Each worker polls on one
thread. A failed database operation seeks to the failed offset, pauses just
that partition, stops processing its current batch and polls the others.
Delays increase exponentially with jitter from half to full cap. The source
record stays durable in Kafka. The retry count is local to an assignment and
can restart after a crash or rebalance. Revocation discards volatile timers.
A commit failure closes the session and rejoins from durable offsets. A
stale member can finish a DB transaction but cannot duplicate the effect.
During shutdown a worker finishes its current poll if possible. Uncommitted
records can replay after forced termination.

## Dead letters and controlled replay

INVALID and CONFLICT go straight to the appropriate DLQ. EXHAUSTED means the
configured database retry budget was reached. DLQ values contain failureId,
sourceTopic, sourcePartition, sourceOffset, eventId when safely decoded,
keySha256, valueSha256, category, failedAt and attempts. A null digest denotes
null input. The deterministic DLQ key is group/topic/partition/offset.
This assumes stable topics in one cluster without deletion and recreation.
Kafka producer idempotence and all-replica acknowledgement are enabled.
A missing acknowledgement keeps the source offset uncommitted and delays
redelivery. A crash or rebalance after acknowledgement can produce duplicate
DLQ entries. Group by failureId. Later records can advance after confirmed
handoff, so a replay can arrive out of sequence.

1. Use an authorized, isolated Kafka client to inspect the DLQ metadata without
   joining the audit group. Record the failure ID and reason in an incident.
2. For CONFLICT, freeze replay and reconcile the producer's immutable event
   with the recorded projection. Never overwrite a fact. For INVALID, fix the
   contract or parser first. Do not automatically cycle invalid data.
3. For EXHAUSTED, restore database availability and check whether the event
   already committed. Resolve any uncertainty before requesting a replay.
4. With explicit approval, assign a separate read-only client directly to
   the source partition, seek to sourceOffset and fetch exactly that record.
   Compare both byte digests, coordinates and ID. If expired, require an
   authorized archive with matching bytes or escalate. Never synthesize a
   replacement from DLQ metadata.
5. Republish the identical key and value once to the original topic through
   an authorized producer with all acknowledgements. Preserve the event ID.
   Record the resulting offset. Verify one inbox/projection pair by group and
   event_id, compare facts, and monitor for a new rejection. Do not reset the
   group, truncate tables or alter original evidence.

Monitor Micrometer audit.records by bounded outcome (received, PROCESSED,
DUPLICATE, CONFLICT, invalid, database_failure, retry, exhausted, dlq_success,
dlq_failure, rejoin, assigned, revoked) and audit.duration. audit.lag estimates
fetch lag per worker, with unknown positions counted as zero. Check committed
group lag independently with Kafka administration tools. Alert on conflicts,
DLQ failures, sustained lag, repeat rebalances and storage growth. The existing
health-only HTTP exposure stays unchanged.
