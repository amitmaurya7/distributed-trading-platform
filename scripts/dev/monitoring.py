"""Opt-in composition only. All receivers live beside the applications on loopback."""

import hashlib
import json
import os
from pathlib import Path
import shutil
import time
from urllib.request import urlopen

from config import PORTS, ROOT, run

BASE = ROOT / "infrastructure/observability"
IMAGES = {
    "tempo": "grafana/tempo:2.9.0",
    "alertmanager": "prom/alertmanager:v0.28.1",
    "prometheus": "prom/prometheus:v3.5.0",
    "grafana": "grafana/grafana:12.3.1",
}
UI = {"tempo": 3200, "alertmanager": 9093, "prometheus": 9090, "grafana": 3000}
READY = {"tempo": "/ready", "alertmanager": "/-/ready", "prometheus": "/-/ready", "grafana": "/api/health"}
SHA = "b23e5ab7f5fb4f58826c6d2c31ea637825c7190652a9d47d86692e37e615a0d5"
URL = "https://repo.maven.apache.org/maven2/io/opentelemetry/javaagent/opentelemetry-javaagent/2.23.0/opentelemetry-javaagent-2.23.0.jar"


def ports():
    result = {k: int(os.getenv("DTP_" + k.upper() + "_PORT", v)) for k, v in UI.items()}
    if len(set(result.values()) | {8080, 5173}) != 6 or not all(1024 <= v <= 65535 for v in result.values()):
        raise RuntimeError("Use distinct unprivileged monitoring ports")
    return result


def prepare(state):
    agent = state / "agent.jar"
    if not agent.exists():
        with urlopen(URL, timeout=45) as response:
            agent.write_bytes(response.read(32 * 1024 * 1024))
    if hashlib.sha256(agent.read_bytes()).hexdigest() != SHA:
        raise RuntimeError("Agent checksum mismatch. Inspect cached agent.jar before retrying")
    run(
        "sh",
        "mvnw",
        "-B",
        "-ntp",
        "-f",
        BASE / "agent/pom.xml",
        "clean",
        "verify",
        cwd=ROOT / "services/api-gateway",
        timeout=360,
    )
    shutil.copyfile(BASE / "agent/target/policy.jar", state / "policy.jar")


def configure(cfg, state, full, events=False):
    project = cfg["name"]
    services = cfg["services"]
    folder = state / "monitoring"
    shutil.copytree(BASE / "monitoring", folder, dirs_exist_ok=True)
    targets = []
    for name, port in PORTS.items():
        if name not in services:
            continue
        metrics = port + 2000
        service = services[name]
        service["volumes"].extend([f"{state}/{file}:/{file}:ro" for file in ("agent.jar", "policy.jar")])
        service["command"].insert(1, "-javaagent:/agent.jar")
        service["environment"].update(
            OTEL_SERVICE_NAME=name,
            OTEL_JAVAAGENT_EXTENSIONS="/policy.jar",
            OTEL_METRICS_EXPORTER="prometheus",
            OTEL_EXPORTER_PROMETHEUS_HOST="127.0.0.1",
            OTEL_EXPORTER_PROMETHEUS_PORT=str(metrics),
            OTEL_INSTRUMENTATION_MICROMETER_ENABLED="true",
            OTEL_PROPAGATORS="tracecontext",
            OTEL_LOGS_EXPORTER="none",
            OTEL_EXPORTER_OTLP_ENDPOINT="http://127.0.0.1:4318",
            OTEL_EXPORTER_OTLP_PROTOCOL="http/protobuf",
            OTEL_EXPORTER_OTLP_TIMEOUT="1500",
            OTEL_BSP_MAX_QUEUE_SIZE="1024",
            OTEL_BSP_MAX_EXPORT_BATCH_SIZE="128",
            OTEL_BSP_SCHEDULE_DELAY="1000",
            OTEL_JAVAAGENT_LOGGING="none",
            OTEL_INSTRUMENTATION_JDBC_ENABLED="false",
            OTEL_INSTRUMENTATION_HIBERNATE_ENABLED="false",
            SPRING_APPLICATION_JSON=json.dumps(
                {"management.metrics.distribution.slo.gateway.requests": "50ms,100ms,250ms,500ms,1s,2s,5s"}
            ),
            LOGGING_PATTERN_CONSOLE='{"severity":"%level","service":"' + name + '","timestamp":"%d{ISO8601}",'
            '"operation":"runtime","trace_id":"%X{trace_id}","span_id":"%X{span_id}"}%nopex%n',
            LOGGING_LEVEL_ROOT="WARN",
            SPRING_MAIN_BANNER_MODE="off",
        )
        targets.append(
            {
                "targets": [f"127.0.0.1:{metrics}"],
                "labels": {
                    "service": name,
                    "mode": "full" if full else "demo",
                    "events": "on" if events else "off",
                },
            }
        )
    services["order-service"]["environment"]["DTP_OBSERVABILITY"] = "true"
    if events:
        services["kafka"]["environment"]["KAFKA_ADVERTISED_LISTENERS"] = "PLAINTEXT://kafka:9092"
        services["matching-engine-service"]["environment"].update(
            OUTBOX_ENABLED="true",
            AUDIT_ENABLED="true",
            KAFKA_BOOTSTRAP_SERVERS="kafka:9092",
            OUTBOX_SECURITY_PROTOCOL="PLAINTEXT",
            AUDIT_SECURITY_PROTOCOL="PLAINTEXT",
        )
    (folder / "targets.json").write_text(json.dumps(targets))
    commands = {
        "prometheus": [
            "--config.file=/etc/dtp/prometheus.yml",
            "--storage.tsdb.path=/data",
            "--storage.tsdb.retention.time=24h",
            "--storage.tsdb.retention.size=512MB",
        ],
        "tempo": ["-config.file=/etc/dtp/tempo.yml"],
        "alertmanager": [
            "--config.file=/etc/dtp/alertmanager.yml",
            "--storage.path=/data",
            "--data.retention=24h",
            "--cluster.listen-address=",
        ],
    }
    for name, host in ports().items():
        services["redis"]["ports"].append(f"127.0.0.1:{host}:{UI[name]}")
        data = state / name
        data.mkdir(exist_ok=True)
        svc = dict(
            image=IMAGES[name],
            network_mode="service:redis",
            labels={"dtp.owner": project},
            user=f"{os.getuid()}:{os.getgid()}",
            cap_drop=["ALL"],
            security_opt=["no-new-privileges:true"],
            volumes=[f"{folder}:/etc/dtp:ro", f"{data}:/data"],
            mem_limit="512m",
            logging=services["redis"]["logging"],
        )
        if name == "grafana":
            svc["environment"] = dict(
                GF_PATHS_DATA="/data",
                GF_PATHS_PLUGINS="/data/plugins",
                GF_PATHS_PROVISIONING="/etc/dtp/provisioning",
                GF_AUTH_ANONYMOUS_ENABLED="true",
                GF_AUTH_ANONYMOUS_ORG_ROLE="Viewer",
                GF_SECURITY_DISABLE_INITIAL_ADMIN_CREATION="true",
                GF_AUTH_DISABLE_LOGIN_FORM="true",
                GF_ANALYTICS_REPORTING_ENABLED="false",
                GF_ANALYTICS_CHECK_FOR_UPDATES="false",
                GF_PLUGINS_PREINSTALL_DISABLED="true",
                GF_USERS_ALLOW_SIGN_UP="false",
            )
        else:
            svc["command"] = commands[name]
        services[name] = svc


def healthy(name, cfg):
    binding = next(b for b in cfg["services"]["redis"]["ports"] if b.endswith(":" + str(UI[name])))
    try:
        with urlopen("http://127.0.0.1:" + binding.split(":")[1] + READY[name], timeout=2) as response:
            return response.status == 200
    except OSError:
        return False


def wait_ready(cfg):
    for _ in range(60):
        if all(healthy(name, cfg) for name in UI):
            return
        time.sleep(1)
    raise RuntimeError("Monitoring readiness failed. Check Docker resources and logs.")
