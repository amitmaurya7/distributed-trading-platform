# Simulated trading platform

```mermaid
flowchart LR
  React --> Gateway
  Gateway --> User & Account & Market & Order & Portfolio
  Order --> Account & Portfolio & Market
  Portfolio --> Account & Market
  Engine[Matching Engine] --> Order & Account & Portfolio
  User & Account & Market & Order & Portfolio & Engine --> PG[(PostgreSQL)]
  Market -. optional .-> Redis
  Engine -. relay .-> Kafka
  Kafka -. audit .-> Engine
```

Arrows show primary calls. Protected services also consult User for the current identity and account status. The [WebFlux gateway](../services/api-gateway/README.md) restricts methods, paths, origins and traffic. It forwards bearer credentials without holding a signing key. React keeps the session in memory. User verifies adaptive password hashes, issues JWTs and validates signature, issuer and lifetime. Resource services check ownership. Private HTTP calls use separate credentials for cash, shares, account lookup, matching and settlement. Never route internal paths through the public gateway.

## From intent to settlement

1. Account owns CASH accounts, wallet movements and cash reservations. Portfolio owns holdings, share holds and simulated valuations. Market Data reads the instrument catalog and stored quotes. Its optional [Redis cache](../services/market-data-service/README.md) can return stale public data. Order bypasses it for instrument validation.
2. Order records placement terms and a stable reservation reference before requesting cash at the BUY limit or owned SELL inventory. Reuse the client's idempotency key for the same intent. After uncertainty, recovery reconciles the same reference. Independent local commits span the workflow. No database lock is held across the HTTP round trip.
3. The [engine](../services/matching-engine-service/README.md) requests compatible crossing orders. Order locks and rechecks the pair, excludes self-trades and records a claim. The earlier order supplies the price. Partial mode permits unequal lots. The engine writes a trade under the execution UUID. Order confirms persisted evidence before settlement.
4. Settlement captures blocked cash, transfers shares, pays the seller and returns price improvement, records fills and finalizes using durable receipts. A claim reserves quantity before a fill becomes final. Cancellation competes under the order locks and releases only the unclaimed remainder. A partially cancelled order may still await settlement. Retry original identifiers after interruption.
5. Order serves owner-scoped order and trade history. Committed placement, cancellation, execution and settlement facts enter the [outbox](events.md) atomically with their changes. The engine's optional relay publishes at least once. The [audit consumer](trading-audit.md) persists inbox identity and projection before offset commit. Broker delivery can repeat even when economic effects occur once.

## Operating boundaries

User alone runs Flyway on the shared PostgreSQL 16 database. Preserve V1–V13 checksums. Coordinate additive changes across service-owned writes, evidence views, foreign keys and triggers. The shared schema and runtime privileges limit isolation.

[Compose](local-development.md) supports private development. [Eight images](containerization.md) package React and seven JVMs. [Kind](kubernetes-deployment.md) tests workload restrictions, service connectivity and restart. The [persistent lab](persistent-infrastructure.md) exercises PVC retention separately. Neither is a public hosting design.

[Observability](observability.md) connects Prometheus metrics and alerts with Grafana and Tempo traces. Correlate symptoms with database evidence before retries. Prices and cash are simulated, matching is asynchronous, and a stale quote or pending operation is possible. See the [public release blockers](production-readiness.md).
