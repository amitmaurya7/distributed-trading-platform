# DTP-022 measurements

[Runbook and commands](../performance/README.md) · [Baseline data](../performance/reports/baseline-summary.json)

The benchmark used the DTP-022 working tree based on 485b73d. Timestamps use the test machine's UTC clock. The Linux runner reported four CPU equivalents and 32 GiB under cgroup v2. These are runner limits, not guaranteed dedicated capacity. Java 21.0.13.1 ran with 300 MiB maximum heap per application, tier-one JIT and DTP-021 instrumentation. Each monitoring container requested 512 MiB. The demo used six services, PostgreSQL 16.16 on tmpfs, six seeded instruments, Redis caching enabled and no matching or audit workers. No historical migrations changed.

## Two-client demo

Command run from the repository root with a clean application build.

```sh
./scripts/performance/run.sh --profile baseline
```

Two instrument probes took 735.40 and 21.86 ms before measurement. This difference includes lazy startup. It does not isolate cache benefit. k6 v1.2.3 then ran two rounds. The separate authenticated sequence used new connections and included SQL checks in its elapsed time.

| Phase | Requests | Seconds | Requests/s | p50 ms | p95 ms | p99 ms | Max ms |
|---|---:|---:|---:|---:|---:|---:|---:|
| Market 1 | 40 | 0.637 | 62.79 | 18.18 | 105.09 | 143.43 | 148.25 |
| Market 2 | 40 | 0.416 | 96.15 | 18.19 | 30.38 | 56.70 | 60.73 |
| Serial workflow | 20 | 9.349 | 2.14 | 60.48 | 2363.36 | 3340.73 | 3340.73 |

98 successes, one expected 401 and one insufficient-funds 409. No 429, unexpected responses, timeouts or transport failures. Account read p95 was 63.11 ms. The single created BUY took 1138.03 ms. One accepted order over the serial phase gives 0.107 orders/s. All three low-load targets passed. The mixed workflow exceeded two seconds at p95. The slowest requests were first registration and login. Separate startup, adaptive hashing and steady-state authentication in a longer follow-up without reducing password protection.

A separate six-pair curl diagnostic ran during the serial phase. Direct median was 8.30 ms and gateway median 16.66 ms. The difference is a noisy estimate including scheduling. Subsequent runs place the diagnostic after the serial phase. The 128-request gateway limit was never approached. Pending connection metrics were absent.

Prometheus recent peaks included startup. Gateway CPU reached 3.18% and heap 60.47 MiB. Order CPU peaked at 27.20%. The highest observed heap was Market Data at 142.48 MiB. Cumulative observed JVM GC pause totals ranged from 19 to 53 ms. No pool saturation was sampled. PostgreSQL had up to 50 connections with zero active or lock-waiting sessions caught by the sampler. Short operations can fall between probes. Placement insert took 1.46 ms. Recovery selection used an index scan under LockRows and Limit. Redis reported 46 hits and two misses including diagnostic reads.

These samples do not establish sustained capacity. A separate first-use eight-request full-mode probe during startup missed the 500 ms market target at 1107 ms p95. Repeating after startup gave 37.63 ms. That configuration is not the demo baseline. No larger client counts were exercised.

## Full simulation

The full profiles each started an independent seven-service Compose stack with fresh tmpfs and six instruments. For these targeted reruns a local build helper copied existing packaged jars and the checksum-verified Java agent into fresh directories. The committed runner builds from source by default. Kafka publication, matching, partial fills, settlement and the audit consumer were enabled.

The concurrency run made 59 requests in 35.20 seconds (1.68/s including waits). Latency p50/p95/p99 was 85.86/2086.50/3309.17 ms. There were 47 successes, one expected 401, eight expected 409s and three 503s while concurrent duplicate requests saw an unresolved BUY. Same-key replay returned one durable order. No 429 or transport failure occurred. Both four-way identical wallet operations produced one transaction each. One of two competing withdrawals succeeded. One of four BUYs and one of four SELLs won their respective scarce resource. The cancellation race left no excess hold.

11 accepted orders over the scenario gave 0.313/s. Three completed trades over the settlement subphase gave 0.193/s. These denominators differ. Execution to settlement took 1839.97, 2139.13 and 2308.21 ms. Three shares and 300 simulated cash units changed owners with matching capture, transfer, payout and fill receipts. A partially filled order cancelled only its remainder. All 24 events reached audit with zero final reported offset lag.

Sampled PostgreSQL peaks were 61 connections, two active and zero lock waiters. Maxima in ms were 0.38 wallet update, 0.26 holding update, 2.30 placement insert, 4.28 claim family and 2.25 ledger family. The broad retry family reached 307.37 ms. EXPLAIN showed an index scan for the due-placement selector. That plan alone cannot attribute the peak. Separate statement-level lock timing from execution before optimizing. Redis recorded zero key hits or misses in this run, so it supplies no cache performance evidence.

## Fault run

The final run verified suspension before each operation, including the PostgreSQL parent and existing sessions. An earlier attempt failed the parent check and was discarded. The runner now checks actual Redis hits before and after suspension. It verified the TCS response during fallback and recorded three hits and one miss overall.

49 calls took 143.77 s including recovery (0.341/s). Latency p50/p95/p99 was 62.70/3258.32/12031.38 ms. There were 42 successes, one 401, one 409, two 504s during upstream stalls, two 503s on uncertain reservations and one intentionally discarded deposit acknowledgement. Replay returned the durable outcome without a second credit. No throttles, network failures or client timeouts occurred.

| Restored dependency or operation | Seconds to verified result |
|---|---:|
| PostgreSQL read | 0.29 |
| Account read | 0.30 |
| Redis hit | 2.32 |
| BUY reservation and release | 37.60 |
| SELL reservation and release | 35.19 |
| Tempo outage wallet check | 0.65 |
| Prometheus outage wallet check | 0.45 |
| Kafka publication and audit | 5.09 |

These times include polling and assertions. Telemetry rows measure verified wallet state after restoration, not exporter readiness. Eight outbox events reached durable audit with zero final offset lag. Reservations had no residual blocks. The 30-second retry interval and 10-second recovery polling cadence are consistent with the longer reservation times. Measure the distribution over more retries before adjusting policy.
