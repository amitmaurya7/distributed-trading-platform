"""Fixed local targets only. No redirects, proxies, or user-provided Compose projects."""

import argparse
import contextlib
import datetime
import http.client
import json
import math
import os
from pathlib import Path
import secrets
import signal
import sys
import tempfile
import threading
import time
from concurrent.futures import ThreadPoolExecutor

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "dev"))
import stack
from config import ROOT, run
from telemetry_smoke import query, eventually

K6 = "grafana/k6:1.2.3@sha256:4f82892217f3110cb233e2b2622bcc97fabc70f14bd241fbfbfe7305105c68aa"
clock = time.monotonic


def check(condition, message):
    if not condition:
        raise RuntimeError(message)


def local_only():
    check(
        not os.getenv("DOCKER_HOST")
        and run("docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}").startswith(
            "unix://"
        ),
        "Local Docker socket required",
    )


def verify(local):
    check(
        local.disposable
        and local.state.resolve().parent == ROOT
        and local.state.name.startswith(".dtp-test-"),
        "Disposable stack required",
    )
    local_only()
    ids = {k: v[0] for k, v in local.inventory().items() if v[1] == "RUNNING"}

    def inspect(service, fmt):
        return run("docker", "inspect", "--format", fmt, ids[service])

    mounts = run("docker", "exec", ids["postgres"], "cat", "/proc/mounts")
    check(
        any(line.split()[1:3] == ["/var/lib/postgresql/data", "tmpfs"] for line in mounts.splitlines()),
        "Refusing persistent storage",
    )
    ns = inspect("redis", "{{.Id}}")
    check(
        inspect("api-gateway", "{{.HostConfig.NetworkMode}}") == "container:" + ns
        and inspect("redis", '{{json (index .NetworkSettings.Ports "8080/tcp")}}')
        == '[{"HostIp":"127.0.0.1","HostPort":"8080"}]',
        "Gateway ownership mismatch",
    )
    check(local.sql("show data_directory") == "/var/lib/postgresql/data", "Wrong PGDATA")
    return ids


def market(local, clients, rounds, stock):
    ids = verify(local)
    source = (ROOT / "performance/market.js").read_text()
    result = json.loads(
        run(
            "docker",
            "run",
            "--rm",
            "-i",
            "--network=container:" + ids["api-gateway"],
            "--cap-drop=ALL",
            "--memory=256m",
            "--cpus=1",
            "-e",
            f"CLIENTS={clients}",
            "-e",
            f"ROUNDS={rounds}",
            "-e",
            f"STOCK={int(stock)}",
            K6,
            "run",
            "--no-usage-report",
            "--quiet",
            "-",
            input=source,
            timeout=180,
        )
    )
    total = clients * rounds
    print("Market requests", total, flush=True)
    check(
        result["ok"] > 0 and result["ok"] + result["limited"] == total, "Incomplete or erroneous market run"
    )
    result.update(requests=total, rps=total / result["seconds"])
    return result


def race(n, operation):
    gate = threading.Barrier(n, timeout=10)

    def contender(i):
        gate.wait()
        return operation(i)

    with ThreadPoolExecutor(n) as pool:
        return list(pool.map(contender, range(n)))


class Trial:
    def __init__(self, local):
        self.local = local
        self.ids = verify(local)
        self.sql = local.sql
        self.stock = int(self.sql("select id from instruments where symbol='TCS'"))
        self.samples = []
        self.results = {}

    def api(self, name, path, status=200, body=None, user=None, key=None, drop=False):
        headers = {"Content-Type": "application/json"}
        if user:
            headers["Authorization"] = "Bearer " + user[0]
        if key:
            headers["Idempotency-Key"] = key
        conn = http.client.HTTPConnection("127.0.0.1", 8080, timeout=17)
        start = clock()
        code = "network"
        try:
            conn.request(
                "POST" if body is not None or name == "cancel" else "GET",
                "/api/v1" + path,
                json.dumps(body) if body is not None else None,
                headers,
            )
            if drop:
                code = "discarded"
                return
            response = conn.getresponse()
            data = response.read()
            code = response.status
            check(code in (status if isinstance(status, tuple) else (status,)), f"{name} HTTP {code}")
            return json.loads(data) if code < 400 else code
        except TimeoutError:
            code = "timeout"
            raise
        finally:
            conn.close()
            self.samples.append((name, code, (clock() - start) * 1000))

    def customer(self):
        login = dict(email=secrets.token_hex(10) + "@example.org", password=secrets.token_hex(20))
        self.api("register", "/users/register", 201, dict(firstName="Test", **login))
        token = self.api("login", "/auth/login", 200, login)["accessToken"]
        return token, self.api("create", "/accounts", 201, {"accountType": "CASH"}, (token,))["id"]

    def wallet(self, user, key, amount, status=(200, 201), drop=False):
        op = "deposit" if amount > 0 else "withdraw"
        return self.api(op, f"/accounts/{user[1]}/" + op, status, {"amount": abs(amount)}, user, key, drop)

    def order(self, user, key, qty, side="BUY", status=201):
        return self.api(
            "place" + side,
            "/orders",
            status,
            dict(
                accountId=user[1],
                instrumentId=self.stock,
                orderType="LIMIT",
                orderSide=side,
                quantity=qty,
                price=100,
            ),
            user,
            key,
        )

    def cancel(self, user, order, status=200):
        return self.api("cancel", f"/orders/{order['id']}/cancel", status, user=user)

    def require(self, predicate):
        check(self.sql("select " + predicate) == "t", "Persisted invariant failed: " + predicate)

    def balance(self, user, available, blocked=0):
        self.require(
            f"(select available_balance={available} and blocked_balance={blocked} and incoming_settlement=0 from accounts where id={user[1]})"
        )

    def basic(self, buyer):
        self.api("invalid", "/users/me", 401)
        self.wallet(buyer, "fund", 1000)
        self.wallet(buyer, "fund", 1000, 200)
        self.wallet(buyer, "cash", -100, 201)
        self.wallet(buyer, "cash", -100, 200)
        self.wallet(buyer, "over", -901, 409)
        for _ in range(3):
            self.api("me", "/users/me", user=buyer)
            self.api("account", f"/accounts/{buyer[1]}", user=buyer)
        self.api("history", f"/accounts/{buyer[1]}/transactions", user=buyer)
        bid = self.order(buyer, "bid", 1)
        check(self.order(buyer, "bid", 1, status=200)["id"] == bid["id"], "Placement identity")
        self.api("order", f"/orders/{bid['id']}", user=buyer)
        self.balance(buyer, 800, 100)
        self.cancel(buyer, bid)
        self.balance(buyer, 900)
        self.require(f"(select count(*)=4 from wallet_transactions where account_id={buyer[1]})")

    def compete(self, buyer, seller):
        for amount in (100, -100):
            responses = race(4, lambda _: self.wallet(buyer, "shared" + str(amount), amount))
            check(len({r["id"] for r in responses}) == 1, "Multiple wallet outcomes")
        self.balance(buyer, 900)
        replies = race(2, lambda i: self.wallet(buyer, f"race{i}", -600, (201, 409)))
        check(replies.count(409) == 1, "Overspend arbitration")
        self.balance(buyer, 300)
        self.require(
            f"(select count(*)=5 and sum(case when transaction_type='DEPOSIT' then amount else -amount end)=300 from wallet_transactions where account_id={buyer[1]} and transaction_type in ('DEPOSIT','WITHDRAWAL'))"
        )
        for side, user in (("BUY", buyer), ("SELL", seller)):
            replies = race(4, lambda i: self.order(user, f"race{i}", 3, side, (201, 409)))
            check(replies.count(409) == 3, "Reservation arbitration")
            (win,) = [r for r in replies if isinstance(r, dict)]
            if side == "BUY":
                self.balance(buyer, 0, 300)
            else:
                self.require(
                    f"(select quantity=3 and blocked_quantity=3 from holdings where account_id={seller[1]})"
                )
            self.cancel(user, win)
        replies = race(4, lambda _: self.order(buyer, "same", 1, status=(200, 201, 409, 503)))
        bid = self.order(buyer, "same", 1, status=200)
        check(all(r["id"] == bid["id"] for r in replies if isinstance(r, dict)), "Repeated placement")
        self.require(f"(select count(*)=1 from orders where account_id={buyer[1]} and status='PENDING')")
        self.cancel(buyer, bid)
        self.balance(buyer, 300)

    def settle(self, buyer, seller):
        start = clock()
        bid = self.order(buyer, "multi", 3)
        self.order(seller, "one", 1, "SELL")
        self.wait_sql("select count(*)=1 from trades where settlement_status='SETTLED'")
        self.balance(buyer, 0, 200)
        self.order(seller, "two", 1, "SELL")
        self.wait_sql("select count(*)=2 from trades where settlement_status='SETTLED'")
        self.cancel(buyer, bid)
        self.balance(buyer, 100)
        # One last equal-sized pair. Cancellation may win before a durable claim.
        bid = self.order(buyer, "last", 1)

        def attempt(i):
            return self.order(seller, "last", 1, "SELL") if i else self.cancel(buyer, bid, (200, 409))

        cancelled, ask = race(2, attempt)
        if cancelled != 409:
            self.cancel(seller, ask)
            self.order(buyer, "equal", 1)
            self.order(seller, "equal", 1, "SELL")
        self.wait_sql("select count(*)=3 from trades where settlement_status='SETTLED'")
        self.results["executions_per_second"] = 3 / (clock() - start)
        self.results["execution_to_settled_ms"] = json.loads(
            self.sql(
                "select json_agg(extract(epoch from settled_at-(executed_at at time zone 'UTC'))*1000) from trades"
            )
        )
        self.balance(buyer, 0)
        self.balance(seller, 300)
        self.require(
            f"(select quantity=3 from holdings where account_id={buyer[1]}) and (select sum(quantity)=3 and sum(blocked_quantity)=0 from holdings)"
        )
        self.require(
            "(select count(*)=3 and sum(total_amount)=300 from trades join cash_captures using(execution_id) join cash_payouts using(execution_id) join inventory_transfers using(execution_id) join order_fills using(execution_id))"
        )
        self.require(
            "(select count(*)=6 from wallet_transactions where transaction_type in ('TRADE_DEBIT','TRADE_CREDIT'))"
        )
        self.require("not exists(select from match_claims where confirmed_at is null)")

    def wait_sql(self, query_text):
        def persisted():
            return self.sql(query_text) == "t"

        eventually(persisted, 90)

    @contextlib.contextmanager
    def unavailable(self, name):
        ident = self.ids[name]
        check(verify(self.local)[name] == ident, "Container identity changed")

        # Rootless Docker may not provide a freezer cgroup. Stop only the
        # verified container's PID 1 (plus PostgreSQL's existing backends).
        def send(sig):
            # PID 1 ignores STOP sent from its own namespace. Signal it via Docker.
            run("docker", "kill", "--signal=" + sig, ident)
            if name == "postgres":
                run("docker", "exec", "-u", "postgres", ident, "pkill", "-" + sig, "-x", "postgres")

        try:
            send("STOP")
            check("T (stopped)" in run("docker", "exec", ident, "cat", "/proc/1/status"), "Fault not active")
            yield
        finally:
            send("CONT")
            self.restored = clock()

    def recovered(self, name):
        self.results.setdefault("recovery_seconds", {})[name] = clock() - self.restored

    def cache_hit(self):
        def hits():
            stats = run("docker", "exec", self.ids["redis"], "redis-cli", "info", "stats")
            return int(next(line.split(":")[1] for line in stats.splitlines() if line.startswith("keyspace_hits:")))

        prior = hits()
        def confirmed():
            instrument = self.api("cache", "/instruments/" + str(self.stock))
            check(instrument["symbol"] == "TCS", "Unexpected instrument")
            return hits() > prior

        eventually(confirmed, 20)

    def faults(self, buyer, seller):
        for name, path in (("postgres", "/users/me"), ("account-service", f"/accounts/{buyer[1]}")):
            with self.unavailable(name):
                self.api("upstream", path, (502, 503, 504, 500), user=buyer)
            self.api("restored", path, user=buyer)
            self.balance(buyer, 900)
            self.recovered(name)
        self.cache_hit()
        with self.unavailable("redis"):
            item = self.api("fallback", "/instruments/" + str(self.stock))
            check(item["symbol"] == "TCS", "Incorrect database fallback")
        self.cache_hit()
        self.recovered("redis")
        for name, user, side in (("account-service", buyer, "BUY"), ("portfolio-service", seller, "SELL")):
            with self.unavailable(name):
                self.order(user, "uncertain", 1, side, 503)
            self.require(
                f"exists(select from order_placements where account_id={user[1]} and state='RESERVING')"
            )
            self.wait_sql(
                "select not exists(select from order_placements where state in ('RESERVING','RELEASING'))"
            )
            if (
                self.sql(
                    f"select state from order_placements where account_id={user[1]} and request_key='uncertain'"
                )
                == "ACCEPTED"
            ):
                self.cancel(user, self.order(user, "uncertain", 1, side, 200))
            self.balance(buyer, 900)
            self.require(
                f"(select quantity=3 and blocked_quantity=0 from holdings where account_id={seller[1]})"
            )
            self.recovered(side)
        for name in ("tempo", "prometheus"):
            with self.unavailable(name):
                self.wallet(buyer, name, 1)
                self.wallet(buyer, name, 1, 200)
            self.balance(buyer, 901)
            self.wallet(buyer, name, -1)
            self.balance(buyer, 900)
            self.recovered(name)
        self.wallet(buyer, "lost", 1, drop=True)
        self.wait_sql(f"select available_balance=901 from accounts where id={buyer[1]}")
        self.wallet(buyer, "lost", 1, 200)
        self.balance(buyer, 901)
        self.wallet(buyer, "lost", -1)
        self.audit()
        with self.unavailable("kafka"):
            bid = self.order(buyer, "outage", 1)
            self.cancel(buyer, bid)
            self.require("exists(select from domain_outbox where published_at is null)")
        self.audit()
        self.recovered("kafka")
        self.balance(buyer, 900)

    def audit(self):
        self.wait_sql("""select exists(select from domain_outbox) and not exists(
          select from domain_outbox d left join audit_inbox i on i.event_id=d.id
          left join trading_event_audit a using(event_id,consumer_name)
          where d.published_at is null or a.event_id is null)""")
        self.results["events"] = int(self.sql("select count(*) from domain_outbox"))
        raw = self.local.dc(
            "exec",
            "-T",
            "kafka",
            "kafka-consumer-groups",
            "--bootstrap-server",
            "localhost:9092",
            "--describe",
            "--group",
            "dtp.trading-audit.v1",
        )
        lag = [
            int(row.split()[5])
            for row in raw.splitlines()
            if row.startswith("dtp.trading-audit.v1") and row.split()[5].isdigit()
        ]
        self.results["offset_lag"] = sum(lag) if lag else None
        self.require(
            "(select count(*) from domain_outbox)=(select count(*) from audit_inbox) and (select count(*) from trading_event_audit)=(select count(*) from audit_inbox)"
        )

    def finish(self):
        self.require("""not exists(select from order_placements p join orders o on o.id=p.order_id
            where (p.quantity,p.order_side,p.account_id,p.instrument_id,p.price) <>
                  (o.quantity,o.order_side,o.account_id,o.instrument_id,o.price))
            and not exists(select from accounts where available_balance<0 or blocked_balance<>0 or incoming_settlement<>0)
            and not exists(select from holdings where quantity<0 or blocked_quantity<>0)
            and not exists(select from orders o where status not in ('FILLED','CANCELLED','PARTIALLY_FILLED_CANCELLED')
              or quantity<>filled_quantity+cancelled_quantity or price<>100
              or filled_quantity<>(select coalesce(sum(quantity),0) from trades where o.id in (buy_order_id,sell_order_id)))
            and not exists(select from order_placements where state in ('RESERVING','RELEASING'))""")
        self.results["accepted_orders"] = int(self.sql("select count(*) from orders"))


def distribution(values):
    values = sorted(values)
    return {
        k: round(values[math.ceil(len(values) * q) - 1], 3)
        for k, q in (("p50", 0.5), ("p95", 0.95), ("p99", 0.99), ("max", 1))
    }


def summary(samples, elapsed):
    result = {}
    for name in sorted({item[0] for item in samples} | {"all"}):
        rows = [(status, ms) for op, status, ms in samples if op == name or name == "all"]
        codes = [status for status, _ in rows]
        classes = dict(
            success=0,
            expected_client=0,
            unexpected_client=0,
            limited=0,
            server=0,
            timeout=0,
            network=0,
            discarded=0,
        )
        for c in codes:
            category = (
                c
                if isinstance(c, str)
                else (
                    "limited"
                    if c == 429
                    else "server" if c >= 500 else "expected_client" if c >= 400 else "success"
                )
            )
            classes[category] += 1
        result[name] = dict(
            classes=classes,
            requests=len(rows),
            rps=len(rows) / elapsed,
            codes={str(c): codes.count(c) for c in set(codes)},
            ms=distribution([ms for _, ms in rows]),
        )
    return result


class PerformanceStack(stack.Stack):
    def up(self, *names):
        if "postgres" in names:
            check(self.disposable, "Disposable only")
            cfg = json.loads(self.file.read_text())
            cfg["services"]["postgres"]["command"] = [
                "postgres",
                "-c",
                "shared_preload_libraries=pg_stat_statements",
            ]
            cfg["services"]["market-data-service"]["environment"]["MARKET_CACHE_ENABLED"] = "true"
            self.file.write_text(json.dumps(cfg))
        super().up(*names)


def telemetry():
    metrics = {}
    for name, expr in {
        "cpu": "process_cpu_usage",
        "heap_bytes": 'jvm_memory_used_bytes{area="heap"}',
        "gc_seconds": "jvm_gc_pause_seconds_sum",
        "pool_ratio": "hikaricp_connections_active / hikaricp_connections_max",
        "gateway_pending": "reactor_netty_connection_provider_pending_connections",
    }.items():
        rows = query(f"max_over_time((sum by(service) ({expr}))[2m:10s])")
        metrics[name] = {
            r["metric"]["service"]: float(r["value"][1]) for r in rows if math.isfinite(float(r["value"][1]))
        }
    return metrics


def db_stats(t):
    return json.loads(t.sql("""select coalesce(json_object_agg(category,stats),'{}') from (
        select case when query ilike 'insert into orders %' then 'placement'
            when query ilike '%match_claims%' then 'claims'
            when query ilike '%wallet_transactions%' then 'ledger'
            when query ilike '%retry_at%' then 'retry'
            when query ilike '%update accounts%' then 'wallet'
            when query ilike '%update holdings%' then 'shares' end category,
            json_build_object('calls',sum(calls),'total_ms',sum(total_exec_time),'max_ms',max(max_exec_time)) stats
        from pg_stat_statements where dbid=(select oid from pg_database where datname=current_database())
        and query not ilike '%pg_stat_statements%' group by 1) s where category is not null"""))


def sample(t, stop):
    peaks = [0, 0, 0]
    while not stop.is_set():
        row = t.sql("""select count(*),count(*) filter(where state='active'),
            count(*) filter(where wait_event_type='Lock') from pg_stat_activity
            where datname=current_database() and pid<>pg_backend_pid()""")
        peaks = list(map(max, peaks, map(int, row.split("|"))))
        stop.wait(0.3)
    return peaks


def exercise(t, profile, clients):
    r = t.results
    start = clock()
    t.api("cold", "/instruments/" + str(t.stock))
    t.api("warm", "/instruments/" + str(t.stock))
    r["probe_ms"] = [x[2] for x in t.samples]
    t.samples.clear()
    r["warmup_seconds"] = clock() - start
    if profile in ("baseline", "smoke"):
        r["market"] = [
            market(t.local, clients, 20 if profile == "baseline" else 4, t.stock)
            for _ in range(2 if profile == "baseline" else 1)
        ]
    start = clock()
    buyer = t.customer()
    t.basic(buyer)
    if profile in ("concurrency", "resilience"):
        seller = t.customer()
        t.sql(
            f"insert into holdings(account_id,instrument_id,quantity,average_price) values({seller[1]},{t.stock},3,42)"
        )
        if profile == "resilience":
            t.faults(buyer, seller)
        else:
            t.compete(buyer, seller)
            t.settle(buyer, seller)
    r["seconds"] = clock() - start
    r["http"] = summary(t.samples, r["seconds"])
    t.finish()
    if profile in ("concurrency", "resilience"):
        t.audit()
    r["orders_per_second"] = r["accepted_orders"] / r["seconds"]
    r["targets"] = {
        "market": all(a["ms"]["p(95)"] < 500 for a in r.get("market", [])) if "market" in r else None,
        "account": r["http"]["account"]["ms"]["p95"] < 750,
        "placement": distribution([v for op, code, v in t.samples if op == "placeBUY" and code == 201])["p95"]
        < 2000,
    }


def paired_reads(trial):
    # Same network namespace and curl clock. Only a public, read-only path.
    samples = {"direct": [], "gateway": []}
    for i in range(6):
        pair = [("direct", 8083), ("gateway", 8080)]
        for name, port in pair[:: 1 if i % 2 else -1]:
            value = run(
                "docker",
                "exec",
                trial.ids["api-gateway"],
                "curl",
                "--noproxy",
                "*",
                "-fsS",
                "--max-time",
                "5",
                "-o",
                "/dev/null",
                "-w",
                "%{http_code} %{time_total}",
                f"http://127.0.0.1:{port}/api/v1/instruments/{trial.stock}",
            )
            code, secs = value.split()
            check(code == "200", "Paired read failed")
            samples[name].append(1000 * float(secs))
    return {k: distribution(v) for k, v in samples.items()}


def plan(trial):
    # No ANALYZE or writes. Persist operator names only, not predicates.
    rows = json.loads(trial.sql("""explain (format json) select reference from order_placements
        where state in ('RESERVING','RELEASING') and retry_at<=now()
        order by retry_at,reference limit 20 for update skip locked"""))

    def nodes(node):
        yield node["Node Type"]
        for child in node.get("Plans", []):
            yield from nodes(child)

    return list(nodes(rows[0]["Plan"]))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--profile", choices=["smoke", "baseline", "concurrency", "resilience"], required=True
    )
    parser.add_argument("--clients", type=int, choices=[1, 2, 5, 10, 25, 50, 100], default=2)
    args = parser.parse_args()
    check(args.profile == "baseline" or args.clients <= 5, "Higher loads are baseline only")
    local_only()
    os.umask(0o077)
    signal.signal(signal.SIGTERM, stack.interrupt)
    signal.signal(signal.SIGALRM, stack.interrupt)
    signal.alarm(1800)
    with tempfile.TemporaryDirectory(prefix=".dtp-test-", dir=ROOT) as directory:
        local = PerformanceStack(Path(directory), True)
        full = args.profile in ("concurrency", "resilience")
        local.start(full, True, observability=True)
        try:
            trial = Trial(local)
            trial.require("not exists(select from accounts) and not exists(select from trades)")
            trial.sql("create extension pg_stat_statements")
            trial.sql("select pg_stat_statements_reset()")
            r = trial.results
            r.update(
                profile=args.profile,
                git=run("git", "rev-parse", "HEAD", cwd=ROOT),
                date=datetime.datetime.now(datetime.timezone.utc).isoformat(),
                observability=True,
                postgres=trial.sql("show server_version"),
                java=run("java", "--version").splitlines()[0],
                seed=int(trial.sql("select count(*) from instruments")),
                full=full,
                cpu=Path("/sys/fs/cgroup/cpu.max").read_text().strip(),
                ram=Path("/sys/fs/cgroup/memory.max").read_text().strip(),
                clients=args.clients if not full else None,
                k6=K6 if not full else None,
                java_runtime=run(
                    "docker", "exec", trial.ids["api-gateway"], "java", "--version"
                ).splitlines()[0],
                gateway_per_minute=dict(auth=20, write=60, read=300, market=600),
                heap_mib=300,
                monitoring_container_mib=512,
                cache=True,
                kafka=json.loads(local.file.read_text())["services"]["kafka"]["image"],
            )
            stop = threading.Event()
            with ThreadPoolExecutor(1) as pool:
                samples = pool.submit(sample, trial, stop)
                try:
                    exercise(trial, args.profile, args.clients)
                except Exception:
                    if trial.samples:
                        print("Aborted HTTP phase", summary(trial.samples, 1)["all"]["codes"])
                    raise
                finally:
                    stop.set()
                r["connections_active_waiting"] = samples.result()
            r["db"] = db_stats(trial)
            r["retry_plan"] = plan(trial)
            if args.profile == "baseline":
                r["paired_ms"] = paired_reads(trial)
            # Wait for a post-workload scrape before collecting the recent peaks.
            cutoff = time.time()
            eventually(lambda: len(query(f"timestamp(process_cpu_usage) > {cutoff}")) >= (7 if full else 6))
            r["metrics"] = telemetry()
            r["redis"] = {
                k: int(v)
                for line in run(
                    "docker", "exec", trial.ids["redis"], "redis-cli", "info", "stats"
                ).splitlines()
                if line.startswith("keyspace_")
                for k, v in [line.split(":")]
            }
            path = ROOT / "performance" / (args.profile + ".local.json")
            path.write_text(json.dumps(r, indent=2, allow_nan=False) + "\n")
            print("Report", path, "targets", r["targets"])
        finally:
            signal.alarm(0)
            local.stop()


if __name__ == "__main__":
    main()
