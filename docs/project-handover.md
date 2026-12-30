# Maintainer handover

Start with the [architecture](final-architecture.md) and [acceptance checklist](final-acceptance.md). Use a private Linux checkout with JDK 21, Maven wrappers, Python 3.10+, Docker Engine 25+, Compose 2.24+, Node from frontend/.nvmrc and npm 11. Reserve loopback ports 5173 and 8080.

## First run

```sh
./scripts/dev/start.sh --seed
./scripts/dev/status.sh
./scripts/dev/logs.sh order-service
./scripts/dev/stop.sh
```

Before stopping, open http://localhost:5173, register, create a CASH account, deposit simulated funds, place a BUY and cancel it. Compare available and blocked balances. Demo omits the engine. Seeding supplies instruments only.

On a **fresh disposable checkout and database**, use `./scripts/dev/start.sh --mode full --seed` for matching and settlement. Stop with the same stop command. Never activate workers against retained work as a smoke test. Follow [startup, resume and isolation](local-development.md). Use recovery fixtures for SELL inventory.

## Where to work

- **frontend/** holds React, Vitest and Playwright. Edit src for launcher hot reload. Inspect gateway responses without recording credentials. Follow the [manual UI workflow](../frontend/README.md) for standalone Vite.
- **services/** holds one Maven module per process. Stop Compose before IDE debugging. Use JDK 21, module working directories and private environment settings. Start User for migrations, then Account, Market Data, Portfolio, Order and Gateway. Keep workers disabled. Run `sh mvnw clean verify` in the changed module.
- **scripts/** contains CI, developer tooling, performance and deployment checks. **infrastructure/** holds Compose and Kubernetes configuration. **.github/workflows/** defines [required CI](ci.md). Review the current PR merge revision, migration checksums, coverage, security checks and both jobs before approval.

## Operator checklist

- For timeouts, check status, service health and [monitoring](observability.md). Use [runbooks](observability-runbooks.md) and [SLO definitions](observability-slos.md). Inspect outstanding claims and clearing before replay. Never edit balances to clear an alert.
- Follow [security operations](security-operations.md) for credential boundaries and rotation. Keep tokens out of Git, logs and screenshots. Follow [incident response](security-incident-response.md) for suspected exposure.
- Use [disposable Kind](kubernetes-deployment.md) only with dedicated local resources. For a [persistent lab](persistent-infrastructure.md), verify context and PVC identity, pause writers and follow the [backup drill](backup-restore.md). Restore into a fresh isolated target, compare all fingerprints and retain the original. A drill does not authorize promotion.
- Use the [release plan](release-management.md) for revision, image digest, migration compatibility and rollback review. Public deployment remains **NO-GO**. Prioritize service-specific SQL grants, independent encrypted backups and tested site recovery, then target TLS, CNI, broker and cache failure drills. Reassess [readiness](production-readiness.md) before any hosting decision.
