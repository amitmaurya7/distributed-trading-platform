"""Local DTP lifecycle. Docker owns process handles, health and log rotation."""
import argparse
import monitoring
import fcntl
import json
import os
from pathlib import Path
import re
import secrets
import signal
import socket
import sys
import time
from urllib.request import build_opener, ProxyHandler

from config import ROOT, INFRA, PORTS, build, compose, credentials, prerequisites, run

ENGINE = "matching-engine-service"
NAMES = [*INFRA, *monitoring.UI, *PORTS, "frontend"]
HTTP = build_opener(ProxyHandler({}))


def probe():
    for port in (8080, 5173):
        origin = f"http://127.0.0.1:{port}"
        with HTTP.open(origin + "/api/v1/instruments?size=1&page=0", timeout=5) as result:
            if not isinstance(json.load(result)["content"], list):
                raise RuntimeError("Gateway instrument route failed")
    with HTTP.open(origin, timeout=5) as page:
        if b"/src/main.tsx" not in page.read():
            raise RuntimeError("Dashboard unavailable")


def ports_free(extra=()):
    for port in (8080, 5173, *extra):
        with socket.socket() as sock:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                sock.bind(("127.0.0.1", port))
            except OSError:
                raise RuntimeError(f"Port {port} in use. Stop the conflicting service first.") from None


def interrupt(*_):
    raise KeyboardInterrupt


class Stack:
    def __init__(self, state, disposable=False):
        self.state = state
        self.disposable = disposable
        self.file = state / "compose.json"
        identity = state / "project"
        if not identity.exists():
            if self.file.exists():
                raise RuntimeError("Missing local project identity")
            identity.write_text("dtp" + secrets.token_hex(10))
        self.project = identity.read_text()
        if not re.fullmatch("dtp[a-f0-9]{20}", self.project):
            raise RuntimeError("Invalid local project identity")

    def dc(self, *args, **kwargs):
        return run("docker", "compose", "--env-file", os.devnull, "-p", self.project,
                   "-f", self.file, *args, **kwargs)

    def inventory(self):
        ids = run("docker", "ps", "-aq", "--filter", "label=com.docker.compose.project=" + self.project).split()
        rows = {}
        for ident in ids:
            fmt = '{{index .Config.Labels "dtp.owner"}} {{index .Config.Labels "com.docker.compose.service"}} {{.State.Status}} {{if .State.Health}}{{.State.Health.Status}}{{end}}'
            owner, name, status, *health = run("docker", "inspect", "--format", fmt, ident).split()
            if owner != self.project or name not in NAMES or name in rows:
                raise RuntimeError("Foreign or ambiguous Docker project. Refusing changes.")
            if name in monitoring.UI and status == "running":
                health = ["healthy" if monitoring.healthy(name, json.loads(self.file.read_text())) else "unhealthy"]
            rows[name] = (ident, "STOPPED" if status != "running" else
                          "RUNNING" if health == ["healthy"] else "UNHEALTHY")
        return rows

    def sql(self, statement):
        return self.dc("exec", "-T", "postgres", "psql", "-U", "dtp", "-d", "dtp", "-Atq",
                       "-v", "ON_ERROR_STOP=1", input=statement)

    def status(self, require_monitoring=True):
        rows = self.inventory()
        configured = json.loads(self.file.read_text())["services"] if self.file.exists() else {}
        full = ENGINE in configured
        ok = True
        for name in NAMES:
            if name in monitoring.UI and name not in rows and name not in configured:
                continue
            status = rows.get(name, (None, "STOPPED"))[1]
            if name == ENGINE and not full:
                status = "DISABLED"
            print(name, status)
            if name not in monitoring.UI or require_monitoring:
                ok &= status in ("RUNNING", "DISABLED")
        if ok:
            probe()
        return ok

    def stop(self):
        rows = self.inventory()
        if not rows:
            print("STOPPED")
            return
        # Drain browser traffic before stopping workers and their downstream dependencies.
        for name in reversed(NAMES):
            if name in rows and rows[name][1] != "STOPPED":
                run("docker", "stop", "-t", "30", rows[name][0])
        self.dc("down", "--timeout", "30", timeout=120)
        if self.inventory():
            raise RuntimeError("Shutdown incomplete. Inspect Docker and retry stop.sh")
        print("STOPPED")

    def logs(self, selected):
        for name, (ident, _) in self.inventory().items():
            if selected not in ("all", name):
                continue
            print(name)
            # Allowlist diagnostics rather than attempting to recognize every kind of PII.
            for line in run("docker", "logs", "--tail", "300", ident).splitlines():
                if line.startswith('{"timestamp":'):
                    record = json.loads(line)
                    if re.fullmatch("[a-f0-9]{32}",record.get("trace_id","")) and re.fullmatch("SERVER [a-z-]+",record.get("operation","")):
                        print(name, record["operation"], record["trace_id"])
                match = re.search(r'\bat [\w.$]+\([\w.]+\.java:\d+\)|\b[\w.$]+(?:Exception|Error)\b|Started \w+Application in [\d.]+ seconds|ready in \d+ ms|database system is ready to accept connections', line)
                if match:
                    print(match[0])

    def up(self, *names):
        print("Waiting for", *names, flush=True)
        try:
            self.dc("up", "-d", "--no-deps", "--wait", "--wait-timeout", "150", *names, timeout=480)
        except RuntimeError:
            self.logs("all")
            raise RuntimeError(f"Startup failed at {names}. Check Docker images, resources, credentials and health.") from None

    def start(self, full=False, seed=False, resume=False, observability=False):
        arch = prerequisites()
        existing = self.inventory()
        if existing:
            if (self.status() and full == (ENGINE in existing)
                    and observability == ("tempo" in existing) and not seed):
                print("Already running")
                return
            raise RuntimeError("Use stop.sh before changing modes, seeding or repairing an existing stack")
        ports_free(monitoring.ports().values() if observability else ())
        keyfile = self.state / "credentials"
        if self.file.exists() and not keyfile.exists():
            raise RuntimeError("Restore missing credentials before restarting")
        data = credentials(keyfile)
        cfg = compose(self.state, self.project, data, full, self.disposable)
        build(self.state, arch, [name for name in PORTS if name in cfg["services"]])
        if observability:
            monitoring.prepare(self.state)
            monitoring.configure(cfg, self.state, full, events=full and self.disposable)
        self.file.write_text(json.dumps(cfg))
        try:
            self.up("postgres", "redis", "zookeeper")
            self.up("kafka")
            if observability:
                try:
                    self.up(*monitoring.UI)
                    monitoring.wait_ready(cfg)
                except RuntimeError:
                    # The smoke suite requires telemetry. Developers can still use the core.
                    if self.disposable:
                        raise
                    print("Monitoring degraded. Inspect status.sh and Docker. Continuing core startup.")
                if full and self.disposable:
                    for topic in ("orders", "trades", "orders.dlq", "trades.dlq"):
                        self.dc("exec", "-T", "kafka", "kafka-topics", "--bootstrap-server", "localhost:9092",
                                "--create", "--if-not-exists", "--topic", f"dtp.{topic}.v1",
                                "--partitions", "1", "--replication-factor", "1")
            self.up("user-service")
            if self.sql("select count(*) from flyway_schema_history where success and version='13'") != "1":
                raise RuntimeError("Check User Service Flyway migrations")
            if seed:
                self.sql((ROOT / "services/market-data-service/src/test/resources/simulated-instruments.sql").read_text())
            if full:
                counts = self.sql("""select
                    (select count(*) from orders where status not in ('FILLED','CANCELLED','REJECTED')),
                    (select count(*) from match_claims where confirmed_at is null),
                    (select count(*) from trades where settlement_status='PENDING')""")
                if counts != "0|0|0" and not resume:
                    raise RuntimeError("Review open orders, claims and settlements before using --resume")
            self.up("account-service", "market-data-service")
            self.up("portfolio-service")
            self.up("order-service")
            self.up("api-gateway")
            if full:
                self.up(ENGINE)
            self.up("frontend")
            if not self.status(require_monitoring=self.disposable):
                raise RuntimeError("Unhealthy stack")
            print("Dashboard http://localhost:5173   Gateway http://localhost:8080")
            if observability:
                for name, port in monitoring.ports().items():
                    print(name, f"http://127.0.0.1:{port}")
        except BaseException:
            signal.signal(signal.SIGINT, signal.SIG_IGN)
            signal.signal(signal.SIGTERM, signal.SIG_IGN)
            self.stop()
            raise


def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)
    start = commands.add_parser("start")
    start.add_argument("--mode", choices=["demo", "full"], default="demo")
    start.add_argument("--observability", action="store_true")
    start.add_argument("--seed", action="store_true")
    start.add_argument("--resume", action="store_true")
    commands.add_parser("stop")
    commands.add_parser("status")
    commands.add_parser("logs").add_argument("name", nargs="?", default="all", choices=["all", *NAMES])
    args = parser.parse_args()
    state = ROOT / ".dtp-local"
    state.mkdir(mode=0o700, exist_ok=True)
    if state.is_symlink() or state.stat().st_mode & 0o077:
        raise RuntimeError("Use a private .dtp-local directory (0700)")
    with (state / "lock").open("a") as lock:
        if args.command in ("start", "stop"):
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        stack = Stack(state)
        if args.command == "start":
            stack.start(args.mode == "full", args.seed, args.resume, args.observability)
        elif args.command == "stop":
            stack.stop()
        elif args.command == "logs":
            stack.logs(args.name)
        elif not stack.status():
            sys.exit(1)


if __name__ == "__main__":
    os.umask(0o077)
    signal.signal(signal.SIGTERM, interrupt)
    try:
        main()
    except KeyboardInterrupt:
        sys.exit("Interrupted. Verify status.sh")
    except RuntimeError as error:
        sys.exit(str(error))
    except (OSError, ValueError, KeyError, TypeError):
        sys.exit("UNKNOWN: check lifecycle lock, Docker, gateway routing and private configuration")
