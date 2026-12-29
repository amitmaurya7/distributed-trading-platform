# Market Data Service

This service publishes simulated reference data on port 8083. The four public GET routes expose
no account data and perform no writes. No token or signing secret is required. Expose only health
through Actuator. Use a database role with SELECT access to instruments in production.

## Catalog

- `GET /api/v1/instruments?page=0&size=20&search=bank&type=ETF&status=ACTIVE`
- `GET /api/v1/instruments/1`
- `GET /api/v1/instruments/symbol/reliance`

List responses contain content, page, size, totalElements and totalPages. Pages are zero-based
(0–10000), size defaults to 20 (1–100), and ordering is uppercased symbol then ID ascending.
A page beyond the last result has empty content. Inserts between requests may shift offset pages.

By default the list includes ACTIVE instruments of both types. Specify one status (ACTIVE,
SUSPENDED or INACTIVE) and optionally one type (STOCK or ETF). Filters combine with AND.
Search is a case-insensitive literal substring of either the name or symbol. Percent and
underscore are literal characters. Search accepts up to 150 characters without control characters.
Outer whitespace is stripped and an empty search applies no text filter.

Detail queries accept positive IDs and return any status with the stored currentPrice, which
may be null. Symbols are 1–30 ASCII characters starting with a letter or digit, followed by
letters, digits, dots, ampersands, underscores or hyphens. Lookup uses case-insensitive equality
and preserves the stored spelling in responses. V1's case-sensitive unique constraint permits
case variants. Ambiguous lookups return a generic 500 instead of selecting a price arbitrarily.
Use IDs to inspect those records and reconcile the catalog before enforcing normalized uniqueness.

## Stored quotes

`GET /api/v1/market/quotes/reliance`

```json
{"symbol":"RELIANCE","price":1450.1234,"quoteStatus":"AVAILABLE","priceSource":"SIMULATED","instrumentStatus":"ACTIVE"}
```

Only ACTIVE instruments with a positive stored price have an available quote. Other known
instruments return 200 with UNAVAILABLE, null price and the actual instrumentStatus.
These simulated prices have no freshness guarantee. The row update time can change for
unrelated reasons, so no market timestamp or price movement is reported. A quote does
not establish order eligibility.

Invalid arguments return 400, unknown instruments 404, database connection failures or
query timeouts 503 and unexpected failures 500. Errors use Problem Details.

## Local use and verification

User Service owns migrations. Initialize an isolated local PostgreSQL database with its Flyway
migrations first. Market Data Service validates the schema at startup. Configure DB_URL,
DB_USERNAME and DB_PASSWORD for the local profile. Run `sh mvnw spring-boot:run` here.

To opt into fictional data, run the following from this directory with a local PostgreSQL
client and a dedicated disposable database named dtp_market_demo already migrated.
Use the port of that dedicated instance. Do not target shared or production data.

```sh
psql -h 127.0.0.1 -p 55432 -d dtp_market_demo -v ON_ERROR_STOP=1 -f src/test/resources/simulated-instruments.sql
```

The test fixture skips existing symbols including case variants and never updates prices.
It is excluded from the application artifact. All prices are invented for demonstration.

Run `sh mvnw clean verify` with Java 21 and Docker from this directory. Tests run the
sibling User Service migrations against PostgreSQL 16 Testcontainers.

The catalog query pages results in PostgreSQL without association fetches. Case folding
and substring matching can require scans. Measure representative workloads before adding
an upper(symbol) expression index or trigram search indexes through the schema owner.

## Optional Redis cache

Deploy the Order Service client change to **every** caller replica before enabling caching.
Preserve its single `Cache-Control: no-cache` header through proxies on instrument ID
requests. This explicitly selects the existing PostgreSQL lookup even during a concurrent
cache fill. Keep caching disabled during mixed-version rollout or before rolling back
the client. No order, reservation, matching or settlement decision may rely on a cached
response. Public details can show a previous ACTIVE status or a previous price until expiry.
For immediate visibility of external changes, disable caching across all replicas before
the change and select a fresh namespace before re-enabling.

| Setting | Default | Bounds |
| --- | --- | --- |
| MARKET_CACHE_ENABLED | false | opt in |
| MARKET_CACHE_VERSION | v1 | v followed by 1–6 digits, no leading zero |
| MARKET_CACHE_QUOTE_SECONDS | 5 | 1–30 |
| MARKET_CACHE_INSTRUMENT_SECONDS | 300 | 1–900 |
| MARKET_CACHE_CONNECT_MS | 200 | 10–1000 |
| MARKET_CACHE_OPERATION_MS | 100 | 10–500 |
| REDIS_HOST / REDIS_PORT | localhost / 6379 | standalone Redis |
| REDIS_TLS | false | enable outside isolated development |
| REDIS_USERNAME / REDIS_PASSWORD | default / empty | inject via secrets |

Market Data exclusively owns these keys, with the configured version in place of v1.

- `dtp:market:v1:instrument:id:<positive long>`
- `dtp:market:v1:instrument:symbol:<uppercase symbol>`
- `dtp:market:v1:quote:symbol:<uppercase symbol>`

The controller bounds symbols to 30 ASCII characters. Each key is filled independently.
Paginated search stays in PostgreSQL because arbitrary combinations of filters can generate
many keys. Missing, ambiguous and failed lookups are never stored. A successful UNAVAILABLE
quote is a valid response. Typed JSON preserves decimal prices and public enums. A checksum
binds the response to its key and expiry to detect damaged or swapped values. It cannot
authenticate an untrusted Redis writer. Use isolated namespaces per environment, TLS,
server certificate verification and ACLs restricted to the application prefix and required
connection, GET and SET operations. Configure memory limits and eviction on the server.

There is no application-controlled instrument writer. External SQL changes converge by
fixed expiry from the start of the database read. Reads do not extend TTL. The embedded
deadline also bounds delayed fills. Synchronize replica clocks. Separate entries may reflect
different snapshots. SIMULATED prices may themselves be old indefinitely. Shorter cache
lifetimes do not create live prices. Bump the version for incompatible formats. Old entries
expire without scans. No events or database migrations are required.

Lettuce connects lazily. A failed read bypasses cache writes and triggers one second of
local database fallback before another attempt. A failed write preserves the response.
Identical concurrent reads share one in-flight result per instance. Above 256 distinct
in-flight keys the oldest can load independently again. Replicas may load in parallel.
No distributed lock is taken. Monitor Micrometer `market.cache` by outcome (hit, miss,
coalesced, fallback, read_failure, write_failure and decode_failure). A missing key cannot
distinguish eviction from expiry. Monitor Redis server eviction counters separately.
Actuator exposure remains health only.

Run `sh mvnw -Dtest=RedisIntegrationTest test` with Docker to reproduce BENCH output.
It compares direct PostgreSQL reads with warm ID hits and a paused Redis process using
Hibernate statement counts. It includes the first timeout in the outage samples.
These sequential service calls exclude HTTP and impose no latency threshold.
