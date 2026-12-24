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
Until settlement exists ordinary users cannot acquire inventory through the application.
