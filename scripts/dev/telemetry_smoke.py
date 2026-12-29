"""Assertions for the opt-in disposable launcher run. No access to external services."""

import json
import re
import time
from urllib.error import HTTPError
from urllib.parse import quote
from urllib.request import Request

import monitoring
from config import PORTS, run
from stack import HTTP


def read(service, path):
    port = monitoring.ports()[service]
    with HTTP.open(f"http://127.0.0.1:{port}" + path, timeout=6) as response:
        return json.load(response)


def query(expr):
    return read("prometheus", "/api/v1/query?query=" + quote(expr))["data"]["result"]


def eventually(check, seconds=75):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        try:
            if check():
                return
        except (OSError, TimeoutError):
            pass
        time.sleep(2)
    raise AssertionError("Timed out waiting for " + check.__name__)


def verify(local, full, buyer, wallet, call):
    assert local.disposable
    cfg = json.loads(local.file.read_text())
    ids = {k: v[0] for k, v in local.inventory().items()}
    local.dc("exec", "-T", "prometheus", "promtool", "check", "config", "/etc/dtp/prometheus.yml")
    local.dc("exec", "-T", "-w", "/etc/dtp", "prometheus", "promtool", "test", "rules", "alerts.test.yml")
    for path in (
        "actuator/prometheus",
        "actuator/metrics",
        "actuator/configprops",
        "actuator/env",
        "internal/v1/matching/next",
        "metrics",
    ):
        try:
            HTTP.open("http://127.0.0.1:8080/" + path, timeout=4)
        except HTTPError as error:
            assert error.code == 404
        else:
            raise AssertionError("Unexpected public access to " + path)
    forged = "1" * 32
    req = Request(
        "http://127.0.0.1:8080/api/v1/instruments?search=secretcanary",
        headers={"traceparent": f"00-{forged}-2222222222222222-01", "baggage": "key=secretcanary"},
    )
    with HTTP.open(req, timeout=5) as response:
        assert response.headers["X-Request-ID"]
    expected = set(PORTS).intersection(ids)

    def scraped():
        targets = read("prometheus", "/api/v1/targets")["data"]["activeTargets"]
        return {t["labels"]["service"] for t in targets if t["health"] == "up"} == expected and len(
            targets
        ) == len(expected)

    eventually(scraped)
    print("Healthy scrape targets", len(expected), flush=True)
    assert {d["uid"] for d in read("grafana", "/api/datasources")} == {"dtp-prom", "dtp-tempo"}

    def mutations_visible():
        return query("dtp_reservation_total") and query(
            'http_server_request_duration_seconds_count{http_route="/api/v1/orders",http_request_method="POST"}'
        )

    eventually(mutations_visible)
    for uid in ("platform", "async", "trading", "gateway"):
        panels = read("grafana", "/api/dashboards/uid/dtp-" + uid)["dashboard"]["panels"]
        results = [query(p["targets"][0]["expr"]) for p in panels]
        assert any(results), uid

    if full:

        def audited():
            return query('audit_records_total{outcome="PROCESSED"} >= 5') and query(
                'dtp_publication_total{outcome="published"} >= 5'
            )

        eventually(audited)
        assert query("dtp_matching_total") and query("dtp_settlement_total")
        # Only inspect the trace header, never print event payloads.
        headers = local.dc(
            "exec",
            "-T",
            "kafka",
            "kafka-console-consumer",
            "--bootstrap-server",
            "localhost:9092",
            "--topic",
            "dtp.orders.v1",
            "--from-beginning",
            "--max-messages",
            "1",
            "--timeout-ms",
            "10000",
            "--property",
            "print.value=false",
            "--property",
            "print.headers=true",
        )
        assert re.search(r"traceparent:00-[a-f0-9]{32}-[a-f0-9]{16}-01", headers)

    def settled():
        return query("dtp_workflow_settlements == 0") and query("dtp_workflow_paused == 0")

    eventually(settled)
    secrets = [
        buyer,
        "secretcanary",
        "@example.org",
        *json.loads((local.state / "credentials").read_text()).values(),
    ]

    def safe(value):
        assert all(item not in value for item in secrets)

    safe(json.dumps(read("prometheus", "/api/v1/series?match%5B%5D=" + quote('{job="dtp"}'))))

    def canary_arrived():
        logs = run("docker", "logs", "--tail", "100", ids["api-gateway"])
        return logs.count('"operation":"SERVER instruments"') >= 2

    eventually(canary_arrived)
    operations = {}
    for name in sorted(expected):
        logs = run("docker", "logs", "--tail", "500", ids[name])
        safe(logs)
        for line in logs.splitlines():
            if line.startswith('{"timestamp":'):
                row = json.loads(line)
                assert row["trace_id"] != forged
                operations.setdefault((name, row["operation"]), row["trace_id"])
    required = {
        "register": {"user-service"},
        "login": {"user-service"},
        "deposit": {"account-service"},
        "orders": {"order-service", "account-service"},
        "cancel": {"order-service", "account-service"},
    }
    if full:
        required.update(
            matching={"matching-engine-service"}, settlements={"matching-engine-service", "account-service"}
        )
    for operation, downstream in required.items():
        source = "order-service" if operation in ("matching", "settlements") else "api-gateway"
        trace = operations[(source, "SERVER " + operation)]

        def correlated():
            payload = read("tempo", "/api/traces/" + trace)
            safe(json.dumps(payload))
            names = {
                a["value"]["stringValue"]
                for b in payload["batches"]
                for a in b["resource"]["attributes"]
                if a["key"] == "service.name"
            }
            return (downstream | {source}) <= names

        eventually(correlated)
        print("Verified trace", operation, flush=True)
    if not full:
        for service in ("tempo", "prometheus", "grafana"):
            run("docker", "stop", "-t", "15", ids[service])
        try:
            for expected_status in (201, 200):
                call(wallet + "/deposit", expected_status, {"amount": 1}, buyer, "monitoring-outage")
            assert call(wallet, 200, token=buyer)["availableBalance"] == 1001
        finally:
            run("docker", "start", ids["tempo"], ids["prometheus"], ids["grafana"])
        monitoring.wait_ready(cfg)
        eventually(scraped)
        eventually(correlated)
        print("Telemetry outage, deposit replay and trace persistence passed", flush=True)
