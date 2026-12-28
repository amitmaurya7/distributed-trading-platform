#!/usr/bin/env bash
set -euo pipefail
umask 077
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
# The isolation harness only forwards PATH, HOME and JAVA_HOME to its JVMs.
# Limit JIT work in short-lived processes, including fault-injected restarts.
cat >"$tmp/java" <<'JAVA'
#!/bin/sh
exec "$JAVA_HOME/bin/java" -XX:TieredStopAtLevel=1 "$@"
JAVA
chmod 700 "$tmp/java"
export PATH="$tmp:$PATH"
for suite in recovery matching_recovery settlement_recovery partial_recovery; do
    echo "::group::$suite"
    start=$SECONDS
    if ! python3 -B "services/order-service/src/test/$suite.py" >"$tmp/output" 2>&1; then
        echo "::error::$suite failed. Reproduce locally with python3 -B services/order-service/src/test/$suite.py"
        # Traceback source lines and response bodies can contain credentials.
        grep -oE 'File "[^"]*/[a-z_]*recovery.py", line [0-9]+' "$tmp/output" | tail -6
        exit 1
    fi
    echo "$suite passed in $((SECONDS - start))s"
    echo "::endgroup::"
done
