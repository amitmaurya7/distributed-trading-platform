# Security incident cards

Follow this common procedure **for every row**. SEV1 means possible unauthorized access, financial integrity loss or control-plane compromise. Page security, the incident commander and ledger owner immediately. SEV2 means degradation with intact boundaries. Page the service owner and escalate to SEV1 if integrity or confidentiality becomes uncertain.

1. Declare incident ID, UTC interval, owner, affected revisions and last known good state. Stop new risk at ingress and pause affected workers at durable boundaries. Fence stale writers. Do not discard committed work, drain blindly or enable discovery.
2. Preserve restricted, read-only copies of sanitized logs, correlation IDs, image digests, policy revisions, audit events, DB evidence, backup hashes, broker offsets and timestamps. Record collector and custody. No secrets, customer data or dumps in tickets. Avoid destructive cleanup.
3. With explicit authority isolate affected peers, revoke compromised credentials using [rotation order](security-operations.md) and verify old credentials fail. If exposure is ruled out, record why rotation was unnecessary. Perform the row-specific actions below. Rehearse recovery on an isolated copy first.
4. Reconcile balances, holds, trade quantities, clearing, payouts, claims, cancellations and audit IDs using [backup checks](backup-restore.md). Never edit balances, delete immutable receipts, reuse operation IDs for different terms, rewind Flyway or reset consumer groups. Escalate ambiguity to the ledger owner.
5. Require successful authenticated and rejected control requests, healthy peers, a clean financial comparison, stable error rates and alert delivery. Require recorded incident commander, security and ledger-owner approval before reopening. Recover outstanding work before separately authorizing new matching. Monitor the first recovery window and re-isolate on drift.

|Incident and detection|Severity|Contain and preserve|Recover and verify|
|---|---|---|---|
|Signing key disclosed or implausible JWT issuance|1|Close authenticated routes, isolate User, retain verification decisions and key version|Replace signing key, invalidate sessions, verify old token rejection and new login|
|Internal token disclosed or anomalous internal caller|1|Isolate receiver and caller, record operation IDs and denied routes|Rotate only affected scopes unless shared exposure, prove prior credentials fail and original claims resume once|
|Database credential use from unknown peer|1|Fence SQL traffic, preserve role grants and connection audit|Revoke affected role access and sessions under DBA approval, rotate pools, compare history and grants|
|Unexpected Secret read, exec or workload edit|1|Restrict actor and namespace, preserve audit identity and resource versions|Rebuild affected Pods from trusted inputs, rotate all readable secrets, recheck RBAC and negative path|
|TLS expiry alarm or handshake failures|2|Drain failing peer, retain chain fingerprints and clock evidence|Renew with overlap, verify SAN and expiry from a real client. Never disable verification|
|Unauthorized order, deposit or transfer|1|Block account and affected commands, retain authenticated subject and idempotency proof|Trace ownership and original request, independently review every effect, reopen only after denial tests|
|Duplicate settlement alert|1|Pause settlement and matching, preserve execution ID and four receipt stages|Compare clearing, ledgers, allocations and receipts. Resume only the proven next step with original ID|
|Cash, inventory or fill discrepancy|1|Freeze affected writers, preserve consistent snapshot and sequence positions|Reconcile at same cut, require reviewed forward correction and independent replay evidence|
|Flyway failure or checksum drift|2|Stop rollout, isolate migration owner, retain schema history and artifact IDs|Verify checksums and backup, rehearse forward fix, require new User revision and schema validation|
|PostgreSQL unavailable or disk full|2|Close writes, fence writer, record volume identity and storage telemetry|Restore capacity or recover separately, verify single writer, durable operations and TLS before reconnecting|
|Backup checksum or restore mismatch|2|Quarantine copy and destination, retain independent digest and access history|Escalate suspected tampering, rotate storage access, restore different verified copy, measure recovery gap|
|Kafka offset jump, DLQ burst or duplicate event|2|Pause impacted consumer and publisher, retain topic, partition, offsets and event IDs|Compare broker history with inbox/outbox, authorize bounded idempotent replay, verify counts and lag|
|Unexpected public Service or dashboard|1|Remove exposure under emergency approval, preserve reachability and access evidence|Revoke exposed credentials, recheck private routes and denial from independent client|
|Runtime image mismatch or malicious package|1|Quarantine workload and digest, preserve build record and runtime audit|Rebuild from reviewed dependencies, rotate readable secrets and verify clean scan and schema compatibility|
|CI runner, dependency or action compromise|1|Freeze promotions, isolate runner, retain workflow SHA, permissions, logs and hashes|Revoke runner access, rebuild on clean runner, review all derived artifacts and rerun full gates|

For node loss, target-specific access, restore or rollout, use the separately approved [release procedure](release-management.md). These cards grant no execution authority.
