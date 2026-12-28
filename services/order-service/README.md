# Simulated LIMIT order placement

Order Service listens on 8084. Apply User Service Flyway V1–V11 first. Then start User (8081),
Market Data (8083), Account (8082), Portfolio (8086) and Order services. Only User runs Flyway.
The other services keep Flyway disabled
and validate their mappings. All services currently use one PostgreSQL schema. Use separate roles
with narrowly scoped privileges. Order writes order_placements and orders. Account writes
wallet_reservations, accounts and wallet_transactions. Portfolio writes holdings and share_reservations.
No service writes another service's tables.

## Trust boundaries

Set ORDER_RESERVATION_TOKEN in Order and Account only to the same independently generated,
random 32-byte secret encoded as 64 hex characters. Provision through a secret manager and
rotate on both services together. Missing or malformed configuration disables privileged access.
Do not use a JWT signing key here. A dedicated stateless Account SecurityFilterChain authenticates
this machine bearer credential with a constant-time comparison and grants wallet:reserve only on
internal reservation POSTs. Never log Authorization, enable wire logging or publish internal routes.
Restrict ingress to Order Service. Treat compromise of this credential as wallet write access.

Configure USER_SERVICE_BASE_URL, MARKET_DATA_SERVICE_BASE_URL and ACCOUNT_SERVICE_BASE_URL
as trusted origins. Order outbound HTTP requires HTTPS except for loopback. Redirects are disabled.
Connection and read timeouts default to 1s and 3s. Only User Service receives the user's bearer
token, for GET /api/v1/users/me. Its active-user check and the stock status check are point-in-time
checks before placement. The account owner and ACTIVE CASH status are checked under a wallet lock.

## Public API and LIMIT BUY

Use Authorization with a user bearer token on every route. POST /api/v1/orders requires one
Idempotency-Key (1–100 ASCII letters, digits, dots, underscores, hyphens or colons).

```json
{"accountId":101,"instrumentId":1,"orderType":"LIMIT","orderSide":"BUY","quantity":5,"price":1200.0000}
```

Only active STOCK instruments are eligible. The limit price comes from the request.
A simulated quote may be missing. Fees and taxes are zero. Both quantity and price allow
positive plain decimals with at most 15 integer and four fractional digits. For BUY the exact product
must fit NUMERIC(19,4) without rounding. Fractional simulated shares are allowed within these limits.

201 on first acceptance, 200 when replaying a successful request

```json
{"id":501,"accountId":101,"instrumentId":1,"orderType":"LIMIT","orderSide":"BUY","quantity":5.0000,"price":1200.0000,"reservedAmount":6000.0000,"filledQuantity":0.0000,"status":"PENDING"}
```

PENDING on BUY means funds were reserved. Matching runs asynchronously after acceptance.
GET /api/v1/orders/{id} returns the owner's order. GET /api/v1/orders/me?page=0&size=20&status=PENDING
returns content, page, size, totalElements and totalPages, ordered by createdAt then ID descending.
Status is optional. Page is 0–10000, size 1–100. Only orders with verified owner IDs are exposed.
Legacy rows without owner snapshots and intermediate placement attempts are excluded.

Validation errors return 400, authentication failures 401, foreign or missing resources 404,
and conflicts 409. A 503 can mean the reservation outcome is unknown. After any timeout or
server error, retry the identical request with the SAME key. Never switch keys to resolve
uncertainty. A new key may create a second order. Invalid input and failed market validation
precede durable registration. Once registered, a key is bound to the verified user and this
placement operation, including account, instrument, normalized price and quantity. Durable
denials and abandoned attempts need a new key for a fresh placement. Retain placement and
reservation records, including negative decisions, for the complete retry lifetime.

## BUY recovery protocol

1. Authenticate and validate. For a new key check the instrument by ID. Commit RESERVING
   with a unique UUID using PostgreSQL ON CONFLICT. Only the winning insert sends RESERVE.
2. POST /internal/v1/reservations/{uuid}/{action} carries ownerId, accountId and amount.
   Account serializes by UUID, rejects mismatched commands, then locks the owned account
   using the same pessimistic lock as deposits and withdrawals. HELD, both balance changes,
   account version and COMPLETED ORDER_BLOCK commit together. NOT_FOUND and REJECTED are
   also durable. A receipt names its UUID and decision. HTTP failures are never proof of denial.
3. Under an Order placement row lock, HELD creates one PENDING order and marks ACCEPTED
   atomically. Denials become NOT_FOUND or REJECTED. A client retry during RESERVING uses
   CHECK. UNKNOWN returns 503. Lost responses after final acceptance replay the stored order.
4. Each scheduled pass claims due rows with SKIP LOCKED and commits a new retry time before
   HTTP. RESOLVE reads a committed wallet outcome or records RELEASED if the reservation
   never arrived. This fences delayed requests after a pre-send crash. A lost HELD response
   or failed final database commit is recovered by retrying acceptance against the same UUID.
5. If still unresolved at the abandonment deadline, the worker first commits RELEASING.
   This decision and acceptance serialize on the same placement row. ACCEPTED rows cannot
   enter RELEASING and stale HELD responses cannot accept after that decision. RELEASE
   restores a HELD amount and writes ORDER_RELEASE exactly once, including for a subsequently
   restricted account. It also fences absent reservations. Lost release responses are retried
   until the placement is RELEASED. Public cancellation uses the separate workflow below.

Order and wallet transactions are independent. No database lock is held during HTTP.
Temporary discrepancies are possible. Recovery requires healthy services, valid credentials
and a functioning scheduler. Monitor overdue RESERVING and RELEASING rows. Defaults are a
10-second fixed delay, 30-second retry interval, 300-second abandonment threshold and 20 rows
per pass (maximum 100). Tune placement.recovery-delay-ms, retry-seconds, abandon-seconds and
batch-size for throughput. The threshold is evaluated on claim, not a guaranteed completion time.

V3 preserves existing foreign keys. Before splitting databases, migrate placement and reservation
tables with their owners, replace shared foreign keys with service-level integrity checks,
and preserve UUIDs, terminal decisions and ledger history across cutover.

## Verification

Run Java 21 Maven clean verify from each service directory with Docker available. After packaging
all five services, run `python3 src/test/recovery.py` from order-service with Java 21 on PATH.
The opt-in test uses a disposable PostgreSQL 16 container and temporary local services, injects
timeouts and process death, then checks balances, ledger counts, acceptance and compensation.
It requires no development database or stored credentials.

## Cancelling an unfilled order

Apply User Service Flyway V6, upgrade Portfolio, then upgrade Order readers and workers.
Do not enable SELL cancellation with older workers that can only process BUY cancellations.
Existing accepted V5 SELL holds require no backfill. Keep V6 on rollback and reconcile any
CANCELLING orders before disabling workers. A generic release is never a fallback.

Send POST /api/v1/orders/{id}/cancel with the user's bearer token and an empty body.
The order ID is the retry identity. No Idempotency-Key or user-supplied wallet data
is needed. A 200 response is the persisted order with status CANCELLED, including
on replay. Both detail and history expose the current status, as does replaying the
original placement key. Filter history by status=CANCELLING or status=CANCELLED.
For BUY, reservedAmount describes the original cash hold. SELL omits it. A cancelled SELL
retains its original quantity, price and zero filledQuantity. Example 200 response

```json
{"id":701,"accountId":101,"instrumentId":1,"orderType":"LIMIT","orderSide":"SELL","quantity":4.0000,"price":1500.0000,"filledQuantity":0.0000,"status":"CANCELLED"}
```

- 400 indicates an invalid ID or request body. 401 indicates invalid authentication.
- 404 hides missing and foreign orders. 409 means the order is ineligible.
- On 503, timeout or any ambiguous error, retry the same URL. If the initial database
  transaction never committed, only a caller retry can establish intent.

### State and release routing

1. Lock the owned order FOR UPDATE. Require an unfilled PENDING LIMIT order and an ACCEPTED
   placement matching owner, side, account, instrument, quantity and price. Verify the BUY
   cash amount or the absence of reserved cash for SELL. Commit CANCELLING and its retry
   deadline before HTTP. The order is inactive while cash or shares may still be blocked.
2. Dispatch exactly one operation using the original placement UUID. BUY calls Account
   RELEASE with X-Accepted-Order: true and verifies the ledger-backed cash refund.
   SELL calls Portfolio CANCEL using ORDER_SHARE_TOKEN and verifies the original UUID,
   cancelled order ID, command (owner, account, instrument and quantity) and RELEASED state.
   No wallet or trade writes occur on SELL. No Order transaction spans the network call.
3. Persist CANCELLED only after confirmation. Both transitions increment the order version.
   ACCEPTED placement and original key are retained. Retry during CANCELLING uses the same
   command. A completed replay returns the current order without another release call.
   If the process dies before delivery or after Portfolio commits, the same recovery worker
   resumes the intent. Portfolio replays the durable proof even if shares have been reused.

Matching acquires the same order locks and rechecks status and filled quantity.
A cancellation fence prevents new claims. An execution claim protects its entire allocation.

### Recovery operations

The existing Spring scheduler runs a separate cancellation pass at placement.recovery-delay-ms.
Each pass leases up to placement.batch-size rows (maximum 100) with SKIP LOCKED. Retry
deadlines use the database clock and exponential backoff from placement.retry-seconds,
capped at one hour. The worker can resume after restart even when the remote service committed
but the HTTP response or final local commit was lost. Monitor CANCELLING age and retries.
Transport errors, missing proof, unexpected responses and database outages never imply success.

A release conflict or broken placement link after intent signals inconsistent durable records. Pause automatic
retries for that order and alert on CANCELLING with cancel_retry_at IS NULL. Investigate
the placement, reservation and cash or share release evidence before retrying the original endpoint
after repair. A caller retry can also complete a paused cancellation. Never create a new
reference, mark the order cancelled by hand or edit balances to bypass reconciliation.
Retain ledger evidence and placement records. Dependency outages can delay completion.
The five-service recovery script also covers cancellation outages, lost replies, restart
after refund, concurrent requests, blocked users and total balance conservation.

## LIMIT SELL

Use the same authenticated POST /api/v1/orders and Idempotency-Key as BUY.

```json
{"accountId":101,"instrumentId":1,"orderType":"LIMIT","orderSide":"SELL","quantity":4,"price":1500.0000}
```

201 on first acceptance, 200 for an accepted replay. Example response

```json
{"id":701,"accountId":101,"instrumentId":1,"orderType":"LIMIT","orderSide":"SELL","quantity":4.0000,"price":1500.0000,"filledQuantity":0.0000,"status":"PENDING"}
```

The normal owner-scoped detail and history routes include sells. No reservedAmount or cash
movement applies to SELL. Quantity and price must independently fit positive plain NUMERIC(19,4).
Placement never rounds, shorts or credits proceeds. A PENDING unfilled SELL can be cancelled using the endpoint above. Inventory stays blocked until
confirmed cancellation or settlement.

Order validates the active identity and ACTIVE STOCK, then commits RESERVING. Order delegates
account verification to Portfolio, which asks Account to verify the authenticated owner and
ACTIVE CASH eligibility before a new reservation. Eligibility checks are point-in-time. No
transaction spans HTTP. Only a matching HELD receipt permits atomic PENDING order creation
and ACCEPTED placement. See [Portfolio](../portfolio-service/README.md) for the ledger protocol.
Invalid input returns 400, invalid identity 401, missing/foreign resources 404, insufficient
shares or ineligible resources 409, dependency or confirmation uncertainty 503.

Owner and key share one namespace across BUY and SELL. Normalized parameters including side
must match or the server returns 409. Always retry uncertainty with the identical key and body.
CHECK, RESOLVE and RELEASE route by persisted side and original UUID. The existing scheduled
placement recovery and abandonment deadlines apply to both sides. After a lost reply or restart,
a committed hold can still be accepted. Otherwise recovery fences a late request or commits
RELEASING before releasing abandoned inventory. Acceptance and abandonment lock the same row.
Monitor overdue attempts and keep negative decisions and release fences through all retries.

### Upgrade and settlement

Apply User Service V5 first. Historical placement side defaults to BUY and existing holdings
start with zero blocked. Validate legacy quantities before rollout. Upgrade Account, then
Portfolio, then replace all old Order workers before enabling SELL. Old workers assume BUY.
Configure PORTFOLIO_SERVICE_BASE_URL (default http://localhost:8086), ORDER_SHARE_TOKEN for
Order and Portfolio, PORTFOLIO_ACCOUNT_TOKEN for Portfolio and Account, and keep the independent
ORDER_RESERVATION_TOKEN for cash. Services reject duplicate configured credentials at startup. Order uses placement.connect-timeout and placement.read-timeout.
Rollback after SELL traffic requires draining and reconciling all open attempts and holds.
Keep V5 and use a forward fix. Never let BUY-only workers process pending SELL placements.


## Simulated matching

See [Matching Engine](../matching-engine-service/README.md) for rollout, execution priority,
internal authentication, recovery and the owner-scoped trade API on this service.
A fully allocated order cannot be cancelled, including while settlement is pending.
Placement retries retain the original order ID and show its current status.

## Settlement finalization

After V11, provision SETTLEMENT_TOKEN per [settlement operations](../matching-engine-service/README.md#settlement).
POST /internal/v1/settlements/{executionId}/FILL locks intent then both orders by ascending
ID. Verified cash and inventory receipts authorize one atomic increment by the execution quantity
on each order with one version increment each. An order_fills receipt fences retries.
During recovery FILLED can briefly coexist with PENDING trade status. Confirmed history
remains owner scoped. Original placement keys replay the same IDs. Only unclaimed residuals are cancellable. No public settlement API exists.

## Partial LIMIT lifecycle

Set MATCHING_PARTIAL_ENABLED=true on **Order** after the [V11 rollout](../user-service/README.md#v11-rollout).
It defaults off to preserve equal-size discovery. Settlement and cancellation always
understand previously allocated quantities. No new public command or credential is required.

| Public quantity | Meaning |
|---|---|
| quantity | Original accepted shares, unchanged |
| filledQuantity | Sum with durable order_fills receipts |
| committedUnsettledQuantity | Claimed less filled, including claims still waiting for trade insertion |
| remainingQuantity | Original less claimed and cancelled, zero during CANCELLING |
| cancelledQuantity | Remainder released and confirmed by Order |

During CANCELLING the difference between original and claimed is frozen until a release
receipt is confirmed. reservedAmount remains the original BUY limit hold. GET /api/v1/orders/{id},
GET /api/v1/orders/me and placement replay show current state. GET /api/v1/trades/me and
GET /api/v1/trades/{id} show individual confirmed executions with their own immutable
prices and settlement status. Internal UUIDs and counterparty details remain private.

Order locks both rows in ascending ID order. The claim trigger checks exact minimum
remaining quantity and maker price, then increments both claimed totals atomically.
MATCHING excludes another discovery until confirmation. MATCHED_PENDING_SETTLEMENT can
have a matchable tail. Each settled slice increments filledQuantity. With no pending
claims the result is PARTIALLY_FILLED or FILLED according to remaining capacity.

POST /api/v1/orders/{id}/cancel freezes the tail under that same row lock. The existing
strict release request carries only the residual. The receiver verifies it against
residual_authority. Order requires a residual_releases receipt to close a partial
cancellation. CANCEL_PENDING_SETTLEMENT protects already committed slices until their last
fill changes the status to PARTIALLY_FILLED_CANCELLED. Replays return the current state.
A timeout leaves CANCELLING recoverable. Never compensate an execution as a placement.
