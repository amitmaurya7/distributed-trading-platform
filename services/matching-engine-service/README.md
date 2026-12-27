# Simulated full-quantity execution

Apply User Service Flyway V7 through V9 after V1–V6. Update all Order readers and workers before
enabling Matching Engine on port 8085. Older readers cannot decode the new order statuses.
Matching Engine uses the existing DB_URL, DB_USERNAME and DB_PASSWORD settings and validates
the schema. It exposes GET /actuator/health only. Matching defaults to disabled. Review all historical PENDING orders before enabling.
Set MATCHING_ENABLED=true on Order first, then on Matching Engine. To stop new claims,
disable matching on Order first. Existing claims can still recover while the worker runs.
Disabling the worker stops polling entirely. Outstanding claims and holds remain durable.

Provision the same independent random 32-byte secret as 64 lowercase hex characters in
MATCHING_TOKEN on Order and Matching Engine only. Rotate together. Keep ingress private.
Order denies matching requests without configuration. An enabled worker fails startup without its credential.
Use ORDER_SERVICE_BASE_URL (default http://localhost:8084). Non-loopback origins require
HTTPS. Redirects are disabled. Set MATCHING_DELAY_MS to tune the default 1000 ms delay (minimum 100 ms).
MATCHING_BATCH_SIZE defaults to 10, clamped to 1–100 per phase. Configure positive
MATCHING_CONNECT_TIMEOUT and MATCHING_READ_TIMEOUT durations (defaults 1s and 3s).

## Contracts

Order Service on 8084 verifies the user's bearer token through User Service.
GET /api/v1/trades/me?page=0&size=20 returns confirmed executions newest first.
Pages start at zero, with a maximum page of 10000 and size of 100.
GET /api/v1/trades/{id} returns 404 for missing or foreign trades.
Invalid pagination returns 400. Missing or invalid authentication returns 401.
Both participants see their own order and side only. Example buyer receipt

```json
{"id":1,"orderId":2,"side":"BUY","instrumentId":1,"quantity":4,"price":90,"totalAmount":360,"executedAt":"2026-01-01T12:00:00","status":"MATCHED_PENDING_SETTLEMENT","settlementStatus":"PENDING"}
```

Run PostgreSQL sessions in UTC for the existing timestamp columns.
The following Order routes under /internal/v1/matching require the matching bearer credential.
No request body or caller-specified economic terms are accepted as execution instructions.

| Method | Path | Result |
| --- | --- | --- |
| GET | /next | Best compatible buy and sell IDs or 204 |
| POST | /pairs/{buy}/{sell} | Atomically claim or replay the same execution. Stale pairs return 409 |
| GET | /claims/{id} | Execution UUID, buy, sell, instrumentId, quantity and price, or 404 |
| POST | /recover | Lease a due claim for redelivery or 204 |
| POST | /claims/{id}/confirm | Verify persisted trade evidence and finalize both orders. Missing proof returns 409 |

## Execution and recovery

1. Order filters accepted, unfilled PENDING LIMITs on the same active stock with distinct
   owners and accounts. It checks immutable placement terms and exact HELD cash/share identities
   through V7 read views. Only equal quantities and crossing prices qualify. Rank compatible
   pairs by BUY price descending, creation time and ID ascending, then SELL price ascending,
   creation time and ID ascending. The earlier (created_at,id) supplies the limit price.
   A seller-first price producing a sub-scale total is skipped. The BUY hold bounds the total.
2. Order locks both rows by ascending ID and repeats selection with supporting rows locked.
   Cancellation competes for the same order locks. The winner commits either CANCELLING or
   MATCHING. A claim stores both reservation references and an immutable execution UUID.
   The claim doubles as a durable delivery queue. No local transaction spans HTTP.
3. Matching writes only trades. Java BigDecimal rejects rounding or overflow. The composite
   foreign key binds the execution terms to the claim. Unique indexes prevent repeated
   execution of either side. Existing historical trades keep a null execution ID.
4. Order checks the committed execution_evidence view and atomically marks both orders
   MATCHED_PENDING_SETTLEMENT. The order version advances at both transitions. filledQuantity
   remains zero. Neither service moves cash or shares. DTP-012 must consume the original
   holds once, transfer the executed amount and shares, and return the unused BUY hold.
   For 4 shares bid at 100 and sold at a resting 90, release 40 of the 400 hold to the buyer.

Each poll uses separate retry and discovery batches. An empty result or failure ends that phase. A lost claim response,
worker crash or lost trade acknowledgement leaves a recoverable claim. Order leases due
claims with SKIP LOCKED. After the initial ten-second deadline, at most eight recovery
deliveries use delays of 10, 20, 40, 80, 160, 320, 600 and 600 seconds. After the last
deadline an unconfirmed claim stays paused. Review the execution, both placements and
the original holds. After repair operators can reset attempts and retry_at on that
unconfirmed claim in a controlled transaction. Preserve the same UUID and economic terms. Redelivery repeats the same insertion and confirmation.
A lost confirmation response after commit needs no further work. Never reset claimed orders
to PENDING on timeout. Investigate persistently overdue claims and repeated worker warnings
against placements, trade evidence and both HELD references. Stop workers before maintenance.
Retain V7–V9 and reconcile outstanding claims before rolling back any reader.

This version depends on one PostgreSQL schema for read views, row locks and integrity checks.
Use dedicated roles with access to the required contracts and no cross-service business writes.
Benchmark the compatible-pair join and monitor queue age before high-volume use. Partial fills,
settlement and transfer of assets are outside this workflow.

## Verification

Use Java 21 and run Maven clean verify in each of the six service directories. Tests use
disposable PostgreSQL 16 containers. From services run both packaged-service checks

```sh
python3 -B order-service/src/test/recovery.py
python3 -B order-service/src/test/matching_recovery.py
```

The second test also races two worker processes and attempts stale compensation.
It interrupts the worker after the claim and again after trade persistence,
drops the confirmation acknowledgement, and checks ownership, replay and untouched holds.


## Reservation and replay safeguards

V8 binds every claim to two HELD reservations via composite foreign keys. Verify existing
claims before rollout. A missing or released hold blocks the upgrade and requires reconciliation.
The unvalidated NOT NULL check applies to new and updated trades while retaining legacy rows.
During settlement DTP-012 must replace the hold requirement with durable settlement evidence
in a coordinated migration before attempting to consume either reservation.

Duplicate submissions may hit any unique index. A skipped insert only succeeds when a fresh
read matches the execution identity, both orders, instrument, quantity, price and total.
Order rechecks both placements, holds and the resting price before confirmation. A conflict
keeps both orders claimed for reconciliation. Never manually release one side.

Priority is deterministic among compatible pairs in the selection snapshot. Unequal lots can
wait indefinitely, even if aggregate liquidity is sufficient. The worker skips incompatible
pairs and globally ranks bids, so busy books can also delay other instruments.


V9 protects matched placement snapshots, execution terms and trades against rewrites.
The settlement_terms view exposes confirmed execution evidence for restricted database
roles. Legacy executions keep unknown settlement status. DTP-012 must also evolve the
pending-only trade constraint and immutability trigger in its settlement migration.

Collect Order's matching_health log every minute. Alert on rising pending age, overdue
trade or confirmation counts, increasing database deadlocks and any reconciliation_paused
or inconsistent_execution_or_reservation events. Correlate matching_failed by phase
and exception type. Monitor unsettled count until DTP-012. No matching credential or
reservation UUID is needed for log correlation. Keep actuator restricted to health.
