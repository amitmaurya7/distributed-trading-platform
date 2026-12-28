"""Conservative change classification and pre-build policy."""
import hashlib
import os
import re
import subprocess
from pathlib import Path

import yaml


def risk(paths):
    if not paths:
        return "HIGH"
    result = "LOW"
    for path in paths:
        if re.fullmatch(r"(README\.md|LICENSE|docs/.+\.md|services/[^/]+/[^/]+\.md)", path):
            continue
        if re.fullmatch(r"services/market-data-service/src/main/java/com/dtp/marketdataservice/"
                        r"dto/response/\w+\.java", path):
            result = "MEDIUM"
            continue
        return "HIGH"
    return result


def require(ok, reason):
    if not ok:
        raise SystemExit("::error::" + reason)


def workflow(data):
    require(isinstance(data, dict), "Invalid workflow")
    # YAML 1.1 parses unquoted on as True.
    events = data.get("on", data.get(True))
    require(events and "pull_request_target" not in events, "Unsafe event")
    require(data.get("permissions") == {"contents": "read"}, "Require contents read only")
    for job in data["jobs"].values():
        require("permissions" not in job and job.get("runs-on") == "ubuntu-24.04"
                and "continue-on-error" not in job, "Unsafe job")
        for step in job["steps"]:
            require("continue-on-error" not in step, "Unsafe step")
            action = step.get("uses")
            if action:
                require(re.fullmatch(r"actions/[a-z-]+@[0-9a-f]{40}", action), "Pin official actions by SHA")
                if action.startswith("actions/checkout@"):
                    require(step.get("with", {}).get("persist-credentials") is False, "Disable stored credentials")


def inspect_tree():
    for path in Path(".github/workflows").glob("*.y*ml"):
        content = path.read_text()
        workflow(yaml.safe_load(content))
        require(not re.search(r"secrets[.\[]|ACTIONS_ALLOW_UNSECURE_COMMANDS|TESTCONTAINERS_RYUK_DISABLED",
                              content, re.I), "Unsafe workflow environment")
    migration = Path("services/user-service/src/main/resources/db/migration")
    checksums = Path("scripts/ci/migrations.sha256").read_text().splitlines()
    require(len(checksums) == 12, "Missing migration baseline")
    for line in checksums:
        digest, filename = line.split()
        require(hashlib.sha256((migration / filename).read_bytes()).hexdigest() == digest,
                "Historical Flyway migration differs from main")
    for path in Path("services").glob("*-service/src/test/**/*.java"):
        for image in re.findall(r'new PostgreSQLContainer\((.*?)\)', path.read_text()):
            require(image == '"postgres:16"', "Review PostgreSQL Testcontainers image")
    harness = Path("services/order-service/src/test/recovery.py").read_text()
    require(all(word in harness for word in ('"postgres:16"', '"--tmpfs"', '"127.0.0.1::5432"', '"--rm"')),
            "Review recovery database isolation")


SECRET = re.compile(rb"-----BEGIN (?:[A-Z0-9]+ )*PRIVATE KEY-----|(?:gh[pousr]_|github_pat_)[\w]{30,}"
                    rb"|(?:AKIA|ASIA)[A-Z0-9]{16}|eyJ[\w-]{15,}\.[\w-]{15,}\.[\w-]{15,}"
                    rb"|(?i:(?:password|secret|api_key|token)\s*[:=]\s*[\"'][\w+/=-]{20,}[\"'])")


def scan():
    for raw in subprocess.check_output(["git", "ls-files", "-z"]).split(b"\0"):
        if not raw:
            continue
        path = Path(os.fsdecode(raw))
        require(not path.is_symlink(), "Review tracked symlink")
        require(path.name != ".env" and not path.name.endswith((".p12", ".key", ".jks")),
                "Potential credential file")
        require(not SECRET.search(path.read_bytes()), "Possible credential in tracked files. Inspect locally.")


def main():
    inspect_tree()
    scan()
    base = os.environ.get("BASE", "")
    paths = []
    if base and base != "0" * 40:
        require(re.fullmatch("[0-9a-f]{40}", base), "Invalid comparison SHA")
        names = subprocess.check_output(["git", "diff", "--no-renames", "--name-only", "-z", base, "HEAD"])
        paths = [os.fsdecode(p) for p in names.split(b"\0") if p]
        require(not any(re.fullmatch(r"services/user-service/src/main/resources/db/migration/V(?:[1-9]|1[01])__.*", p)
                        for p in paths), "Do not edit V1-V11, add a new migration")
        # V12 may first appear in this PR. Protect it on every subsequent comparison.
        v12 = "services/user-service/src/main/resources/db/migration/V12__transactional_outbox.sql"
        if v12 in paths:
            require(not subprocess.check_output(["git", "ls-tree", base, "--", v12]),
                    "V12 already exists on the base, add a new migration")
    else:
        base = ""
    level = risk(paths)
    dependencies = any(p.endswith(("pom.xml", ".gradle", "package-lock.json", "requirements.txt")) for p in paths)
    print(f"Risk {level}, {len(paths)} changed paths")
    with open(os.environ["GITHUB_OUTPUT"], "a") as output:
        print(f"risk={level}\nbase={base}\ndependencies={str(dependencies).lower()}", file=output)


if __name__ == "__main__":
    main()
