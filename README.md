# Distributed Trading Platform

[Architecture](docs/final-architecture.md) · [Acceptance evidence](docs/final-acceptance.md) · [Maintainer handover](docs/project-handover.md) · [Security operations](docs/security-operations.md) · [Public readiness](docs/production-readiness.md)

See [CI quality gates and troubleshooting](docs/ci.md) for required verification.

## Local quick start

With JDK 21, Node from `frontend/.nvmrc`, npm 11, Python 3.10+ and Docker Engine 25+ with Compose 2.24+, run:

```sh
./scripts/dev/start.sh --seed
./scripts/dev/status.sh
# Open http://localhost:5173 and create a profile.
./scripts/dev/stop.sh
```

Seeding is optional. Demo orders remain pending until cancelled or matched in full mode.
See [local development](docs/local-development.md) for prerequisites, persistence, logs, IDE use and worker activation.

For local metrics, traces, dashboards and alerts, see [observability](docs/observability.md) and the [operator runbooks](docs/observability-runbooks.md).

For disposable load tests, financial races and controlled dependency outages, see the [performance lab](performance/README.md) and [measured results](docs/performance-results.md).

Build local images with `scripts/deploy/build.sh`. See [container verification](docs/containerization.md) and [disposable Kubernetes setup](docs/kubernetes-deployment.md) before running `python3 -B scripts/deploy/smoke.py kind`. No images are published.

## Overview

Distributed Trading Platform is a microservices-based trading application designed to simulate real-world order processing, trade execution, portfolio management, and market data handling using modern distributed system principles.

## Prerequisites

* Docker Desktop
* Git
* Java 21 (for future development)
* IntelliJ IDEA

## Local Infrastructure Setup

The project uses Docker Compose to provision local infrastructure services.

### Services

| Service    | Port |
| ---------- | ---- |
| PostgreSQL | 5432 |
| Zookeeper  | 2181 |
| Kafka      | 9092 |
| Redis      | 6379 |

### Start Infrastructure

```bash
docker compose up -d
```

### Verify Running Containers

```bash
docker ps
```

### Stop Infrastructure

```bash
docker compose stop
```

### Remove Infrastructure

```bash
docker compose down
```

## Service Verification

### PostgreSQL

```bash
docker exec dtp-postgres psql -U admin -d trading_db -c "SELECT current_database();"
```

### Redis

```bash
docker exec dtp-redis redis-cli ping
```

Expected Output:

```text
PONG
```

### Kafka

List Topics:

```bash
docker exec -it dtp-kafka kafka-topics --list --bootstrap-server localhost:9092
```

## Project Structure

```text
distributed-trading-platform/
├── docs/
├── docker-compose.yml
├── README.md
└── .gitignore 