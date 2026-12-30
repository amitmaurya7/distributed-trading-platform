# Container packaging

Use the [development launcher](local-development.md) for persistent local development. These images package the seven services and static dashboard for the [disposable cluster](kubernetes-deployment.md). They contain no database or developer state. No script pushes to a registry.

## Build and verify

Use a clean checkout on Linux amd64, BuildKit, Docker with a local Unix socket, Java 21 with keytool, Python 3.11+ with PyYAML, OpenSSL, curl and tar. Allow at least 25 GiB free for overlay storage, scanner databases and Kind. Docker vfs needs considerably more. Use a fresh directory for the checksum-pinned tools.

```sh
scripts/deploy/tools.sh /tmp/dtp-tools
export PATH="/tmp/dtp-tools:$PATH"
scripts/deploy/build.sh
python3 -B scripts/deploy/validate.py
trivy image --download-db-only --db-repository ghcr.io/aquasecurity/trivy-db:2
trivy image --download-java-db-only --java-db-repository ghcr.io/aquasecurity/trivy-java-db:1
python3 -B scripts/deploy/images.py
python3 -B scripts/deploy/smoke.py docker
```

Builds tag dtp/<module> with the full checked-out Git revision. The source, revision, version and title are OCI labels. Use an immutable registry digest in any future release. A local tag can be replaced and dirty files are not represented in HEAD. Build output is repeatable in inputs, not promised bit-identical. Maven and npm downloads require network access. Corporate CA bundle and Java trust store paths can be supplied together as BUILD_CA and BUILD_JKS, and a Maven settings path as BUILD_SETTINGS. BuildKit mounts them only for dependency resolution. BUILD_PROXY_HOST optionally maps an approved build proxy DNS name to its address. Never pass credentials as image arguments.

The Java Dockerfile uses the module's own Maven wrapper and a locked Maven cache. Tests run separately in CI. A pinned Temurin JRE receives one read-only jar. The runtime security stage applies two checksum-verified Ubuntu Noble amd64 shadow-utils fixes for CVE-2026-150246. Review those pins on each runtime refresh. The service parents use the gateway's Spring Boot 4.0.11 patch level for Tomcat, Netty and Spring fixes. Kafka clients use 4.2.2 and patched compression dependencies. No Java business logic changed.

Node 24.22.3 installs the lockfile, type-checks and builds the SPA. Only dist and nginx.conf enter the digest-pinned Chainguard Nginx runtime. It binds 8080, proxies the original API URI to one verified TLS server, passes only selected client headers, disables proxy retries, bounds bodies at 64 KiB and disables access logs. Versioned assets get immutable caching. HTML and API responses use no-store. The SPA uses same-origin /api/v1. Browser origin is restricted at the gateway to the documented loopback address. Do not expose this HTTP test entry publicly. Rate limits currently group requests from a shared proxy together.

Applications run as numeric UID/GID 10001 with no added capabilities and only /tmp writable. Java receives SIGTERM directly. Nginx uses SIGQUIT for graceful drain. The Docker check uses an isolated bridge, private temporary certificates, a tmpfs database and a loopback-only frontend. It starts even the dormant engine to check its image with workers disabled. It verifies TLS, rejects an incorrect hostname and exercises a registration, login, deposit replay, pending order, cancellation and wallet recovery. Only containers created by this run are removed. On abrupt termination inspect the exact resources before cleanup. Never prune Docker or remove developer volumes.

Trivy 0.69.3 checks every local application image for OS and library vulnerabilities and secrets. High and critical findings or detected secrets fail the image gate. Check the feed date, review lower severities and rescan before release. This does not certify the builder, cluster node or external databases. No source maps, runtime JWT keys or internal tokens are needed to build. Dockerfile-specific context allowlists exclude developer data. Never use real credentials for either smoke test.
