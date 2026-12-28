# Simulated share inventory

Portfolio listens on 8086. User Service alone migrates the shared PostgreSQL schema.
Portfolio writes holdings and share_reservations only. Use narrowly scoped database roles.
There is no public grant, trade or holdings mutation endpoint.

## Internal protocol

POST /internal/v1/share-reservations/{reference}/{action} requires the Order machine bearer
credential ORDER_SHARE_TOKEN. The reference is the UUID of the durable order placement.
The JSON command contains positive ownerId, accountId, instrumentId and quantity (NUMERIC(19,4)).
A 200 receipt carries reference, command and state. Order checks all fields. A 409 means the
UUID was reused with different parameters. An HTTP error never proves an inventory decision.

- RESERVE replays an existing decision. Otherwise check the active user's account through
  Account Service using PORTFOLIO_ACCOUNT_TOKEN, then recheck the UUID under lock.
  Missing or foreign accounts and missing holdings yield NOT_FOUND. Ineligible accounts
  or insufficient available inventory yield REJECTED. Both decisions persist.
- CHECK reads without creating a record. UNKNOWN means no committed outcome is visible.
- RESOLVE reads a committed decision or installs a RELEASED fence against delayed delivery.
- RELEASE compensates an abandoned placement. It subtracts the original hold only once,
  even if the account has since been restricted. It also fences absent reservations.
  Only Order may initiate compensation after committing RELEASING.

Lock the reference before the account/instrument holding. The UUID primary key serializes
duplicate inserts. Pessimistic locking serializes competing reservations on the holding.
The holding version and blocked quantity commit with the receipt. A rollback undoes both.
quantity remains total ownership. available = quantity - blocked_quantity. Reserving four
of ten leaves ten owned, four blocked and six available, with average_price unchanged.
The database requires 0 <= blocked_quantity <= quantity. Retain all ledger decisions.

## Configuration and test inventory

Use separate random 32-byte credentials encoded as 64 hex characters, supplied via a secret
manager. Never reuse JWT or wallet keys. Restrict network access to service callers. Remote
origins require HTTPS and redirects are disabled. ACCOUNT_SERVICE_BASE_URL defaults to
http://localhost:8082. inventory.connect-timeout and inventory.read-timeout default to 1s and
2s. Credentials grant access to their entire service operation and require coordinated rotation.

With Docker and Java 21 run sh mvnw clean verify here. Only disposable PostgreSQL tests insert
simulated holdings directly. No trades are fabricated. The databases are discarded at teardown.
Settled LIMIT BUY executions can now create or increase inventory.

## Accepted SELL cancellation

Apply User Service Flyway V6 before enabling the new Portfolio and Order code.
POST /internal/v1/share-reservations/{reference}/CANCEL requires the same dedicated
ORDER_SHARE_TOKEN and shares:reserve authority. Only Order Service should have ingress.
No user credential or request header can substitute for this service identity.

Example command for an already claimed order

```json
{"orderId":701,"command":{"ownerId":7,"accountId":101,"instrumentId":1,"quantity":4.0000}}
```

Lock the existing UUID and verify every command field. For a genuine HELD reservation,
lock its holding next. Reconcile the aggregate HELD quantity against blocked_quantity
under this lock using the V5 partial index. Subtract only this reservation's quantity.
Total ownership and average price stay fixed. Available shares increase by exactly the
released amount. The transition to RELEASED and unique cancelled_order_id commit in the
same transaction as the holding update. The response echoes reference, command, state
and cancelledOrderId only after commit.

Retries for the same order replay proof without touching inventory. Plain RELEASE remains
placement compensation only. Legacy releases, never-delivered fences and compensated holds
have no cancellation marker and cannot confirm CANCEL. Missing or mismatched records and
inventory inconsistencies return 409 for Order to pause and investigate. A transient write
failure rolls back the entire operation. Retry with identical parameters. Preserve evidence
after rollback or restart. Monitor lock latency for holdings with many concurrent open orders.

The five-service recovery test in Order Service exercises crashes before delivery and after
commit, replacement inventory, simultaneous cancellations and unchanged wallet/trade records.

## Simulated inventory settlement

After V11, provision SETTLEMENT_TOKEN per [settlement operations](../matching-engine-service/README.md#settlement).
POST /internal/v1/settlements/{executionId}/TRANSFER requires capture proof. The transaction
locks intent, original SELL reservation, then holdings in ascending account order after
inserting any missing buyer row on conflict do nothing. It reconciles all HELD quantities
before reducing seller total and blocked equally. The remaining average stays unchanged
unless the holding empties. Buyer average equals (prior quantity × prior average + execution
value) / new quantity rounded HALF_UP to four places. The buyer's existing blocks remain.
The inventory_transfers receipt commits with both changes.

## V11 partial inventory

Follow the [V11 rollout](../user-service/README.md#v11-rollout). Each transfer consumes
only its execution quantity. Lock the original share reservation before holdings and
reconcile blocked_quantity against the sum of inventory_backing.outstanding for HELD
rows by account and instrument. Original quantity equals transferred quantity plus
committed untransferred quantity plus the open tail plus any released tail. Transfers
reduce seller total and blocked together. Residual cancellation reduces only blocked.
The original reference and accepted snapshot stay fixed. A unique residual_releases row
fences repeated cancellations. CONSUMED means no units remain blocked on this matched hold.
