# DTP API Gateway

Start with Java 21 and `sh mvnw spring-boot:run` from services/api-gateway.
The default listener is 127.0.0.1:8080. Set GATEWAY_CORS_ORIGINS=http://localhost:5173
for a local browser. Use HTTPS termination at a trusted ingress and private service
networks in production. Direct developer ports still exist. Restrict those ports at
the network boundary before treating the gateway as the single public entry point.

Spring Cloud 2025.1.6 manages Gateway Server WebFlux 5.0.6. The starter is built
against Boot 4.0.11, used here within the repository's Boot 4.0 line. Cloud Commons
5.0.6 supports Boot 4.0.x and its compatibility verifier remains enabled. The gateway
uses the reactive Netty stack only. It requires no database, Redis, Kafka or signing keys.

## Allowlist

Paths in the table are relative to /api/v1. Methods and paths are case sensitive.
The only local endpoint is GET /actuator/health.

| Service | Method | Paths | Authentication |
| --- | --- | --- | --- |
| User | POST | /users/register, /auth/login | Public |
| User | GET | /users/me | JWT |
| Account | POST | /accounts, /accounts/{id}/deposit, /accounts/{id}/withdraw | JWT |
| Account | GET | /accounts/me, /accounts/{id}, /accounts/{id}/transactions | JWT |
| Market | GET | /instruments, /instruments/{id}, /instruments/symbol/{symbol}, /market/quotes/{symbol} | Public |
| Order | POST | /orders, /orders/{id}/cancel | JWT |
| Order | GET | /orders/me, /orders/{id}, /trades/me, /trades/{id} | JWT |
| Portfolio | GET | /portfolio/me, /portfolio/me/summary, /portfolio/accounts/{id}, /portfolio/accounts/{id}/summary, /portfolio/accounts/{id}/holdings/{instrumentId} | JWT |

Use literal numeric IDs (1–19 digits) and the Market Data symbol alphabet. Send
literal ampersands in path symbols. Encoded paths, duplicate separators, dot segments,
extra suffixes, internal operations and unlisted methods have no route. Normal URL
encoding is supported in queries. The gateway forwards the original path and query.
Only configuration selects the origin. Redirects and automatic retries are disabled.

One compact Bearer JWT is required on protected paths. The format check excludes
machine tokens. Only downstream services validate signatures, expiry, identity,
account status and ownership. Public calls drop Authorization. No client identity,
cookies, proxy headers or internal credentials are passed through. In addition to
Authorization on protected routes, the request allowlist includes Accept, Content-Type,
Idempotency-Key, Cache-Control, If-Match, If-None-Match, If-Modified-Since,
If-Unmodified-Since and X-Request-ID. Send uncompressed bodies. GET takes no body.
Safe IDs use 1–64 ASCII letters, digits, dot, underscore or hyphen. Other IDs are
replaced by UUIDs. Responses disable storage, drop upstream cookies and implementation
headers and expose X-Request-ID and Retry-After to allowed origins.

Browser access defaults to none. Configure comma-separated exact origins, without
paths, wildcards or trailing slashes. OPTIONS is answered locally for configured
origins, listed headers and allowed method/path pairs. Cookie credentials are disabled.
Clients without Origin still require normal authorization.

## Configuration

| Variable | Default |
| --- | --- |
| GATEWAY_BIND / GATEWAY_PORT | 127.0.0.1 / 8080 |
| USER_SERVICE_BASE_URL | http://localhost:8081 |
| ACCOUNT_SERVICE_BASE_URL | http://localhost:8082 |
| MARKET_DATA_SERVICE_BASE_URL | http://localhost:8083 |
| ORDER_SERVICE_BASE_URL | http://localhost:8084 |
| PORTFOLIO_SERVICE_BASE_URL | http://localhost:8086 |
| GATEWAY_CORS_ORIGINS / GATEWAY_TRUSTED_PROXIES | empty |
| GATEWAY_CONNECT_MS / GATEWAY_TIMEOUT_MS | 1000 / 12000 |
| GATEWAY_MAX_IN_FLIGHT / GATEWAY_MAX_BODY | 128 requests / 65536 bytes each |
| GATEWAY_AUTH_LIMIT / GATEWAY_WRITE_LIMIT | 20 / 60 per minute |
| GATEWAY_READ_LIMIT / GATEWAY_MARKET_LIMIT | 300 / 600 per minute |

Use HTTPS service origins outside loopback. Configure trusted proxy **peer IPs**
only if the ingress overwrites X-Forwarded-For with one verified client IP and
rejects ambiguous request targets. All other cases use the socket peer. No
forwarding metadata is used for identity, target selection or downstream headers.

Four local fixed-window budgets cover login and registration, other POSTs, protected
reads and public market reads. Each has 4096 address hash slots. Collisions and NAT
can share a budget. Boundary bursts are possible. Local counters reset on restart and
limits multiply across replicas. This keeps protection independent of Redis outages.
Use ingress-wide limits for a fleet quota and protection against distributed attacks.
Health, preflight and rejected paths are outside these budgets.

## Failure policy and tests

429 returns Retry-After in seconds. Full capacity returns 503. Oversized bodies
return 413 before dispatch, including chunked uploads. The deadline covers upload
and downstream response. Before response commitment transport failures return 502
and expired deadlines return 504. A broken stream after commitment must be treated
as incomplete. Backend status codes and bodies pass through. A missing write response
does not establish rollback. Reconcile first and preserve the original idempotency
key on supported retries. Never blindly repeat an account creation.

Micrometer gateway.requests records duration and count by fixed group and status
class. gateway.failure and gateway.limited count failures and throttles by group.
gateway.active tracks admitted requests. Leave wire logging off. Keep ingress and
diagnostic logs free of headers, bodies and query data.

Run `sh mvnw clean verify` for real Netty tests with a disposable HTTP backend.
After packaging all modules, run `python3 -B src/test/smoke.py` with Java 21,
JAVA_HOME and Docker. It exercises the public services using disposable PostgreSQL
and verifies that the pending order creates no holding. The financial recovery
suites separately verify actual matching and settlement.
