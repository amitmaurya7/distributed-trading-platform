# Simulator threat model

Protect identity, simulated cash and securities, immutable execution evidence, recovery copies and the release chain. Browser input is untrusted. Only the gateway routes public calls. Services authenticate again and resolve ownership. The shared database is authoritative. Treat CI, cluster administration and backup operators as separate privileged boundaries.

STRIDE codes mean spoofing, tampering, repudiation, information disclosure, denial of service and elevation. The last column answers whether the residual risk blocks public hosting. Evidence names refer to regression tests or explicit gaps, not certification.

|Threat and precondition|Boundary and impact|Control and verification|Missing control and residual risk|Block|
|---|---|---|---|---|
|S/D anonymous burst|Edge to authentication, CPU exhaustion|Closed routes, in-flight cap, GatewayTest throttle|Single proxy budget, distributed abuse protection absent|Yes|
|E malicious authenticated customer knows another ID|Service to ledger, theft|Backend ownership, settlement recovery negative reads and writes|Retest every new route, low residual|No|
|I compromised page or browser extension|Browser to bearer, session theft|Memory only, CSP, browser journey|Same-origin script can act as user, no public TLS edge|Yes|
|S copied valid JWT|Bearer to User, impersonation|HS256, bounded lifetime, current status, AuthenticationIntegrationTest|No individual token revocation while account active|Yes|
|S replayed service token|Worker to mutation, unauthorized operation|Purpose checks, settlement recovery and durable identities|Bearer replay can initiate fresh actions, no workload identity|Yes|
|E compromised Pod|Process to DB and peers, financial tampering|Non-root, seccomp, read-only, validate.py|Shared DML scope, no independent workload authorization|Yes|
|I Secret read permission leaked|Control plane to workload, credential theft|Recipient checks in manifest tests|Real encryption, audit and RBAC unverified|Yes|
|E incorrect network policy or CNI|Namespace lateral movement|Exact peer graph and Kind probes|Need controlled packet denial evidence on target|Yes|
|T compromised build dependency|CI to image, arbitrary build code|Pinned actions/tools, dependency review and runtime scans|No isolated trusted builder attestation|Yes|
|T substituted artifact|Image to runtime, code execution|Local IDs, revision checks in release.py|No signed registry digest admission|Yes|
|E stolen DB login|SQL to ledger, cross-service changes|SCRAM, verified TLS, disposable role tests|No complete per-service grants or retained volume upgrade|Yes|
|I/T stolen or changed dump|Backup to restore, disclosure or poisoning|Private permissions, checksum, isolated restore tests|Same-store hashes lack authenticity, external key custody untested|Yes|
|D operator selects wrong target|Release to storage, loss of history|PVC UID guard, no live restore input, policy tests|Require protected approval and independently retained copies|Yes|
|D interrupted rotation|Trust bundle to peers, recovery stalls|TLS rotation tests and restart suites|Live multi-service rotation not proven|Yes|
|T/R compromised financial worker|Claim to payout, fraud or delayed recovery|Receipt constraints, idempotency and four recovery suites|No independent runtime attestation or operator audit sink|Yes|

No production access, public attack testing or real money is in scope. Reassess before changing the route graph, storage owner, worker concurrency or key distribution.
