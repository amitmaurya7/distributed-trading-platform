# Final simulator acceptance

Base reviewed for DTP-026 was `330a673c54a967378811e0f9d74a370f6b934862`. Generate the report for the checked-out PR head after CI finishes. This avoids hard-coding results for a different commit. GitHub tests the proposed merge with the event base. Check both SHAs again if main moves.

```sh
git rev-parse HEAD
gh api repos/{owner}/{repo}/pulls/38 --jq '[.head.sha,.base.sha,.html_url]'
gh run list --workflow dtp-ci.yml --event pull_request --commit "$(git rev-parse HEAD)"
# Substitute the latest run ID printed above.
python3 -B scripts/ci/acceptance.py RUN_ID
gh pr checks
```

The report prints the head, run URL and step results. PASS requires successful jobs and named steps. FAIL includes cancelled checks. NOT TESTED includes absent, pending and skipped steps. Either blocks sign-off. Check GitGuardian separately and Dependency Review on dependency changes. Review Java counts and JaCoCo in the run summary. A green recovery step proves all four scripts exited successfully because [the runner](../scripts/ci/recover.sh) stops on first failure. A failed group cannot certify individual scenarios.

## Evidence map

These are separate isolated journeys. Playwright uses the packaged gateway. The recovery harness calls real JVMs directly against temporary PostgreSQL 16 and injects faults. It seeds seller-owned shares, never trade outcomes.

| Scope | Evidence required for PASS |
|---|---|
| A–D | [Browser](../frontend/tests/browser.spec.ts) registers, logs in, creates CASH, funds, browses and reads a simulated quote. Partial recovery replays a 4000 deposit with identical body and key, expects 201 then 200 with the original receipt and one ledger credit even after later trading. |
| E–F | [Placement](../services/order-service/src/test/recovery.py) checks reservations and cancellation history. [Partial recovery](../services/order-service/src/test/partial_recovery.py) places opposing LIMITs on three instruments with ten real fixture shares each. |
| G–I | [Matching](../services/order-service/src/test/matching_recovery.py) and [settlement](../services/order-service/src/test/settlement_recovery.py) exercise retries. Partial recovery reconciles a 1000 BUY hold to 645 proceeds, 55 improvement and 300 released. Seven shares fill and three cancel. After the first four executions the buyer has 2655 available and zero blocked, seller 1345. |
| J–L | Check owner history, empty unrelated trade history, cross-owner 404, holdings and terminal quantities. Lose replies and restart workers. Compare six-execution snapshots including wallet, trades, orders, holdings, residual releases and outbox after replay. Finish with seven settled trades. |
| PostgreSQL | Cash plus clearing stays 4000 at checkpoints. Verify inventory totals, allocation identities, settlement progress and [integrity SQL](../scripts/deploy/integrity.sql). Reject negative balances, excess blocked shares, duplicate effects or unfinished financial work. Unpublished events are expected with relay off. |
| Operations | Launcher demo/full, telemetry with broker audit and performance smoke, eight image builds/scans, Kind and PVC restore. [Backup checks](backup-restore.md) compare outbox and audit identities using fingerprints. Audit restore fixtures are distinct from live consumer tests. |
| Security | Workflow policy and historical checksums, Java authorization tests, browser session checks, rendered policy tests, image scans and PR checks. |

## Reproduction

Use Ubuntu 24.04, Java 21, PostgreSQL 16 containers, Python 3 with assertions enabled, Node 24.22.3, npm 11 and Chromium. Use only disposable resources. From the repository root run the following for a manual regression when hosted evidence is unavailable.

```sh
python3 -B -m unittest discover -s scripts/ci
bash scripts/ci/verify.sh
python3 -B scripts/ci/report.py origin/main
(cd frontend && npm ci && npm run lint && npm run coverage && npm run build && npx --no-install playwright install --with-deps chromium && npm run e2e)
bash scripts/ci/recover.sh
```

With current jars, run only `python3 -B services/order-service/src/test/partial_recovery.py` for the extended case. Follow the [workflow](../.github/workflows/dtp-ci.yml) for exact launcher, telemetry and packaging commands. Do not publish raw harness output.

**NOT TESTED** by this acceptance scope are public ingress, real money, live feeds, sustained production capacity and site disaster recovery. **FAIL** for public release prerequisites remains documented in [readiness](production-readiness.md). Public deployment is **NO-GO** regardless of simulator checks.
