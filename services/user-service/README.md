# User service authentication

Use Java 21 and the existing local PostgreSQL settings (`DB_URL`, `DB_USERNAME`, `DB_PASSWORD`).
Flyway applies the user schema at startup.

| Setting | Purpose |
| --- | --- |
| `JWT_SECRET_BASE64` | Required standard Base64 encoding of at least 32 cryptographically random bytes. Supply through a secret manager or the process environment. |
| `JWT_ISSUER` | Expected and issued token issuer. Defaults to `distributed-trading-platform`. |
| `jwt.ttl-seconds` | Access token lifetime from 1 to 3600 seconds. Defaults to 900. Override with the Spring argument `--jwt.ttl-seconds=600`, for example. |

For a single local run with a temporary key, from this directory run

```sh
JWT_SECRET_BASE64="$(openssl rand -base64 32)" sh mvnw spring-boot:run
```

A new key invalidates existing tokens. Replicas of this service must share the same protected key and issuer. Never give the HS256 key to clients or independent token consumers, since it also allows signing. Use TLS outside local development.

1. Register with `POST /api/v1/users/register` using the existing registration payload.
2. Send JSON fields `email` and `password` to `POST /api/v1/auth/login`. A successful response contains `accessToken`, `tokenType` and `expiresIn` in seconds. Invalid input returns 400. Failed authentication returns 401.
3. Send `Authorization: Bearer <accessToken>` to `GET /api/v1/users/me` to retrieve the active account's ID, first name, last name and email. Missing or invalid authentication returns 401. Log in again after expiration.

The API is stateless. After signature and claim validation, each bearer request looks up the current account. A missing or non-active account returns 401, even with a previously issued token. Database failures propagate as server errors. Tokens must include a nonblank ID, a positive user ID, an issue time no later than now, and an expiry within the configured lifetime. Reducing the lifetime also invalidates older tokens issued with a longer lifetime.

Only GET requests to `/actuator/health`, `/actuator/health/liveness` and `/actuator/health/readiness` are public Actuator checks. Other Actuator paths are denied even to active users (403). Keep tokens and passwords out of logs.

Run `sh mvnw clean verify` with Docker available. Tests generate temporary signing keys and run Flyway against disposable PostgreSQL 16 containers. No application signing key or shared database is required.

## Settlement migration

User Service alone applies V10 after V1–V9. Back up the shared simulated database, stop
workers and allow time for reservation table rewrites and exclusive DDL locks. Verify
Flyway success before starting dependent binaries. The generated backing keys preserve
the V8 claim fences for HELD and proven CONSUMED rows. Old cancellations stay released.
The replacement V9 trigger permits only proven PENDING to SETTLED with a timestamp.
Legacy trades receive no fabricated identities. Keep V10 after traffic and fix forward.
See [settlement operations](../matching-engine-service/README.md#settlement).

## V11 rollout

1. Pause new placements, matching, cancellation and settlement writers. Finish or stop
   in-flight HTTP calls. Back up PostgreSQL. Reconcile V10 claims, trades, holds, active
   cancellations and outstanding clearing. Never discard or recreate a pending execution.
2. Run User Service Flyway through V11 during a maintenance window. Existing V10 claims
   each identify one full order on either side. Copy that immutable quantity into both
   claimed counters. Record historical fully cancelled tails. Legacy trades stay unchanged.
   Claims, receipts, execution UUIDs, delivery leases, original holds and placements survive.
3. Check order_totals against claimed_quantity and filled_quantity for matched orders,
   and verify cash_allocation_summary and inventory_backing before resuming. A missing
   settlement_progress row for a confirmed trade needs investigation.
4. Replace all Account, Portfolio, Order and Matching Engine instances before allowing
   traffic. Mixed versions could release or consume entire holds. Verify Hibernate startup
   and resume old recoveries before enabling MATCHING_PARTIAL_ENABLED=true on Order.
5. Disable discovery to stop new matches. Do not downgrade writers or undo V11 after
   partial activity. Keep the database, reconcile outstanding work and fix forward.

The migration needs DDL locks. Shared PostgreSQL lets the services read proof views
within local transactions. Independent databases would require durable messaging and
a separate allocation protocol. Restrict application roles to service-owned writes.
