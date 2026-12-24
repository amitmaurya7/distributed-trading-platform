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
