# Orbit · DTP simulation dashboard

Use Node 24.22.3 (.nvmrc) with npm 11.x. From the repository root:

```sh
cd frontend
npm ci
npm run dev
```

Open http://localhost:5173 in a modern browser. The development proxy sends
/api/v1/ to http://localhost:8080. Start the gateway with
GATEWAY_CORS_ORIGINS=http://localhost:5173, including for proxied writes.
For another gateway copy .env.example to .env.local, adjust GATEWAY_PROXY
and restart Vite. For direct CORS set VITE_GATEWAY_ORIGIN=http://localhost:8080
(or a trusted HTTPS gateway origin without a trailing slash). Never put secrets
in this directory or VITE_ settings. VITE_MARKET_STALE_MS controls catalog cache
freshness, not polling. A production host would need SPA fallback and the gateway
at /api/v1/ or an explicit trusted gateway origin at build time.

## Disposable local backend

Use Java 21, Docker, Python 3, OpenSSL and a free set of default ports. Run
the following from the repository root in a dedicated shell. Skip packaging
if the current service jars already exist. Use only disposable simulated data.
Matching is intentionally absent so a pending order stays cancellable.

```bash
set -e
for service in user-service account-service market-data-service order-service portfolio-service api-gateway; do
  (cd services/$service && bash mvnw -DskipTests package)
done
export DB_PASSWORD=$(openssl rand -hex 24)
db=$(docker run -d --rm -p 127.0.0.1::5432 -e POSTGRES_PASSWORD="$DB_PASSWORD" --tmpfs /var/lib/postgresql/data postgres:16)
until docker exec "$db" pg_isready -U postgres -h localhost >/dev/null; do sleep 1; done
export DB_URL="jdbc:postgresql://$(docker port "$db" 5432/tcp)/postgres" DB_USERNAME=postgres
reserve=$(openssl rand -hex 32)
shares=$(openssl rand -hex 32)
lookup=$(openssl rand -hex 32)
run_service() { java -jar services/"$1"/target/*.jar --server.address=127.0.0.1; }
JWT_SECRET_BASE64=$(openssl rand -base64 32) run_service user-service & user_pid=$!
until curl -fsS http://localhost:8081/actuator/health >/dev/null 2>&1; do kill -0 "$user_pid"; sleep 1; done
docker exec -i "$db" psql -U postgres -v ON_ERROR_STOP=1 < services/market-data-service/src/test/resources/simulated-instruments.sql
ORDER_RESERVATION_TOKEN=$reserve PORTFOLIO_ACCOUNT_TOKEN=$lookup run_service account-service &
run_service market-data-service &
ORDER_SHARE_TOKEN=$shares PORTFOLIO_ACCOUNT_TOKEN=$lookup run_service portfolio-service &
ORDER_SHARE_TOKEN=$shares ORDER_RESERVATION_TOKEN=$reserve run_service order-service &
GATEWAY_CORS_ORIGINS=http://localhost:5173 run_service api-gateway &
```

Wait for startup. The User Service owns Flyway. Stop the Java processes after
use and run `docker stop "$db"` in that shell to discard the test database.
Use the automated stack below for isolated checks with automatic teardown.

Create a profile, sign in, create a CASH account, select it and confirm a
simulated deposit. Search Market watch for TCS, open the instrument, enter
quantity 2 and price 100.0001, review BUY LIMIT and confirm. Check Orders
for the returned status. SELL requires existing available inventory. Trades
and valuation reflect backend records only. No live exchange data is used.

## Verification

From frontend after npm ci:

```sh
npm run lint
npm run coverage
npm run build
npm audit --audit-level=high
npx --no-install playwright install --with-deps chromium
npm run e2e
```

Build includes strict type checking. Coverage enforces 90% lines and branches
across src. For e2e package the six jars above, stop any existing Vite instance,
and have Java 21 and Docker running. CHROMIUM_PATH can point to installed
Chromium instead of downloading it. The harness uses the repository's disposable
PostgreSQL and gateway fixtures with ephemeral secrets and ports. It intercepts
only the final network failure and expired-session response. Financial recovery
and matching are verified separately by the existing backend suites.

## Boundaries

- Auth exchanges credentials for a memory-only bearer session and reads users/me.
  Logout, timeout, reload or authenticated 401 clears the browser session.
  There is no refresh token or server-side revocation on logout.
- The API adapter retains numeric tokens as strings with lossless-json.
  Decimal.js computes previews at 48 significant digits. Only validated plain
  decimals and numeric IDs are serialized as JSON numbers. Portfolio totals,
  balances, availability and settlement come from the gateway.
- Each confirmed deposit, withdrawal or order has one UUID. Network or server
  failure leaves the original request in memory and blocks new writes pending
  review. Check refreshed history. Similar entries cannot prove success.
  Retry only the identical keyed request. Cancellation and account creation
  have no keyed retry. Closing the tab or logging out loses retry context.
- Query reads are session-scoped. The refresh control rechecks active data.
  Errors use HTTP status, safe request IDs and Retry-After instead of rendering
  untrusted problem details. Backend authorization applies to every operation.
