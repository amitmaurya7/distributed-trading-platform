# Security operations for the private simulator

Use with the [threat model](security-threat-model.md), [incident cards](security-incident-response.md) and [readiness decision](production-readiness.md). These procedures require separate operator approval. No command below changes retained infrastructure.

## Request and financial boundaries

The packaged browser uses same-origin Nginx. Keep VITE_GATEWAY_ORIGIN unset for that build. Its only API upstream is a fixed, hostname-verified HTTPS gateway. Nginx accepts the lab hostnames for content and API requests and leaves kubelet health independent of Host. Browser credentials stay in memory. Refresh discards the session. Same-origin script execution or an extension can still steal credentials. CSP restricts scripts, connections, forms and frames. Inline styles remain enabled. No HSTS on loopback HTTP. Before public use require HTTPS, approved hosts and redirect rules, then evaluate HSTS including subdomain ownership.

Gateway matches raw method and path, filters request and response headers and accepts a single JWT-shaped bearer on protected routes. It cannot validate ownership. Keep forwarded processing off and the trusted proxy list empty unless an authenticated last hop overwrites client identity. Only that exact IP may supply one literal address. Require strict framing rejection at every approved HTTP edge. The application sees decoded requests and cannot reconstruct wire framing. Do not infer request-smuggling protection from MVC tests.

Current minute budgets per hashed client slot are 20 auth, 60 writes, 300 reads and 600 market requests. Slots can collide. Nginx traffic shares a budget without trusted client identity. The in-flight limit is 128, body limit 64 KiB and upstream deadline 12 seconds. Never retry a write with a fresh key after timeout. Compare gateway 429/503/504, pool wait, CPU and auth latency with DTP-022. Its mixed p95 exceeded two seconds and its low-load samples do not size production. Before public exposure require bounded pre-auth load tests, per-account and network abuse controls, distributed limits and verified overload recovery. Do not reduce password work factors.

User verifies HS256 using a random key of at least 32 bytes, issuer, positive subject, token ID, issuance and expiry. Default lifetime 900 seconds, maximum 3600. Current user status is checked on authenticated calls. Account, Portfolio and Order independently enforce customer scope. Use internal bearer credentials only on designated internal endpoints. Preserve reservation IDs, original idempotency keys, immutable receipts and retry deadlines across incidents. Quiesce workers before changing trust. Never turn on discovery as part of a restart.

## Credential change checklist

1. Record incident/change ID, approvers, consumers, credential version identifiers, expiry, rollback boundary, backup and aggregate pending counts. Use an encrypted operator store and distinct random credentials. Never display Secret contents or copy keys to tickets, terminal history or CI.
2. Drain traffic and affected senders, pause discovery and settlement at durable boundaries. Record claims, blocked cash, inventory, receipts and outbox/inbox state. Keep the database fenced from other writers. There is no dual-bearer grace period.
3. For JWT compromise isolate User first, replace jwt only there and restart. Confirm the retired token fails, sign in again and verify account status. Revoke by blocking affected accounts as authorized. Invalidate all sessions when rotating the single key. For internal tokens roll receivers before callers while requests are stopped.

|Secret|Environment key|Receiver|Caller|
|---|---|---|---|
|cash|ORDER_RESERVATION_TOKEN|Account|Order|
|shares|ORDER_SHARE_TOKEN|Portfolio|Order|
|eligibility|PORTFOLIO_ACCOUNT_TOKEN|Account|Portfolio|
|matching|MATCHING_TOKEN|Order|Matching|
|settlement|SETTLEMENT_TOKEN|Account, Portfolio, Order|Matching|

4. Confirm old and cross-purpose credentials fail, new ones reach only their intended paths, and existing claims converge using original IDs. If interrupted keep callers stopped and finish forward rotation. Never restore compromised keys. Resume existing work under independent authorization before new discovery. Observe duplicate effects and obtain operator signoff.
5. For database credentials drain pools and change role passwords securely in PostgreSQL and the corresponding Secret together. Updating bootstrap variables cannot rotate a role. Reconnect, verify TLS and permissions and retire prior versions. For leaked Pod credentials also isolate the Pod and investigate every readable Secret.

## Certificates

Inventory expiry daily and alert at 30 days for retained certificates. Check SANs for short service and namespace DNS, server purpose, key pairing and complete chains. Generate replacement keys outside the cluster in approved custody. First distribute both roots to JVM JKS and PEM stores including PostgreSQL clients and Nginx. Restart clients, test both chains and fail on missing trust. Then replace one server pair at a time, verify new connections and certificate dates, and expire old connections. Remove old roots only after all peers pass. Before retirement a still-trusted, uncompromised old leaf can be restored. After compromise isolate, replace and remove trust under incident authority. The offline certificate drill uses two temporary CAs and simulated verification time. It does not test live cluster renewal.

## Privileges and evidence

Application Pods have no API requirement. Deny role bindings, token mounts, arbitrary debug/exec, workload patching, unapproved images and cross-namespace access. Separate namespace readers with get/list on workload status from time-bound rollout operators and recovery operators. No general Secret read or cluster-admin. Require audited break-glass exec because a database shell can assume maintenance identities. Verify encryption at rest, audit retention, Pod Security and actual CNI behavior on the intended cluster.

Fresh persistent labs separate postgres administration, dtp migration ownership and dtp_app runtime DML. See [database contract](persistent-infrastructure.md). Shared DML still spans business domains. Before hosting use per-service grants, a read-only backup and monitoring identity, and a separate migration process. Rehearse on an independently restored copy first.

Log route groups, status, bounded correlation IDs, revision and aggregate metrics only. Never log authorization, request bodies, email, ledger values, passwords, keys, bind parameters, backup data or full trace baggage. Keep SQL detail and wire logging off. Restrict audit records separately. Check application logs for disposable markers, then inspect telemetry export policy. CI scans check dependencies and image contents, with no publishing. Retain sanitized build metadata and review scan dates. Require signed provenance, digest admission, fresh scans and independent approval for any future promotion.
