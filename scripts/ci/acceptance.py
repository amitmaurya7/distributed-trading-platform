"""Summarize a DTP CI pull request run without reading logs or exposing payloads."""
import json
import subprocess
import sys

# A green job can contain skipped steps. Require evidence from each named step.
CHECKS = {
    "DTP regression": [
        "Check workflow, secrets, migrations and risk",
        "Verify dashboard dependencies, lint, coverage, types and build",
        "Clean verify all seven services with PostgreSQL 16",
        "Enforce test counts and JaCoCo floors",
        "Test dashboard through packaged gateway and disposable PostgreSQL",
        "Run four packaged recovery suites",
        "Exercise local launcher in demo and full modes",
        "Verify isolated observability, trace continuity, alerts and outages",
    ],
    "Disposable container and Kubernetes checks": [
        "Check rendered schemas, secrets, network graph and pod restrictions",
        "Test persistent storage and release safeguards",
        "Build eight local images",
        "Check metadata and scan runtime images",
        "Exercise isolated Kind deployment and restart",
        "Verify PVC replacement and isolated restore",
    ],
    "DTP Quality Gate": ["Require both jobs to pass"],
}


def verdict(value):
    if value == "success":
        return "PASS"
    if value in (None, "", "skipped", "neutral"):
        return "NOT TESTED"
    return "FAIL"


def report(run, revision):
    if (run["workflowName"], run["event"], run["headSha"]) != ("DTP CI", "pull_request", revision):
        raise SystemExit("Expected a DTP CI pull request run for HEAD")
    print(revision, run["url"])
    jobs = {job["name"]: job for job in run["jobs"]}
    results = {"Workflow": verdict(run["conclusion"])}
    for name, checks in CHECKS.items():
        job = jobs.get(name, {})
        results[name] = verdict(job.get("conclusion"))
        steps = {step["name"]: step.get("conclusion") for step in job.get("steps", [])}
        for check in checks:
            results[check] = verdict(steps.get(check))
    for check, result in results.items():
        print(f"{result:10} {check}")
    return all(result == "PASS" for result in results.values())


if __name__ == "__main__":
    revision = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    fields = "workflowName,event,headSha,url,conclusion,jobs"
    run = json.loads(subprocess.check_output(["gh", "run", "view", str(int(sys.argv[1])), "--json", fields]))
    sys.exit(0 if report(run, revision) else 1)
