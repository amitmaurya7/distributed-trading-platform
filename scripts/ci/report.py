"""Count real test executions and enforce JaCoCo source line gates."""
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

# Observed minimum test counts and line/branch floors, rounded down to whole %.
BASELINE = {
    "user": (55, 98, 91),
    "account": (121, 94, 95),
    "market-data": (48, 85, 100),
    "order": (122, 97, 98),
    "matching-engine": (15, 97, 96),
    "portfolio": (29, 94, 99),
    "api-gateway": (30, 90, 90),
}


def module_path(service):
    return Path("services") / (service if service == "api-gateway" else f"{service}-service")


def require(condition, message):
    if not condition:
        raise SystemExit(f"::error::{message}")


def tests(target):
    count = 0
    for path in target.glob("*-reports/TEST-*.xml"):
        suite = ET.parse(path).getroot()
        cases = suite.findall("testcase")
        require(len(cases) == int(suite.attrib["tests"]), f"Incomplete report in {target}")
        require(all(int(suite.get(k, "0")) == 0 for k in ("failures", "errors", "skipped")),
                f"Failed or skipped tests in {target}")
        count += len(cases)
    return count


def diagnostics(service, log):
    output = Path("diagnostics")
    output.mkdir(exist_ok=True)
    raw = Path(log).read_text(errors="replace")
    stage = "wrapper, dependencies or packaging"
    for marker, name in [("COMPILATION ERROR", "compilation"), ("There are test failures", "tests"),
                         ("ContainerLaunchException", "Testcontainers"), ("FlywayException", "migration"),
                         ("FlywayMigrateException", "migration"), ("Schema-validation", "schema validation")]:
        if marker in raw:
            stage = name
    lines = [f"{service} failed during {stage}"]
    for path in (module_path(service) / "target").glob("*-reports/TEST-*.xml"):
        root = ET.parse(path).getroot()
        if re.fullmatch(r"TEST-[\w.$-]+\.xml", path.name):
            lines.append(path.name + " " + " ".join(
                f"{k}={int(root.get(k, '0'))}" for k in ("tests", "failures", "errors", "skipped")))
        for case in root.findall("testcase"):
            for failure in case.findall("failure") + case.findall("error"):
                # Extract only source locations and exception classes, never messages.
                frames = re.findall(r"\((\w+Test\.java:\d+)\)", failure.text or "")
                if frames:
                    lines.append("Failed at " + frames[0])
    causes = re.findall(r"Caused by: ([\w.$]+(?:Exception|Error))\b", raw)
    if causes:
        lines.append("Causes " + ", ".join(dict.fromkeys(causes[:10])))
    for line in dict.fromkeys(lines):
        if not line.startswith("TEST-") or re.search(r"(?:failures|errors|skipped)=[1-9]", line):
            print(f"::error::{line}")
    (output / "tests.txt").write_text("\n".join(lines) + "\n")


def changed(base):
    # Diff the exact tested tree (including GitHub's synthetic merge) against its base.
    args = ["git", "diff", "--no-ext-diff", "--no-renames", base, "HEAD", "--"]
    result = {}
    names = subprocess.check_output(["git", "diff", "--name-only", "-z", "--diff-filter=AM",
                                     "--no-renames", base, "HEAD", "--", "services"])
    for item in names.split(b"\0"):
        name = item.decode()
        if not re.fullmatch(r"services/[^/]+/src/main/java/.+\.java", name):
            continue
        patch = subprocess.check_output(args[:2] + ["-U0"] + args[2:] + [name], text=True)
        numbers = set()
        for line, length in re.findall(r"^@@ -[0-9,]+ \+(\d+)(?:,(\d+))? @@", patch, re.M):
            numbers.update(range(int(line), int(line) + int(length or 1)))
        if numbers:
            result[name] = numbers
    return result


def threshold(hit, total, floor, label):
    require(total > 0 and 100 * hit >= floor * total, f"{label} {hit}/{total} below {floor}%")


def report(base):
    diff = changed(base) if base else {}
    totals = [0] * 5
    touched = [0] * 4
    for service, (minimum, lines, branches) in BASELINE.items():
        module = module_path(service)
        target = module / "target"
        count = tests(target)
        require(count >= minimum, f"{service} discovered {count}, expected at least {minimum}")
        root = ET.parse(target / "site/jacoco/jacoco.xml").getroot()
        counters = {c.get("type"): c for c in root.findall("counter")}
        stats = [count]
        for kind, floor in [("LINE", lines), ("BRANCH", branches)]:
            counter = counters[kind]
            hit = int(counter.get("covered"))
            total = hit + int(counter.get("missed"))
            threshold(hit, total, floor, f"{service} {kind}")
            stats.extend([hit, total])
        for package in root.findall("package"):
            for src in package.findall("sourcefile"):
                path = module / "src/main/java" / package.get("name") / src.get("name")
                numbers = diff.pop(str(path), set())
                for row in src.findall("line"):
                    if int(row.get("nr")) in numbers:
                        touched[0] += int(int(row.get("ci")) > 0)
                        touched[1] += 1
                        touched[2] += int(row.get("cb"))
                        touched[3] += int(row.get("cb")) + int(row.get("mb"))
        totals = [a+b for a,b in zip(totals, stats)]
        show(service, *stats)
    require(not diff, "Changed production Java source missing from JaCoCo XML")
    show("Total", *totals)
    threshold(*totals[1:3], 95, "Overall lines")
    threshold(*totals[3:], 97, "Overall branches")
    for label, hit, total in [("lines", *touched[:2]), ("branches", *touched[2:])]:
        if total:
            print(f"Changed {label}: {hit}/{total}")
            threshold(hit, total, 90, f"Changed {label}")
        else:
            print(f"Changed {label}: N/A")


def show(service, count, lines, total, branches, possible):
    print(f"{service}: {count} passed, lines {100*lines/total:.2f}%, branches {100*branches/possible:.2f}%")


if __name__ == "__main__":
    if sys.argv[1] == "failure":
        diagnostics(*sys.argv[2:])
    else:
        report(sys.argv[1])
