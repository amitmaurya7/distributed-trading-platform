# CI quality gates

Require **DTP Quality Gate** from GitHub Actions (workflow **DTP CI**). The single
Ubuntu 24.04 job has no path filters, job-level conditions, label opt-outs or
allowed failures. It tests the GitHub PR merge revision against the event's main
SHA, validates each main push against its before SHA, and supports **Actions →
DTP CI → Run workflow** for full recovery on demand. No merge queue is configured.
Feature pushes without a PR do not run another copy. New PR updates cancel older
runs for that PR. Manual reruns and main pushes have independent groups. Check
the latest head and base before approving. Cancelled runs are not passing evidence.

## Execution and cost

One runner reuses Maven dependencies and the same six packaged jars for all
recovery tests. Maven and npm dependency caches are enabled. Each project runs from its
own directory with the neighboring User Service migrations available. Keep all
seven projects in one checkout. Use Temurin 21, the Maven 3.9.16 wrappers via
`sh mvnw`, Python 3 with PyYAML for policy tests, Bash and Docker with a local
Linux daemon and Compose 2.24+. No pre-existing databases, Kafka, Redis, Compose
stack or repository credentials are needed. All runs also exercise the
[local launcher](local-development.md) with disposable infrastructure. The
launcher step has a 20-minute timeout and runs policy tests plus demo and full
financial scenarios. Coverage.py measures Python statement and branch coverage
together for stack.py and config.py independently of Java and frontend metrics. The clean build and recovery steps each have 30 minutes
within a 65-minute job. During development run focused tests, then use successful
CI on the unchanged revision for final review.

| Classification | Detection | Required verification |
| --- | --- | --- |
| LOW | Documentation and license allowlist | Policy, seven clean builds and coverage |
| MEDIUM | Independent market data response DTOs | Same as LOW |
| HIGH | Everything else, including unknown paths, service integration, financial code, migrations, security, tests, workflows and tooling | All above plus all four recovery suites |

Use MEDIUM for independent APIs and integrations during design. The automation
promotes them to HIGH unless explicitly allowlisted. Mixed changes use the
highest risk. Renames include the old and new paths. Empty comparisons and
manual runs are HIGH. An invalid comparison fails the job. Review any expansion
of the allowlist independently.

## Local reproduction

Run from the root with JAVA_HOME and PATH pointing to Java 21. Use an isolated
developer machine. Do not run fork code on a trusted server.

```bash
git fetch origin main
export BASE="$(git merge-base origin/main HEAD)"
GITHUB_OUTPUT=/dev/stdout python3 -B scripts/ci/check.py
python3 -B -m unittest discover -s scripts/ci
bash scripts/ci/verify.sh
python3 -B scripts/ci/report.py "$BASE"
bash scripts/ci/recover.sh
```

Diff coverage uses committed trees. Local unstaged edits are outside that diff.
CI injects JaCoCo 0.8.13 prepare-agent before verify and report after verify.
Surefire/Failsafe XML must be present with complete test counts, no failures,
errors or skips. The following floors use the passing 29bbefd baseline rounded
down to whole percentage points. Raise floors alongside new regression tests.
Investigate any decrease before accepting it.

| Service | Minimum tests | Line % | Branch % |
| --- | ---: | ---: | ---: |
| User | 55 | 98 | 91 |
| Account | 121 | 94 | 95 |
| Market data | 48 | 85 | 100 |
| Order | 122 | 97 | 98 |
| Matching engine | 15 | 97 | 96 |
| Portfolio | 29 | 94 | 99 |
| API Gateway | 30 | 90 | 90 |
| Weighted aggregate | 420 | 95 | 97 |

On push and PR events the gate intersects zero-context Git additions with each
JaCoCo source line in production Java. Both executable line and branch ratios
must reach 90% without rounding. Missing source mappings fail closed. No changed
executable lines or branches means N/A for that metric. Manual dispatch lacks
a PR base and checks overall floors only. SQL, Python and YAML are outside JaCoCo.

## Database and recovery

User Service owns Flyway. Checksums lock V1–V13. Add future migrations in new
files. Testcontainers exercises fresh PostgreSQL 16 with Hibernate validation.
Order MatchingMigrationTest covers historical rows and populated pending V10
claims. Matching Engine SettlementWorkerTest checks settled data across upgrade.
See the [partial fills matrix](../services/matching-engine-service/PARTIAL_FILLS.md).

Run a single suite via `python3 -B services/order-service/src/test/recovery.py`
or substitute the file below after packaging. The shared harness creates fresh
random test credentials and a postgres:16 tmpfs container with a loopback-only
random port per suite. Service JVMs bind ephemeral loopback ports and receive
a restricted environment. The runner limits JIT startup cost. Cleanup stops the
processes and disposable container on success or failure. A hard VM kill relies
on hosted runner disposal. Never substitute a persistent database.

| Script | Failure boundaries |
| --- | --- |
| recovery.py | Wallet and share reservations, cancellation and restart across five services |
| matching_recovery.py | Concurrent claims, stale discovery and replay |
| settlement_recovery.py | Lost acknowledgements, cash clearing, inventory and payout |
| partial_recovery.py | Multiple executions, residual releases, process kills and reconciliation |

## Security and diagnostics

Use a read-only token, no persisted Git credentials or secrets, and hosted runners.
Review official action updates and pin their release commits. Policy checks tracked
files for common credential patterns, validates workflow restrictions and checks
the current PostgreSQL image and isolation configuration. GitGuardian remains
independent. Pattern checks cannot identify every secret. PostgreSQL 16 tracks
patch releases and is not digest-pinned. Review changing image sources and keep
Testcontainers cleanup enabled. Dependency Review blocks high and critical new
vulnerabilities on PRs changing recognized dependency manifests. It requires the
GitHub dependency graph. Enable it under repository Settings → Security → Code
security if needed. A review error requires investigation, not an override.
This comparison is not a full historical or transitive vulnerability audit.

Inspect the first failed step and service group. Maven output can contain sensitive
properties, so CI publishes only stage and report counts. The three-day failure
artifact contains sanitized test suite names and counts, never raw XML. Reproduce
compiler, Flyway, container or test failures locally with `sh mvnw clean verify`
inside that service. Inspect target/surefire-reports, target/failsafe-reports and
target/site/jacoco/jacoco.xml locally. For coverage failures check missing mappings,
test discovery and uncovered branches. For recovery failures use the named script
and traceback line numbers. Never publish raw response bodies or environment dumps.

## Protect main after the first green run

1. In Settings → Rules → Rulesets open **Protect Main Branch**. Keep enforcement
   Active, target main, and the bypass list empty.
2. Keep Restrict deletions, Block force pushes and Require a pull request before
   merging enabled. Require one independent approval, dismiss stale approvals,
   require approval of the most recent reviewable push and resolve conversations.
3. Enable Require status checks to pass. Add **DTP Quality Gate**, select GitHub
   Actions as source, require the branch to be up to date and save. If missing,
   first run the workflow successfully and retry the check picker. Never mark
   a missing or cancelled result green.
4. Under Settings → General → Pull Requests keep auto-merge off. Require explicit
   owner approval before a manual squash merge. Verify that the latest PR SHA
   matches the reviewed revision, including changes to workflows and CI scripts.
   A PR can change its own workflow, so check names alone are insufficient.
5. Public repositories support rulesets on GitHub Free. If reviewer availability
   or plan permissions prevent enforcement, keep the PR open until a separate
   reviewer verifies the latest run and the owner approves. Manual review does
   not enforce a technical block. Use organization-required workflows where available.
