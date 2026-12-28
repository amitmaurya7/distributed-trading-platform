# Trading events v1

Delivery is **at least once**. Durable facts commit with their outbox rows in the
same PostgreSQL transaction. The broker never participates in that transaction.
This gives no end-to-end exactly-once guarantee. Clients should deduplicate by
eventId and track the highest applied sequence per aggregate before applying effects.

## Sources

| Event | Producer and commit boundary | Sequence | Payload fields |
| --- | --- | --- | --- |
| ORDER_PLACED | Order Service PlacementStore accepts the flushed order in order_placements | 1 | instrumentId, side, quantity, limitPrice |
| ORDER_CANCELLED | Order Service CancellationStore finishes CANCELLING after confirmed release | 2 | cancelledQuantity, committedQuantity |
| TRADE_EXECUTED | Order Service MatchBook sets confirmed_at with recorded trade evidence | 1 | buyOrderId, sellOrderId, instrumentId, quantity, price, totalAmount |
| TRADE_SETTLED | Matching Engine SettlementWorker updates the trade to SETTLED under the V10 FINALIZE proof guard | 2 | same execution fields as TRADE_EXECUTED |

An order cancellation concerns its unmatched quantity. committedQuantity includes
both filled and still unsettled allocations. CANCEL_PENDING_SETTLEMENT can therefore
produce a cancellation before every related trade settles. Finishing those fills
does not repeat the cancellation. TradeWriter alone does not confirm an execution.
HTTP attempts, cash capture, inventory transfer, payout and order fills alone
produce no settlement notification. Account and Portfolio retain their existing
proof responsibilities. No public event ingestion API exists.

## Contract

Kafka values are UTF-8 JSON. IDs are strings, quantities and money are exact
four-place decimal strings and side is BUY or SELL. The timestamp is UTC trigger
time, not broker delivery time. No user profiles, account numbers, placement
keys, reservation credentials, tokens or arbitrary request body fields are copied.

```json
{
  "eventId": "30237fbc-27cf-4d5c-8752-e25a87603a66",
  "eventType": "ORDER_PLACED",
  "schemaVersion": 1,
  "producerService": "order-service",
  "aggregateType": "ORDER",
  "aggregateId": "42",
  "aggregateSequence": 1,
  "occurredAt": "2026-01-01T00:00:00.000000Z",
  "payload": {"instrumentId":"1","side":"BUY","quantity":"3.0000","limitPrice":"10.0000"}
}
```

ORDER events use the decimal order ID as aggregateId and Kafka key on
`dtp.orders.v1`. TRADE events use the execution UUID on `dtp.trades.v1`.
Multiple executions on the same order have independent streams. There is no
cross-execution, cross-order or cross-topic ordering promise. Version breaking
changes require a new topic and schema. Keep mappings and partition counts
stable across all relay instances, including while draining retries.

## Relay configuration

Matching Engine hosts the relay independently of its other workers. Its single
background thread claims up to one batch per poll, one event at a time. Multiple
instances can claim unrelated aggregates. The SQL statement uses SKIP LOCKED,
a fresh lease UUID and the database clock. It excludes every successor with
an unpublished predecessor, even if the earlier row is delayed or quarantined.
The claim commits before send. A bounded wait for acknowledgement happens on
the background thread without holding a JDBC connection. A completion requires
the same live lease. Expired or lost acknowledgements leave recoverable work.
Late sends can still deliver older duplicates after newer messages. Sequence
numbers and event IDs survive retry. Shutdown drains the current send and stops
claiming. A forced exit relies on lease expiry.

| Variable | Default and purpose |
| --- | --- |
| OUTBOX_ENABLED | false. V12 always records events |
| KAFKA_BOOTSTRAP_SERVERS | Required for delivery. Private broker addresses |
| OUTBOX_SECURITY_PROTOCOL | SSL. PLAINTEXT only for isolated development |
| OUTBOX_ORDERS_TOPIC / OUTBOX_TRADES_TOPIC | dtp.orders.v1 / dtp.trades.v1 |
| OUTBOX_POLL_MS | 1000 after each batch, at least 100 |
| OUTBOX_BATCH_SIZE | 20, bounded to 1–100 |
| OUTBOX_TIMEOUT_MS | 10000, bounded to 1000–60000. Max metadata block and delivery timeout each use this value. Request timeout is half |
| OUTBOX_LEASE_MS | 60000, at least three times the timeout |
| OUTBOX_BACKOFF_MS | 1000, bounded to 200–3600000 |
| OUTBOX_MAX_BACKOFF_MS | 300000, bounded between initial and 3600000 |

Provision both internal topics before enabling. Use replication factor 3,
minimum in-sync replicas 2, deletion retention covering the longest expected
consumer outage (for example seven days), and restrict writes to the relay.
Use private TLS with JVM trust and client key material mounted by the runtime.
Use distinct database roles for producers and relay, restrict INSERT and
delivery-column UPDATE grants, and prohibit arbitrary DML by public clients.
The development Compose broker advertises localhost:9092 with one replica.
Kafka uses all acknowledgements, producer idempotence, one in-flight request
per connection and three bounded client retries. The database retries uncertain
outcomes indefinitely with exponential delay randomized between half and full
cap. Startup and business HTTP paths do not require a working broker.

## Rollout and recovery

Apply User Service V12 before enabling any relay. Existing V11 rows stay intact
and generate no replay. An existing order or execution may first emit sequence 2.
An optional historical export requires separate approval, bounded ID ranges,
an audit manifest, stable occurrence IDs and a separate replay destination.
No backfill runs here. Do not undo V12 or truncate the table on rollback.
Disable delivery and monitor the backlog instead. Shared PostgreSQL is required
for trigger atomicity. Monitor storage and plan an audited archive before
unbounded published history becomes costly. No automatic pruning is enabled.

```sql
select status, last_error_code, count(*), min(occurred_at), max(attempts)
from domain_outbox group by status, last_error_code;
select id, event_type, attempts, due_at from domain_outbox
where status='QUARANTINED' or (status='SENDING' and due_at<now());
```

Alert on old pending rows, repeated uncertain sends and quarantine. For
SEND_UNCERTAIN check broker connectivity, ACLs, certificates and database
availability. Restore connectivity and let leases expire. For INVALID_RECORD
verify evidence and schema in a restricted session. Fix the serializer,
validation or broker size configuration first. For a verified recoverable
record an authorized operator can audit the incident and conditionally change
only that UUID from QUARANTINED to PENDING with due_at=now() and cleared error.
Never edit a payload, mark a row published manually or release its successor.
Genuinely corrupt evidence requires an offline, reviewed repair plan.
