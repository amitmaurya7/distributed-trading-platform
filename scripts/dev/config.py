"""Generate a private Compose project from the repository infrastructure."""
import base64
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
WEB = ROOT / "frontend"
NODE = (WEB / ".nvmrc").read_text().strip()
INFRA = ["postgres", "zookeeper", "redis", "kafka"]
PORTS = dict(zip(["user-service", "account-service", "market-data-service", "portfolio-service",
                  "order-service", "api-gateway", "matching-engine-service"], [8081, 8082, 8083, 8086, 8084, 8080, 8085]))
SHARED = {
    "ORDER_RESERVATION_TOKEN": ("account-service", "order-service"),
    "ORDER_SHARE_TOKEN": ("portfolio-service", "order-service"),
    "PORTFOLIO_ACCOUNT_TOKEN": ("account-service", "portfolio-service"),
    "MATCHING_TOKEN": ("order-service", "matching-engine-service"),
    "SETTLEMENT_TOKEN": ("account-service", "portfolio-service", "order-service", "matching-engine-service"),
}
JWT = "JWT_SECRET_BASE64"


def run(*args, timeout=60, **kwargs):
    # Never echo commands, stderr or environment (Compose can include resolved credentials).
    try:
        return subprocess.run(args, capture_output=True, text=True, timeout=timeout, check=True, **kwargs).stdout.strip()
    except (OSError, subprocess.SubprocessError):
        raise RuntimeError(f"{args[0]} failed or timed out. Check installation, permissions and connectivity.") from None


def prerequisites():
    for tool in ("docker", "java", "node", "npm", "sh"):
        if not shutil.which(tool):
            raise RuntimeError(f"Install {tool} and check PATH")
    if not run("java", "--version").splitlines()[0].split()[1].startswith("21."):
        raise RuntimeError("Use Java 21")
    if run("node", "-v") != "v" + NODE or not run("npm", "-v").startswith("11."):
        raise RuntimeError(f"Use Node {NODE} and npm 11")
    if not re.match(r"v?(2\.(2[4-9]|[3-9]\d)|[3-9])\.", run("docker", "compose", "version", "--short")):
        raise RuntimeError("Install Docker Compose 2.24+")
    arch = run("docker", "info", "--format", "{{.Architecture}}")
    if arch in ("aarch64","arm64"):
        return "arm64"
    if arch == "x86_64":
        return "x64"
    raise RuntimeError("Use a local x86_64 or arm64 Docker daemon")


def credentials(path):
    if not path.exists():
        data = {key: secrets.token_hex(32) for key in [*SHARED, "DB_PASSWORD"]}
        data[JWT] = base64.b64encode(secrets.token_bytes(32)).decode()
        with path.open("x") as out:
            os.chmod(path, 0o600)
            json.dump(data, out)
    if path.is_symlink() or path.stat().st_mode & 0o077:
        raise RuntimeError("Protect credentials with chmod 600")
    data = json.loads(path.read_text())
    raw = [base64.b64decode(data[JWT], validate=True)]
    for key in [*SHARED, "DB_PASSWORD"]:
        if not re.fullmatch("[a-f0-9]{64}", data.get(key, "")):
            raise RuntimeError("Missing or invalid " + key)
        raw.append(bytes.fromhex(data[key]))
    if len(raw[0]) != 32 or len(set(raw)) != len(raw):
        raise RuntimeError("Invalid or reused secret material")
    return data


def environment(service, data, full):
    if service == "api-gateway":
        return {"GATEWAY_BIND": "0.0.0.0", "GATEWAY_CORS_ORIGINS": "http://localhost:5173"}
    env = dict(DB_URL="jdbc:postgresql://postgres:5432/dtp", DB_USERNAME="dtp", DB_PASSWORD=data["DB_PASSWORD"],
               SPRING_JPA_SHOW_SQL="false", SERVER_ADDRESS="127.0.0.1")
    if service == "user-service":
        env[JWT] = data[JWT]
    for key, readers in SHARED.items():
        if service in readers and (full or not key.startswith(("MATCHING", "SETTLEMENT"))):
            env[key] = data[key]
    if service == "order-service":
        env.update(MATCHING_ENABLED=str(full).lower(), MATCHING_PARTIAL_ENABLED=str(full).lower())
    if service == "matching-engine-service":
        env.update(MATCHING_ENABLED="true", SETTLEMENT_ENABLED="true")
    return env


def build(state, arch, modules):
    for name in modules:
        folder = ROOT / "services" / name
        print("Packaging", name, flush=True)
        if "Java version: 21." not in run("sh", "mvnw", "-v", cwd=folder):
            raise RuntimeError("Point JAVA_HOME at JDK 21")
        # Isolate clean builds from IDE output and CI coverage reports.
        with tempfile.TemporaryDirectory(dir=state) as tmp:
            for file in ("mvnw", "pom.xml"):
                shutil.copyfile(folder / file, Path(tmp) / file)
            for sub in (".mvn", "src"):
                shutil.copytree(folder / sub, Path(tmp) / sub)
            run("sh", "mvnw", "-B", "-ntp", "package", "-DskipTests", cwd=tmp, timeout=600)
            jar, = (Path(tmp) / "target").glob("*.jar")
            shutil.copyfile(jar, state / (name + ".jar"))
    app = state / "app"
    app.mkdir(exist_ok=True)
    for name in ("index.html", "package.json", "package-lock.json", "tsconfig.json", "vite.config.ts"):
        shutil.copyfile(WEB / name, app / name)
    print("Installing locked dashboard dependencies", flush=True)
    run("npm", "ci", "--os=linux", "--cpu=" + arch, "--libc=glibc", "--no-audit", cwd=app, timeout=360)


def compose(state, project, data, full, disposable):
    base = ROOT / "infrastructure/docker/docker-compose.yml"
    cfg = json.loads(run("docker", "compose", "--env-file", os.devnull, "-p", project, "-f", base,
                         "config", "--format", "json", env=dict(os.environ, POSTGRES_DB="dtp",
                         POSTGRES_USER="dtp", POSTGRES_PASSWORD=data["DB_PASSWORD"])))
    services = cfg["services"]
    probes = {"postgres": "pg_isready -U dtp -d dtp -h localhost",
              "redis": "redis-cli ping | grep -q PONG",
              "zookeeper": "cub zk-ready localhost:2181 4",
              "kafka": "cub kafka-ready -b localhost:9092 1 6"}
    for name in INFRA:
        svc = services[name]
        del svc["container_name"], svc["ports"], svc["restart"]
    if disposable:
        del services["postgres"]["volumes"], cfg["volumes"]
        services["postgres"]["tmpfs"] = ["/var/lib/postgresql/data"]
    services["kafka"]["environment"]["KAFKA_ZOOKEEPER_CONNECT"] = "zookeeper:2181"
    # One network namespace keeps internal HTTP loopback-only without custom TLS exceptions.
    services["redis"]["ports"] = ["127.0.0.1:8080:8080", "127.0.0.1:5173:5173"]
    for name, port in PORTS.items():
        if port == 8085 and not full:
            continue
        services[name] = dict(image="eclipse-temurin:21-jdk", network_mode="service:redis",
                              volumes=[f"{state}/{name}.jar:/app.jar:ro"],
                              command=["java", "-XX:TieredStopAtLevel=1", "-Xmx300m", "-jar", "/app.jar"],
                              environment=environment(name, data, full))
        probes[name] = f'curl -fsS --max-time 3 http://127.0.0.1:{port}/actuator/health | grep -q \'"status":"UP"\''
    services["frontend"] = dict(image=f"node:{NODE}-bookworm-slim", network_mode="service:redis",
                                working_dir="/app", user=f"{os.getuid()}:{os.getgid()}", init=True,
                                volumes=[f"{state}/app:/app", f"{WEB}/src:/app/src:ro"],
                                environment={"GATEWAY_PROXY": "http://127.0.0.1:8080"},
                                command=["node", "node_modules/vite/bin/vite.js", "--strictPort", "--host", "0.0.0.0"])
    probes["frontend"] = """node -e "fetch('http://127.0.0.1:5173').then(r=>r.text()).then(t=>process.exit(t.includes('/src/main.tsx')?0:1))" """
    for name, svc in services.items():
        svc["labels"] = {"dtp.owner": project}
        svc["logging"] = {"driver": "local", "options": {"max-size": "2m", "max-file": "2"}}
        svc["healthcheck"] = dict(test=["CMD-SHELL", probes[name]], interval="15s", start_period="100s",
                                  start_interval="3s", timeout="12s", retries=3)
    return cfg
