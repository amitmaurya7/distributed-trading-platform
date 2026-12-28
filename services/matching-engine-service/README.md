# Simulated LIMIT executions

Apply User Service Flyway V7 through V11 after V1–V6. Update all Order readers and workers before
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

1. Order filters accepted LIMITs with executable quantity on the same active stock with distinct
   owners and accounts. It checks immutable placement terms and exact HELD cash/share identities
   through V11 read views. Crossing prices are required. Unequal sizes require MATCHING_PARTIAL_ENABLED=true on Order. Rank compatible
   pairs by BUY price descending, creation time and ID ascending, then SELL price ascending,
   creation time and ID ascending. The earlier (created_at,id) supplies the limit price.
   A seller-first price producing a sub-scale total is skipped. The BUY hold bounds the total.
2. Order locks both rows by ascending ID and repeats selection with supporting rows locked.
   Cancellation competes for the same order locks. The winner commits either CANCELLING or
   MATCHING. A claim stores both reservation references and an immutable execution UUID.
   The claim doubles as a durable delivery queue. No local transaction spans HTTP.
3. Matching writes only trades. Java BigDecimal rejects rounding or overflow. The composite
   foreign key binds the execution terms to the claim. The original UUID and the pair of order IDs are unique per execution. Existing historical trades keep a null execution ID.
4. Order checks the committed execution_evidence view and atomically moves open orders to
   MATCHED_PENDING_SETTLEMENT. The order version advances at both transitions. filledQuantity
   stays unchanged. The separate settlement worker consumes each allocation once, transfers
   that execution's value and shares, and returns the improvement on that slice.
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
Retain V7–V11 and reconcile outstanding claims before rolling back any reader.

This version depends on one PostgreSQL schema for read views, row locks and integrity checks.
Use dedicated roles with access to the required contracts and no cross-service business writes.
Benchmark the compatible-pair join and monitor queue age before high-volume use. Settlement runs separately.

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
V10 evolves the hold requirement to include proven consumption. See the protocol below.

Duplicate submissions may hit any unique index. A skipped insert only succeeds when a fresh
read matches the execution identity, both orders, instrument, quantity, price and total.
Order rechecks both placements, holds and the resting price before confirmation. A conflict
keeps both orders claimed for reconciliation. Never manually release one side.

Priority is deterministic among compatible pairs in the selection snapshot. With partial matching disabled, unequal lots can
wait indefinitely, even if aggregate liquidity is sufficient. The worker skips incompatible
pairs and globally ranks bids, so busy books can also delay other instruments.


V9 protects matched placement snapshots, execution terms and trades against rewrites.
The settlement_terms view exposes confirmed execution evidence for restricted database
roles. Legacy executions keep unknown settlement status. V10 narrows the
pending-only trade constraint and immutability trigger in its settlement migration.

Collect Order's matching_health log every minute. Alert on rising pending age, overdue
trade or confirmation counts, increasing database deadlocks and any reconciliation_paused
or inconsistent_execution_or_reservation events. Correlate matching_failed by phase
and exception type. Monitor unsettled count and clearing age. No matching credential or
reservation UUID is needed for log correlation. Keep actuator restricted to health.

## Settlement

All cash and shares are simulated. Matching already owns the trade and can rediscover a
confirmed match even if it crashed before scheduling work. Order remains responsible for
both order transitions. Account and Portfolio alone mutate their respective balances.
This is a recoverable sequence of local commits. Users can observe intermediate effects.

1. Apply User Service V11 before starting any updated reader. Review older confirmed
   executions, original blocks and existing holds before enabling settlement.
2. Configure DB_URL, DB_USERNAME and DB_PASSWORD privately per service. Provide one new
   high-entropy SETTLEMENT_TOKEN (32 random bytes encoded as 64 lowercase hex) to Account,
   Portfolio, Order and Matching Engine. Rotate them together. Enforce uniqueness across
   the secret store including JWT signing material, wallet, share, eligibility and matching
   credentials. Each process can compare only the credentials it receives.
3. Start User, Account, Market Data, Portfolio and Order using their existing local settings.
   Keep internal routes private. Configure ACCOUNT_SERVICE_BASE_URL, PORTFOLIO_SERVICE_BASE_URL
   and ORDER_SERVICE_BASE_URL on Matching Engine. Defaults are localhost ports 8082, 8086,
   8084. Use HTTPS beyond loopback. Redirects refused, connect timeout 1s, read timeout 3s.
4. Start Matching Engine with SETTLEMENT_ENABLED=true only after review. It defaults off
   independently of MATCHING_ENABLED. To disable internal writes too, remove the settlement
   credential from each receiver. Internal calls are bodyless POST requests to
   /internal/v1/settlements/{executionId}/{step} with the dedicated bearer. Every success
   returns the original UUID. The receipt keyed by that UUID proves the step in PostgreSQL.
   No public endpoint accepts a settlement command.
5. From services, package each module with Java 21 and sh mvnw clean verify in its directory.
   Run python3 -B order-service/src/test/settlement_recovery.py with Docker and postgres:16.
   The script injects temporary secrets, binds loopback and removes its disposable database.

The worker inserts up to ten confirmed pending intents per poll. It leases up to ten
steps via SKIP LOCKED with 5–320 second exponential backoff. Each lease commits before
HTTP. Each receiver locks the intent then rereads settlement_progress, validates frozen
terms and applies its own change plus immutable receipt in one transaction. Duplicate
delivery returns the same proof. A successful HTTP response only accelerates the next
poll. The receipts, original ledger and both reservations determine actual progress.

| Next step | Committed proof | Remaining exposure |
|---|---|---|
| CAPTURE | Confirmed execution and intent | Both original holds |
| TRANSFER | cash_captures and gross debit | Seller due plus buyer due equals gross capture |
| PAYOUT | inventory_transfers and consumed shares | Same payables, shares already delivered |
| FILL | cash_payouts, seller credit and any positive refund | Zero clearing, both orders awaiting update |
| FINALIZE | order_fills and two cumulative quantity increments | Pending trade only |
| DONE | SETTLED and settled_at | No more writes |

Account locks the reservation then both wallets in ID order. It allocates incoming headroom
and converts 400 blocked to 360 seller due plus 40 buyer due. After Portfolio transfers
four shares, Account credits both recipients atomically. See [cash](../account-service/README.md),
[inventory](../portfolio-service/README.md) and [orders](../order-service/README.md).

### Failure matrix and reconciliation

| Failure | Recovery |
|---|---|
| A–C, L, P. No intent, coordinator or database offline | Rediscover confirmed trades, resume expired leases after availability returns |
| D–I. Outage or acknowledgement lost | Read next_step. Both cash disbursements commit together. Check settlement_clearing before any intervention |
| J–K. Last commit uncertain | An execution-specific fill receipt permits guarded finalization. DONE preserves timestamp |
| M–O. Competing workers, manual retries, rollback | Serialize by intent UUID. Rollback leaves previous proof intact |
| Q–R. Inconsistent terms, proof or response | Reject and pause. Never issue cancellation compensation |
| S–T. Late release or completed replay | FK backing and terminal consumption fence release. Reuse original receipts |

Alert on settlement_reconciliation_required, repeated settlement_retry, growing pending age,
and old outstanding payables. For an incident inspect the following with restricted read access.

```sql
select s.execution_id, s.started_at, s.retry_at, s.attempts, t.settlement_status,
       p.next_step, c.seller_due, c.buyer_due
from settlements s join trades t using(execution_id)
left join settlement_progress p using(execution_id)
left join settlement_clearing c using(execution_id)
where t.settlement_status='PENDING' order by s.started_at;
```

A null retry_at on a pending execution means paused. A missing next_step means conflicting
evidence. Compare the frozen references and ledger, inventory and fill receipts with the
respective service owners. After resolving the cause and independently approving the repair,
reschedule only that pending UUID by restoring retry_at to now and attempts to zero.
Never edit receipts or generate another identity. Keep the full audit trail.

Shared PostgreSQL and proof views are a temporary compromise. Restrict runtime roles to
their own writes and necessary reads. Privileged database writers are trusted. Independent
databases would require durable authenticated events, inbox/outbox deduplication and
independent reconciliation. Before production also add managed service identities, rotation,
operational repair tooling, capacity alerts and load testing.

### DTP-012 verification map

A, P and O below refer to the Account, Portfolio and Order SettlementIntegrationTest
classes. W is SettlementWorkerTest. E is the packaged settlement_recovery.py process test.
The shared settlement.sql fixture supplies V9 data. Local service tests simulate preceding
receipts, while E generates them through real services.

| Scenario IDs | Evidence |
|---|---|
| 1–4, 6–9, 16–18 | A reconcileAndReplay and E verify ledger, liabilities, holds and net balances |
| 5 | A equalLimitsNeedNoRefundEntry |
| 10 | A rollbackOnCapacityOrLedgerConflict and depositCannotCrowdOutPendingCredit |
| 11–15 | W upgradeAndRecover tests FK fences and immutable terms. A rejectsInvalidProof and rollbackOnCapacityOrLedgerConflict check ownership, backing and ledger |
| 19–23, 26, 28–30, 35 | P createAndReplay, rejectsInvalidProof and E |
| 24–25, 27 | P weightedAverageAndLastShare |
| 31–33 | W upgradeAndRecover and P rejectsInvalidProof |
| 34 | E competing transfer deliveries and PortfolioServiceApplicationTests reservation races |
| 36–37 | W upgradeAndRecover, E stopped after capture and after fill |
| 38–39 | O fillsOnceThenConfirmsOriginalMatch, skippedWriteRollsBackEntireStep |
| 40–46 | E immutable trade and order snapshots, duplicate workers and receipt replays. W checks settled_at |
| 47–48 | Unknown UUID in onlyTrustedBodylessCommands, W unconfirmed claim, MatchIntegrationTest |
| 49–51 | A rejectsInvalidProof, O mismatchedPriceBlocksBothFills, W conflict pause |
| 52 | MatchingMigrationTest preservesAcceptedOrdersHoldsAndHistoricalTrades checks legacy SQL visibility. Owner history still requires a confirmed claim |
| 53–58 | E delayed activation, gated outages, lost replies, coordinator kills, W discovery and temporary loss of JDBC connectivity |
| 59–60 | E discards the one acknowledgement for both atomic disbursements |
| 61–66 | E gates FILL, kills before and after trade finalization, overlaps worker leases, replays receipts |
| 67–68 | P overflowRollsBackSeller, A rollbackOnCapacityOrLedgerConflict, A/P/O skippedWriteRollsBackEntireStep |
| 69 | W wrong UUID, 409, missing view row. A/P/O pausedExecutionCannotAdvanceWithServiceCredential |
| 70–72 | E delayed releases, rejected cancellations, clearing and original execution checks |
| 73–77 | A/P/O onlyTrustedBodylessCommands, security configuration tests, E cross-credential matrix |
| 78–80 | E owner histories and placement retries, MatchIntegrationTest, OrderIntegrationTest, WalletIntegrationTest |
| 81–82 | Six Java 21 Maven suites against disposable PostgreSQL |
| 83–84 | W populated V9, MatchingMigrationTest legacy sequence and V10 startup tests |
| 85 | E matching-only JVM leaves confirmed trade pending until explicit enablement |

Offline calls in E use a proxy returning 503. Expiring the lease in the test database
forces concurrent delivery without depending on scheduler timing. The last step has no
network acknowledgement. Killing its process after commit and replaying proof tests
the equivalent recovery boundary.

## Partial LIMIT fills

After the [coordinated V11 rollout](../user-service/README.md#v11-rollout), set
`MATCHING_PARTIAL_ENABLED=true` on **Order Service** to discover unequal remainders.
Matching and settlement retain their own enable switches and separate credentials.
Read the [execution model and verification matrix](PARTIAL_FILLS.md) before rollout.

See [transactional events](../../docs/events.md) for the optional Kafka relay, delivery guarantees and recovery.

See the [trading audit consumer](../../docs/trading-audit.md) for subscriber configuration, failure handling and controlled DLQ replay.
