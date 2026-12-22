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
