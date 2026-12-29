#!/usr/bin/env bash
# Run from the repository root. Keep raw Maven/JVM output off the Actions log.
set -euo pipefail
umask 077
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
plugin=org.jacoco:jacoco-maven-plugin:0.8.13
docker info --format 'Docker {{.ServerVersion}}'
for service in user account market-data order matching-engine portfolio api-gateway; do
    module="$service-service"
    if [[ "$service" == api-gateway ]]; then module="$service"; fi
    echo "::group::Verify $module"
    trap 'echo "::error::$module verification failed"; python3 scripts/ci/report.py failure "$service" "$tmp/build"; exit 1' ERR
    (
        cd "services/$module"
        sh mvnw -v >"$tmp/version"
        grep '^Apache Maven ' "$tmp/version"
        grep '^Java version: 21[.,]' "$tmp/version"
        sh mvnw -B -ntp clean "$plugin:prepare-agent" verify "$plugin:report"
        test -s target/site/jacoco/jacoco.xml
        test -f target/*.jar
    ) >"$tmp/build" 2>&1
    trap - ERR
    grep -E '^(Apache Maven |Java version: |\[INFO\] (Tests run: .*Skipped: [0-9]+$|BUILD SUCCESS))' "$tmp/build"
    echo "::endgroup::"
done
