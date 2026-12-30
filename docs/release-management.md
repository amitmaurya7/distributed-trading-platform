# Controlled lab releases

Keep merge, registry publication, persistent deployment, financial activation, database restore and public launch as six separate approvals. CI has read access and exercises disposable resources only. No deployment workflow exists. Future execution requires a protected environment with independently reviewed immutable inventory and explicit target approval. Never promote a PR build automatically.

## Prepare without applying

Use the [lab prerequisites](persistent-infrastructure.md), a clean reviewed checkout, authenticated read-only gh, current Trivy databases and the eight images from scripts/deploy/build.sh. Validate runs without an environment. Inventory verifies local amd64 config digests and OCI revision, title and source. The SHA tag only locates the image. Keep the build run URL and verified digests in an access-controlled external record. Local Docker config digests bind configuration and layer hashes. They are not registry manifest digests or signed attestations. A future authorized registry release must verify provenance and signatures, resolve platform manifest digests independently and reference repository@sha256 values for both init and application images.

```sh
python3 -B scripts/deploy/release.py validate
python3 -B scripts/deploy/release.py inventory
python3 -B scripts/deploy/release.py plan --context "$LAB_CONTEXT" --uid "$PVC_UID" \
  --backup "$CHOSEN_ARCHIVE_DIRECTORY" --previous "$VERIFIED_PREVIOUS_INVENTORY"
```

Use the last independently verified plan JSON as the prior inventory, retained outside Git. The initial baseline requires manual inventory approval. Record namespace, revision, schema map and localConfigDigests. No bypass for an absent baseline. The planner requires green regression, packaging, aggregate and GitGuardian checks at HEAD, verifies storage and a matching backup under 24 hours old, rejects outstanding operations and reruns runtime scans. A failed or interrupted command confers no approval. Discard partial output. The plan grants no authority and contains no credential values. Recheck live image IDs, storage identity, certificate validity and disabled workers immediately before execution. Never treat a rebuilt tag as the reviewed artifact.

## Reviewed sequence

1. Record previous verified images and configuration. Use the [backup procedure](backup-restore.md). Close order entry and drain all writers. Verify health and errors in [operator dashboards](observability.md), wallet recovery age, claims, pending trades, clearing and outbox counts via read-only SQL, backup age, certificate expiry, most recent successful drill and service revision. Establish a baseline. Investigate increasing lag or unsettled money before proceeding.
2. Verify postgres-0 readiness, expected PVC UID and server TLS. Inspect flyway_schema_history in installed order. Stop on failed, unexpected or altered entries. The planner accepts the same schema only. For future changes require a reviewed expand/contract compatibility matrix and separate migration plan. Never edit historical scripts, run Hibernate updates or manually revert history.
3. Start exactly one new User Service. Confirm rollout status, observed generation, new Pod image ID versus inventory, authenticated TLS and successful Flyway history including checksums for the planned revision. User alone migrates. Old health and init-container success are insufficient.
4. Advance Account, Market Data, Portfolio, Order, API Gateway then frontend. At each step verify the planned revision, rollout status, health, errors and database evidence. Stop on timeout or mismatch. Check GET /api/v1/instruments through the web proxy and compare a known result. Recheck ownership and balances read-only. Record successful inventory and timestamps.
5. Leave Matching at zero and settlement, partial discovery, audit, outbox and cache off. With separate activation approval reconcile existing work first, then recover outstanding settlements before new discovery. Verify every singleton worker independently. Preserve group offsets and event identities. Reopen writes only after operator signoff.

## Failure and rollback

Freeze discovery and traffic on unexplained drift. Preserve orders, claims, holds, execution receipts, idempotency keys, inbox/outbox IDs and consumer offsets. For the same compatible schema use the previous verified image IDs with reviewed configuration in the same dependency order. Repeat all health, gateway and financial checks. Do not restart matching automatically. If incompatible, stop for forward recovery with a new reviewed revision. Application rollback cannot undo migrations. Never replace newer trades with an older backup. If the database itself is lost, invoke the separate recovery process.

## Security evidence

Inventory emits a sanitized JSON build manifest containing the checked-out revision, local config IDs, platform and SHA-256 hashes of both Dockerfiles, seven POMs, the frontend lockfile and build script. It is an input inventory, not a complete dependency SBOM or signature. Require the [readiness scorecard](production-readiness.md) and a separate target review. Include the migration-login Secret version in the restricted operator record. Never put values into a plan. Rehearse the new database role model on a copy before upgrading an old volume. A missing role, failed negative test or unknown rollback compatibility stops release.
