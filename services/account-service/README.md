# Trading accounts

Run User Service first so its Flyway migrations have initialized the shared PostgreSQL database.
Account Service validates the schema at startup. Flyway stays disabled here outside tests.
Configure DB_URL, DB_USERNAME and DB_PASSWORD for the local profile.

## Authentication

Set USER_SERVICE_BASE_URL to a trusted origin (local default http://localhost:8081).
Use authenticated TLS for remote traffic and keep Authorization headers out of proxy and application logs.
Every account request forwards the bearer credential to GET /api/v1/users/me at that origin.
Redirects are disabled. Connection and response timeouts default to one and three seconds respectively.
User Service validates the JWT and checks the user is ACTIVE. Only the positive numeric profile ID
becomes the Spring Security principal. No signing key is needed here.

Rejected credentials return 401. Timeouts, invalid profiles and unexpected upstream responses return 503.
This synchronous check adds latency and makes User Service availability necessary for account access.
Status is checked before the database transaction and can change during a request.
For independent validation, migrate the issuer to asymmetric signatures, publish rotating public keys
via JWKS and validate algorithm, signature, issuer, audience and lifetime locally. Retain a status
check or implement timely revocation propagation before removing the profile call.

## API

Send Authorization with a Bearer token on all three routes.

- POST /api/v1/accounts accepts only JSON `{"accountType":"CASH"}`. Invalid fields return 400.
  Success returns 201 with the new account.
- GET /api/v1/accounts/me returns 200 with the caller's accounts ordered by ascending ID, or `[]`.
- GET /api/v1/accounts/101 returns 200 with the caller's account. Missing and other owners' accounts
  return the same 404. Both queries filter by the verified owner in PostgreSQL.

Example account

```json
{"id":101,"accountNumber":"TRD-4dc8fe20-6cb8-489f-b42b-345ea42874b1","accountType":"CASH","status":"ACTIVE","availableBalance":0.0000,"blockedBalance":0.0000}
```

Multiple CASH accounts are allowed. Each POST generates a fresh TRD-prefixed UUIDv4.
A collision on accounts_account_number_key rolls back the transaction and returns 409.
Other unexpected persistence errors return 500. Retrying after a lost success response can
create another account. Durable idempotency keys and an optional one-account policy are separate decisions.
Consider pagination and a schema-owner migration indexing accounts(user_id, id) as volume grows.

## Verification

With Java 21 and Docker available, run `sh mvnw clean verify` from this directory.
Persistence tests use disposable PostgreSQL containers and load the sibling User Service migrations
from the repository. The identity integration tests use a loopback HTTP stub.

## Simulated wallet

Apply User Service Flyway V2 before starting this version of Account Service.
No calls move real money. The same bearer authentication and ownership checks apply to
all wallet routes. Only ACTIVE CASH accounts can use the wallet, including history and retries.

- POST `/api/v1/accounts/{id}/deposit` with `{"amount":5000.00}`
- POST `/api/v1/accounts/{id}/withdraw` with `{"amount":2000.00}`
- GET `/api/v1/accounts/{id}/transactions?page=0&size=20` returns an array ordered by
  creation time descending, then ID descending. Page ranges from 0 to 10000 and size from 1 to 100.
  Concurrent inserts can shift subsequent offset pages.

Both POST routes require JSON with one positive plain decimal number, up to 15 integer
and four fractional digits. The smallest unit is 0.0001. Quoted numbers, exponential notation,
extra fields and excess precision are rejected with 400. Use a fresh, non-secret
`Idempotency-Key` header per operation, preferably a UUID. Keys are case-sensitive and
contain 1–100 ASCII letters, digits, periods, underscores, colons or hyphens.
The key is visible as referenceId in the response and history.

Example deposit response (201 on creation, 200 on replay)

```json
{"id":42,"type":"DEPOSIT","amount":5000.0000,"status":"COMPLETED","referenceId":"fund-42","createdAt":"2026-01-20T12:00:00.123456","balanceAfter":5000.0000}
```

After authentication, the database transaction locks the owned account for writing.
All wallet writers must take that lock before checking the outcome or changing available funds.
PostgreSQL's default READ COMMITTED isolation lets a waiting writer see the committed outcome.
The account version, balance and completed entry commit together. Blocked funds stay untouched.

A retry with the same account, operation, key and numeric amount returns the original
transaction and historical balance, even after later activity. Use the account GET for the
current balance. A changed amount returns 409. The same key on another account or operation
is independent. Retry uncertain outcomes with the original key. Rejected operations
(including insufficient funds, balance overflow and inactive accounts) return 409 for business
conflicts and do not create a record or reserve a new key. A later retry can therefore succeed.

V2 adds balance_after and a partial unique index covering entries with that snapshot.
Older records retain their original references, with null balanceAfter and no replay guarantee.
Keep completed outcomes for as long as retries are supported. Before separating schemas,
transfer wallet and account migration ownership together and plan replacement of the shared
users foreign key. Account Service Flyway stays disabled in normal operation.

## Internal order holds

Apply User Service V3 before rolling out Account Service and then Order Service. Provision
ORDER_RESERVATION_TOKEN only to those two services. A 32-byte random credential encoded as
64 hex characters grants the Order Service reservation authority. Missing or malformed
configuration disables internal requests without disabling ordinary wallet routes. Keep
/internal offline to public clients and use TLS between hosts. See the
[placement protocol](../order-service/README.md) for recovery and credential handling.

The UUID reservation record is locked before the owned account. Deposits and withdrawals
continue to take only the account lock. An ORDER_BLOCK moves available funds to blocked
funds and ORDER_RELEASE reverses only that reservation, even if the account is now restricted.
The V2 ledger index separates these entries from deposits and withdrawals with identical
references. Near the NUMERIC limit, a deposit must leave enough space in available funds
to return outstanding order holds. This check only sums holds when the combined balance
could exceed column precision. Failed deposits do not consume a wallet key.

## Accepted-order release

Order cancellation uses the existing authenticated RELEASE URL with the additional
X-Accepted-Order: true header. The header selects stricter checks and grants no authority.
Under the same reservation lock, require a matching HELD or RELEASED record and completed
ORDER_BLOCK. Reuse the idempotent release and verify the completed ORDER_RELEASE before
returning reference, state and releasedAmount. A missing reservation or compensation-only
fence cannot prove refund. Ordinary placement compensation keeps its prior fence semantics.

The owned wallet lock protects both balances. Reject insufficient blocked funds or overflow.
For an amount A, available increases by A, blocked decreases by A and their sum is unchanged.
Restriction after placement does not prevent returning funds. A conflict requires review.

## Portfolio eligibility

Only Portfolio's independent PORTFOLIO_ACCOUNT_TOKEN grants account:eligibility on
POST /internal/v1/account-eligibility. Send ownerId and accountId. The read-only response
echoes both identifiers and returns eligibility ELIGIBLE for an owned ACTIVE CASH account,
REJECTED for an owned ineligible account and NOT_FOUND for missing or foreign accounts.
No balances or profile details leave this endpoint. It is a point-in-time check, with no
wallet lock held while Portfolio reserves inventory. Restrict ingress and use HTTPS.

## Simulated cash settlement

After V11, set SETTLEMENT_TOKEN as described in [settlement operations](../matching-engine-service/README.md#settlement).
POST /internal/v1/settlements/{executionId}/CAPTURE consumes only the original HELD
BUY with matching ORDER_BLOCK. TRADE_DEBIT records gross blocked cash removed.
The immutable capture opens two payables in settlement_clearing. incoming_settlement
reserves numeric headroom on each account and is never spendable.
POST /internal/v1/settlements/{executionId}/PAYOUT requires inventory proof and commits
TRADE_CREDIT and any positive TRADE_REFUND together. A zero refund has a payout
receipt and no zero ledger row. Ledger balance_after always means available cash.
Reconcile across both wallets including blocked amounts plus outstanding payables.
Locks follow intent, original reservation for capture, then ascending account ID.
Neither endpoint accepts amounts or invokes deposit, withdrawal or release.

## V11 partial cash accounting

Use the [coordinated rollout](../user-service/README.md#v11-rollout). The placement UUID
and gross ORDER_BLOCK stay fixed. Each claim allocates its quantity times BUY limit.
CAPTURE debits only that allocation and opens the execution's two payables. PAYOUT
atomically credits seller and buyer. The portion of the original reservation that is
still blocked is cash_backing.outstanding for HELD rows. At exhaustion the original
reservation becomes CONSUMED. A partial cancellation records one residual_releases
receipt and ORDER_RELEASE under the original UUID. Repeating it returns the same proof.

For every matched BUY the following must return no rows. Reconcile blocked balances
against all HELD outstanding amounts and reconcile incoming_settlement to unpaid clearing.

```sql
select * from cash_allocation_summary
where original <> pending_capture + clearing + paid + improvement + residual_hold + released
   or residual_hold < 0;
```

A 10 × 100 bid taking resting asks of 4 × 90 and 3 × 95 pays 645, refunds 55 and
keeps 300 blocked until cancellation. Never add captured funds to pending_capture again.
