"""Read-only release planning. No apply, deploy, publishing or worker activation."""

import argparse, hashlib, json, re, sys, time
from pathlib import Path
from persistent import validate
from recovery import NS, CLAIM, schema, require, check, source, evidence, local_only
from smoke import run
from validate import ROOT, APPS, REV, TOKENS, USER, ACCOUNT, MARKET, PORTFOLIO, ORDER, GATEWAY, WEB, ENGINE

REPO = "amitmaurya7/distributed-trading-platform"
SEQUENCE = [
    "postgres",
    USER,
    "verify revision and Flyway",
    ACCOUNT,
    MARKET,
    PORTFOLIO,
    ORDER,
    GATEWAY,
    WEB,
    "gateway catalog probe",
]


def identities(images):
    require(
        set(images) == set(APPS)
        and len(set(images.values())) == 8
        and all(re.fullmatch("sha256:[0-9a-f]{64}", d) for d in images.values()),
        "Incomplete image identities",
    )
    return images


def inventory():
    local_only()
    images = {}
    for name in APPS:
        (meta,) = json.loads(run("docker", "image", "inspect", f"dtp/{name}:{REV}"))
        labels = meta["Config"]["Labels"]
        require(
            labels["org.opencontainers.image.revision"] == REV
            and labels["org.opencontainers.image.title"] == name
            and labels["org.opencontainers.image.source"] == "https://github.com/" + REPO
            and meta["Architecture"] == "amd64",
            "Build mismatch",
        )
        images[name] = meta["Id"]
    return identities(images)


def checks():
    result = json.loads(run("gh", "api", f"repos/{REPO}/commits/{REV}/check-runs"))
    jobs = {j["name"]: j for j in result["check_runs"] if j["head_sha"] == REV}
    for name in [
        "DTP regression",
        "Disposable container and Kubernetes checks",
        "DTP Quality Gate",
        "GitGuardian Security Checks",
    ]:
        require(
            name in jobs and jobs[name]["conclusion"] == "success", "Missing successful CI/security check"
        )
    url = jobs["DTP Quality Gate"]["html_url"]
    require(
        re.fullmatch("https://github[.]com/" + REPO + "/actions/runs/[0-9]+/job/[0-9]+", url),
        "Unexpected CI source",
    )
    return url


def rollback(prior):
    require(
        prior["schema"] == schema()
        and prior["namespace"] == NS
        and re.fullmatch("[a-f0-9]{40}", prior["revision"]),
        "Forward fix required",
    )
    return identities(prior["localConfigDigests"])


def plan(images, ci, previous=None):
    return dict(
        mode="DRY_RUN",
        version="git-" + REV,
        revision=REV,
        namespace=NS,
        claim=CLAIM,
        localConfigDigests=identities(images),
        previous=rollback(previous) if previous else None,
        schema=schema(),
        ci=ci,
        build="scripts/deploy/build.sh linux/amd64",
        order=SEQUENCE,
        configuration=sorted(
            [
                *TOKENS,
                "postgres-admin",
                "db-login",
                "migration-login",
                "service-trust",
                "postgres-tls",
                *[n + "-tls" for n in APPS if n != WEB],
            ]
        ),
        disabled=[ENGINE, "settlement", "kafka", "redis"],
        authorized=False,
    )


def build_manifest(images):
    inputs = [
        "infrastructure/images/java.Dockerfile",
        "infrastructure/images/web.Dockerfile",
        "frontend/package-lock.json",
        "scripts/deploy/build.sh",
    ]
    inputs.extend(f"services/{name}/pom.xml" for name in APPS if name != WEB)
    return dict(
        revision=REV,
        platform="linux/amd64",
        localConfigDigests=identities(images),
        inputSha256={path: hashlib.sha256((ROOT / path).read_bytes()).hexdigest() for path in inputs},
    )


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=["validate", "inventory", "plan"])
    parser.add_argument("--context")
    parser.add_argument("--uid")
    parser.add_argument("--backup", type=Path)
    parser.add_argument("--previous", type=Path)
    args = parser.parse_args()
    require(__debug__ and Path.cwd() == ROOT, "Run from checkout with assertions")
    validate()
    if args.mode == "validate":
        return
    require(not run("git", "status", "--porcelain", "--", ".", ":(exclude)AGENTS.md"), "Dirty source")
    images = inventory()
    if args.mode == "inventory":
        print(json.dumps(build_manifest(images), sort_keys=True))
        for n, d in images.items():
            print("::notice::Local config", n, REV, d)
        return
    require(
        all([args.context, args.uid, args.backup, args.previous]),
        "Explicit target, backup and prior verified inventory required",
    )
    ci = checks()
    meta, _ = check(args.backup)
    require(
        meta["uid"] == args.uid and 0 <= time.time() - meta["timestamp"] <= 86400, "Wrong or stale backup"
    )
    prefix = source(args.context, args.uid)
    target = prefix[:5]
    engine = json.loads(run(*target, "get", "deployment", ENGINE, "-o", "json"))
    require(
        engine["spec"]["replicas"] == 0
        and not engine.get("status", {}).get("replicas")
        and not run(*target, "get", "pods", "-l", "app=" + ENGINE, "-o", "name"),
        "Workers still active",
    )
    current = evidence(prefix)
    require(
        current == meta["evidence"]
        and not any(current["backlog"][k] for k in ["claims", "pending", "placements", "cancellations"]),
        "Reconcile operations or refresh backup",
    )
    result = plan(images, ci, json.loads(args.previous.read_text()))
    run(sys.executable, "-B", "scripts/deploy/images.py", timeout=1200)
    require(
        inventory() == images and evidence(source(args.context, args.uid)) == current,
        "Image or evidence changed during scan",
    )
    result.update(storageUID=meta["uid"], backupChecksum=meta["sha256"])
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
