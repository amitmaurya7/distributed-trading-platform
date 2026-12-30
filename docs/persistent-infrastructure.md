# Private persistence lab

Use the [disposable installation prerequisites](kubernetes-deployment.md) on a dedicated Linux amd64 Docker host with delegated cgroups, Python 3.11+, PyYAML, openssl and keytool. From a clean feature checkout build the eight images as described in [containerization](containerization.md). Run from the repository root.

```sh
python3 -B scripts/deploy/release.py validate
python3 -B -m unittest discover -s scripts/deploy
python3 -Bu scripts/deploy/smoke.py persistent
```

Only the last command creates resources. It uses a fresh random Kind cluster and private kubeconfig, temporary CA and simulated data. It deletes its own cluster including disposable storage. Never point it at a retained environment. After interruption identify the exact random cluster, restore network and container IDs before manual cleanup. Never prune other projects. See [recovery](backup-restore.md) and [release control](release-management.md).

## Storage contract

The persistent-lab overlay inherits the hardened base in dtp-persistent. The disposable dtp-lab remains separate. The headless internal postgres Service selects postgres-0 alone. PostgreSQL 16 runs as 999 with fsGroup 999 and a read-only root, one CPU and 512 MiB maximum, bounded scratch and 90 seconds to stop. Wait for startup and readiness, SQL connectivity and TLS. OnDelete requires deliberate Pod replacement after review. Never force delete or start a second writer. Verify the previous process is fenced before reattachment.

The StatefulSet requests data-postgres-0, 5 GiB ReadWriteOnce, standard class, mounted at /data with PGDATA /data/pg. For another class change the claim template and validation policy together **before** provisioning. Require encrypted block storage, tested fsGroup support and Retain PV reclaim policy for durable use. Kind local-path is node-bound and disposable. The StatefulSet retains claims on scale-down and deletion. Namespace, PVC, node or cluster destruction can still lose data. Deny those deletes through RBAC. Record namespace, claim UID, volume name, database name dtp and storage owner outside the cluster. An unexpected identity, missing PG_VERSION or mount permissions failure requires investigation. Never reinitialize or use recursive permission changes on unknown data.

Fresh initialization is disabled. Only bootstrap an explicitly approved new, empty volume in a dedicated namespace with no prior claim. The disposable smoke sets ALLOW_INIT=yes once, then restores no in the template before replacement. Never keep bootstrap enabled in the retained specification. For normal operations reconcile storage identity before starting any Pod. PostgreSQL owns shutdown and recovery. Monitor capacity, fsync latency and recovery logs. One writer has downtime during replacement and cannot survive loss of its volume unaided.

## Trust and access

Provide [existing Secret mappings](kubernetes-deployment.md), db-login with DB_USERNAME=dtp and random DB_PASSWORD, separate postgres-admin with POSTGRES_PASSWORD for initial provisioning only, and postgres-tls with tls.crt and tls.key. The application login owns dtp without superuser privileges. The services still share that role. Split schema and DML privileges before shared use. Only local Unix sockets are trusted, so restrict exec, debug, Secret read, workload mutation and port forwarding to approved operators. No application requires Kubernetes API credentials. Encrypt Secrets in etcd. Require encrypted host storage for the lab.

PostgreSQL accepts only hostssl dtp connections as dtp with SCRAM. Clients require verify-full against /trust/ca.crt. Issue DNS SANs for postgres and postgres.dtp-persistent.svc and corresponding service names for Java. Test expiry with openssl x509 -checkend 604800 -noout -in leaf.crt and verify the chain and hostname with openssl verify -verify_hostname postgres -CAfile ca.crt leaf.crt. Drill leaves last one day and must have an hour left. For rotation distribute overlapping roots to PEM and JKS stores, restart clients, replace leaf/key pairs, restart servers one at a time, verify actual connections and remove the prior root last. Update database passwords with a coordinated role change and Secret rollout during a maintenance window. Changing bootstrap variables alone does nothing on existing volumes. For single-key JWT rotation drain traffic, rotate User signing material and require reauthentication. Rotate each internal token only across its mapped peers with callers drained until both ends agree. Never log values.

Use default deny and the existing explicit DNS and service graph. No public routes. A successful gateway request and a failed User-to-gateway curl are diagnostics only. Require an enforcing CNI, a positive control with the same trust and DNS and packet-denial evidence before shared use. Treat any open path as a blocker.

Kafka, Redis and matching stay off. Before enabling Kafka require replicated persistent broker logs, TLS, per-topic ACLs, reviewed retention and partitions, preserved consumer group offsets, monitored lag, publisher retries and DLQ triage. Reconcile outbox IDs with broker and audit inbox before idempotent replay. Never silently rewind groups. Require authenticated TLS Redis with eviction and memory alarms, test restart and database fallback. Use [observability](observability.md) for broker errors, cache fallback, service saturation and request failures. Real hosting additionally needs managed keys, private networking, audited operator roles, independent encrypted backups, tested failover, capacity testing and separate approvals.
