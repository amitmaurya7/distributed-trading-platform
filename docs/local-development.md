# One-command local trading simulation

This optional development launcher builds the current working sources and runs them in an isolated Compose project. Use a trusted local checkout and Docker daemon. All money, instruments and trades are simulated.

## Requirements

- POSIX shell, Python 3.10+, JDK 21 (check both `java --version` and JAVA_HOME), repository Maven wrappers and access to Maven Central.
- Docker Engine 25+ with Linux containers, Compose plugin 2.24+ (health start intervals), local bind mounts and access to Docker Hub. Allow several GB of memory and disk. Remote daemons are unsupported.
- Node matching `frontend/.nvmrc` and npm 11.x. With nvm, run `cd frontend && nvm install && nvm use && cd ..`. Use a writable npm cache and Maven home.
- Free loopback ports 5173 and 8080. The launcher needs no host PostgreSQL, Kafka, ZooKeeper or Redis ports.

Verified on Linux x86-64. The scripts use POSIX sh, Python file locking and Compose instead of Linux PID or GNU command conventions. macOS and WSL2 are intended workflows, unverified here. On macOS allow Docker access to the checkout. On Windows install Ubuntu in WSL2, use a Linux Docker Engine or enable WSL integration, clone under the Linux home directory and install Java, Node and Python inside WSL. Run commands from the Linux shell. Use localhost forwarding to open the dashboard.

## Start and inspect

From the repository root:

```sh
./scripts/dev/start.sh --seed
./scripts/dev/status.sh
./scripts/dev/logs.sh order-service
./scripts/dev/logs.sh api-gateway
./scripts/dev/logs.sh all
./scripts/dev/stop.sh
```

Plain `./scripts/dev/start.sh` starts demo mode without seeding. The optional seed uses the existing simulated-instruments.sql after User Service migration. Reapplying it skips existing symbols, preserves prices and never adds funds, trades or inventory. Stop before adding the seed or changing modes.

Open [Orbit](http://localhost:5173), register, sign in and create a CASH account. Deposit 1000 simulated rupees. Search TCS, review a BUY LIMIT for 2 at 100 and confirm. Check the order and wallet, cancel the pending order, then check the released funds. Demo mode runs no matching or settlement worker. A BUY does not create a holding by itself.

Only [the gateway](http://localhost:8080) and Vite publish host ports, on IPv4 loopback. Vite forwards /api/v1 to the gateway. For a read-only check:

```sh
curl -fsS http://localhost:8080/actuator/health
curl -fsS 'http://localhost:5173/api/v1/instruments?page=0&size=1'
```

Startup packages each selected module in a temporary directory using its Maven wrapper. It installs locked dependencies with npm ci for the Linux container architecture in a private app directory. It mounts frontend/src read-only with hot reload. Restart to pick up backend, manifest, Vite configuration or index changes. Duplicate healthy starts do not rebuild or spawn duplicates.

The launcher renders infrastructure/docker/docker-compose.yml with private database settings, removes fixed names and host infrastructure ports, and assigns a checkout-specific Compose project. Redis holds the shared application network namespace so existing private HTTP origins remain loopback. PostgreSQL and ZooKeeper are private Compose services. Kafka, Redis and ZooKeeper must be ready even though optional outbox publication, event consumers and market caching stay off. This avoids sending local events to existing developer brokers.

Startup checks database readiness, Redis PING, ZooKeeper and Kafka broker readiness, User Service health and successful Flyway V13 before launching Account, Market Data, Portfolio and Order. Gateway starts next, followed by any enabled engine and Vite. Status checks Docker health, the dashboard entry page and a public instrument GET through both gateway and proxy. RUNNING means healthy, UNHEALTHY includes startup, STOPPED means absent or exited, DISABLED means intentionally omitted. UNKNOWN indicates inspection failed. A failed status exits nonzero.

## Full mode and historical data

```sh
./scripts/dev/stop.sh
./scripts/dev/start.sh --mode full --seed
```

Full mode enables partial matching on Order first. The engine starts with both worker switches enabled only after dependent services pass health checks. Compatible orders can execute and settle asynchronously. A seller needs available inventory. The launcher never grants holdings to persistent accounts.

If activation stops for outstanding orders, unconfirmed claims or unsettled trades, review them before proceeding. Start demo mode, inspect Orders, Trades, Wallet and Portfolio, and use read-only queries when necessary. For example, while demo is running:

```sh
docker compose -p "$(cat .dtp-local/project)" -f .dtp-local/compose.json exec -T postgres \
  psql -U dtp -d dtp -c "SELECT status,count(*) FROM orders GROUP BY status" \
  -c "SELECT count(*) FROM match_claims WHERE confirmed_at IS NULL" \
  -c "SELECT count(*) FROM trades WHERE settlement_status='PENDING'"
```

After review, stop demo, then explicitly use `./scripts/dev/start.sh --mode full --resume` to allow the workers to process existing work. Do not manually release holds. See [matching and settlement](../services/matching-engine-service/README.md) for recovery rules.

## Ownership, secrets and shutdown

- The ignored .dtp-local directory (0700) contains the random project name, lock, credentials, rendered Compose file, copied jars and frontend build inputs. Treat credentials and Compose JSON as secrets (0600). Never publish Docker inspection output, raw logs or resolved Compose configuration.
- The launcher generates 32 random bytes per purpose. Only User gets the Base64 JWT key. Order shares separate hexadecimal wallet and share tokens with Account and Portfolio respectively. Account and Portfolio share a distinct eligibility token. Full mode adds a matching token for Order and Engine and a settlement token for Account, Portfolio, Order and Engine. Only database clients get the database password. Vite receives only the gateway proxy origin. Do not reuse these secrets in production.
- Stop uses project and ownership labels and container IDs. It stops frontend and workers before dependent services and infrastructure. It never signals host PIDs or stops the original dtp-* containers. PostgreSQL's project-specific named volume survives shutdown. Other infrastructure is disposable. Keep .dtp-local with the checkout, including across restarts. Do not copy it to another checkout.
- There is no automatic reset. Back up data and review ownership before any manual reset. Never delete the credential file to reset a database. User Service alone owns Flyway. Only the dedicated automated smoke suite uses tmpfs databases and disposable seller fixtures.
- Docker rotates local logs at 2 MB with two files per container. logs.sh displays an allowlist of startup messages, exception types and Java frames from the last 300 lines per container. Inspect before stopping. Raw Docker and environment access requires a trusted development machine.

## Troubleshooting and IDE work

- Check `docker info`, `docker compose version`, `node -v`, `npm -v`, `java --version` and `(cd services/user-service && sh mvnw -v)`. Resolve registry or Maven connectivity before retrying. Run the failing wrapper directly for compiler details.
- Inspect port owners using `lsof -i :5173 -i :8080` or `docker ps`. Stop only your own conflicting dev server. A launcher lock prevents concurrent lifecycle changes.
- Each Compose phase waits up to 150 seconds for health with an outer timeout for pulls. Check Docker resources and logs if readiness fails. On startup failure or Ctrl-C the launcher attempts cleanup. After a host interruption or daemon outage, restore Docker, run status and stop, then restart. Restore the original credentials if database authentication fails. Never edit old migrations to bypass Flyway.
- For IntelliJ stop the launcher and follow the [manual backend workflow](../frontend/README.md) with a separate local database. Set JDK 21, use each service module as its working directory and configure DB_URL, DB_USERNAME, DB_PASSWORD and required tokens privately per run configuration. Start User first, then Account, Market Data, Portfolio, Order and Gateway. Set GATEWAY_CORS_ORIGINS=http://localhost:5173. Keep workers disabled unless following the full activation procedure.
- For VS Code open frontend and use `npm ci` and `npm run dev` against the manual gateway. Never put backend secrets in frontend settings.

## Verification

Stop the local stack before testing. Run `python3 -B -m unittest discover -s scripts/dev` for policy tests and `python3 -B scripts/dev/smoke.py` for both disposable scenarios. The latter exercises real gateway registration, funding, pending cancellation, partial settlement and residual release. CI measures Python branch-aware coverage separately from JaCoCo. Browser regression and four financial recovery suites remain independent checks.

## Optional monitoring

Use `./scripts/dev/start.sh --observability --seed` for six demo targets or add `--mode full` for seven. See [observability](observability.md) for loopback ports, memory and storage requirements, alert evaluation, security and troubleshooting. The optional profile retains telemetry separately from the PostgreSQL volume.
