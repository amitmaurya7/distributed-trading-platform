"""Run only against resources created here. Never read a user's kubeconfig."""

import argparse
import base64
import contextlib
from http.client import HTTPConnection, HTTPException
import json
import os
import secrets
import subprocess
import tempfile
import time
from validate import (
    ROOT,
    REV,
    APPS,
    PORTS,
    PG,
    WEB,
    USER,
    ENGINE,
    GATEWAY,
    ACCOUNT,
    ORDER,
    TOKENS,
    resources,
    render,
    verify,
)

NODE = "kindest/node:v1.34.0@sha256:7416a61b42b1662ca6ca89f02028ac133a309a2a30ba309614e8ec94d976dc5a"
SEED = (ROOT / "services/market-data-service/src/test/resources/simulated-instruments.sql").read_text()


def run(*args, timeout=90, probing=False, **opts):
    # Command output may include secrets, JDBC diagnostics or resolved manifests.
    try:
        return subprocess.run(
            args, check=True, text=True, capture_output=True, timeout=timeout, **opts
        ).stdout.strip()
    except subprocess.SubprocessError:
        operation = args[5] if args[0] == "kubectl" and len(args) > 5 and args[3] == "-n" else args[1]
        if not probing:
            print(f"::error::{args[0]} {operation} failed", flush=True)
        raise RuntimeError(f"{args[0]} {operation} failed") from None


def wait(probe, seconds=180):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        try:
            if probe():
                return
        except (RuntimeError, OSError, HTTPException):
            pass
        time.sleep(2)
    raise RuntimeError("Readiness deadline exceeded")


def material(root, namespace="dtp-lab", database=False):
    data = {"db-login": {"DB_USERNAME": "dtp", "DB_PASSWORD": secrets.token_hex(32)}}
    if database:
        data["db-login"]["DB_USERNAME"] = "dtp_app"
        data["migration-login"] = {
            "SPRING_FLYWAY_USER": "dtp",
            "SPRING_FLYWAY_PASSWORD": secrets.token_hex(32),
        }
    for name, (key, _) in TOKENS.items():
        data[name] = {
            key: base64.b64encode(os.urandom(32)).decode() if name == "jwt" else secrets.token_hex(32)
        }
    trust = root / "service-trust"
    trust.mkdir()
    ca = trust / "ca.crt"
    run(
        "openssl",
        "req",
        "-x509",
        "-newkey",
        "rsa:2048",
        "-nodes",
        "-days",
        "2",
        "-subj",
        "/CN=Disposable",
        "-keyout",
        root / "ca.key",
        "-out",
        ca,
        "-addext",
        "basicConstraints=critical,CA:TRUE",
    )
    run(
        "keytool",
        "-importcert",
        "-noprompt",
        "-alias",
        "lab",
        "-file",
        ca,
        "-keystore",
        trust / "ca.jks",
        "-storetype",
        "JKS",
        "-storepass:env",
        "TEMP_STORE",
        env={**os.environ, "TEMP_STORE": secrets.token_hex(16)},
    )
    for n in (*APPS, PG) if database else APPS:
        if n == WEB:
            continue
        folder = root / (n + "-tls")
        folder.mkdir()
        run(
            "openssl",
            "req",
            "-newkey",
            "rsa:2048",
            "-nodes",
            "-subj",
            "/CN=" + n,
            "-keyout",
            folder / "tls.key",
            "-out",
            root / "request",
        )
        ext = root / "extension"
        ext.write_text(f"subjectAltName=DNS:{n},DNS:{n}.{namespace}.svc\nextendedKeyUsage=serverAuth\n")
        run(
            "openssl",
            "x509",
            "-req",
            "-in",
            root / "request",
            "-CA",
            ca,
            "-CAkey",
            root / "ca.key",
            "-set_serial",
            str(secrets.randbits(120) + 1),
            "-days",
            "1",
            "-extfile",
            ext,
            "-out",
            folder / "tls.crt",
        )
        from boundaries import certificate

        certificate(ca, n, folder)
        run("openssl", "x509", "-checkend", "3600", "-noout", "-in", folder / "tls.crt")
    return data


def http(path, status=200, body=None, token=None, key=None):
    headers = {"Origin": "http://127.0.0.1:18080"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if key:
        headers["Idempotency-Key"] = key
    if body:
        headers["Content-Type"] = "application/json"
    with contextlib.closing(HTTPConnection("127.0.0.1", 18080, timeout=20)) as client:
        client.request(
            "POST" if body or path.endswith("/cancel") else "GET",
            path,
            json.dumps(body) if body else None,
            headers,
        )
        r = client.getresponse()
        payload = r.read()
        if r.status != status:
            raise RuntimeError(f"Expected {status}, received {r.status}")
        if path.startswith("/api/"):
            assert "no-store" in r.getheader("Cache-Control", "")
            return json.loads(payload) if status < 400 else None
        return payload


def exercise():
    wait(lambda: http("/healthz") == b"ok")
    page = http("/portfolio")
    assert b'id="root"' in page and b"/assets/" in page
    for path in ("/actuator/env", "/internal/v1/matching/next", "/api/v1/internal/test"):
        http(path, 404)
    base = "/api/v1/"
    http(base + "users/me", 401)
    login = dict(email=secrets.token_hex(12) + "@example.org", password=secrets.token_hex(20))
    http(base + "users/register", 201, dict(firstName="Demo", **login))
    rejected = secrets.token_hex(20)
    http(base + "auth/login", 401, dict(login, password=rejected))
    token = http(base + "auth/login", 200, login)["accessToken"]
    account = http(base + "accounts", 201, {"accountType": "CASH"}, token)["id"]
    wallet = base + f"accounts/{account}"
    for code in (201, 200):
        http(wallet + "/deposit", code, {"amount": 1000}, token, "fund")
    stock = http(base + "instruments?search=TCS")["content"][0]["id"]
    bid = dict(
        accountId=account, instrumentId=stock, orderType="LIMIT", orderSide="BUY", quantity=2, price=100
    )
    order = http(base + "orders", 201, bid, token, "bid")
    path = base + "orders/" + str(order["id"])
    assert http(path, token=token)["status"] == "PENDING"
    assert http(wallet, token=token)["blockedBalance"] == 200
    assert http(path + "/cancel", token=token)["status"] == "CANCELLED"
    final = http(wallet, token=token)
    assert final["blockedBalance"] == 0 and final["availableBalance"] == 1000
    print("SPA, proxy, authentication, replay, reservation, cancellation and wallet passed", flush=True)
    return [login["email"], login["password"], token, rejected]


def docker(root, name, res, data):
    ids = {}
    for folder in root.iterdir():
        if folder.is_dir():
            folder.chmod(0o755)
            for f in folder.iterdir():
                f.chmod(0o444)
    run("docker", "network", "create", name)
    try:
        for n in (PG, *APPS):
            print("Starting", n, flush=True)
            pod = res["Deployment", n]["spec"]["template"]["spec"]
            c = pod["containers"][0]
            opts = [
                "--network",
                name,
                "--network-alias",
                n,
                "--read-only",
                "--cap-drop=ALL",
                "--security-opt=no-new-privileges",
                "--tmpfs",
                "/tmp:rw,size=64m,mode=1777",
            ]
            env = {}
            if n == PG:
                env = dict(
                    POSTGRES_DB="dtp",
                    POSTGRES_USER="dtp",
                    POSTGRES_PASSWORD=data["db-login"]["DB_PASSWORD"],
                    PGDATA="/data/pg",
                )
                opts += [
                    "--user",
                    "999:999",
                    "--tmpfs",
                    "/data:rw,size=256m,uid=999",
                    "--tmpfs",
                    "/var/run/postgresql:rw,uid=999",
                ]
            else:
                for item in c.get("envFrom", []):
                    if "secretRef" in item:
                        env.update(data[item["secretRef"]["name"]])
                    else:
                        env.update(res["ConfigMap", item["configMapRef"]["name"]]["data"])
                env.update({v["name"]: v["value"] for v in c.get("env", [])})
                opts += ["-v", str(root / "service-trust") + ":/trust:ro"]
                if n == WEB:
                    opts += ["-p", "127.0.0.1:18080:8080"]
                else:
                    opts += ["-v", str(root / (n + "-tls")) + ":/tls:ro", "--memory=768m", "--cpus=2"]
            for k in env:
                opts += ["-e", k]
            ident = ids[n] = run(
                "docker", "run", "-d", *opts, c["image"], env={**os.environ, **env}, timeout=180
            )

            def probe():
                if run("docker", "inspect", "-f", "{{.State.Running}}", ident) != "true":
                    raise ValueError(n + " exited")
                if n == PG:
                    return "accepting" in run(
                        "docker", "exec", ident, "pg_isready", "-h", "127.0.0.1", "-U", "dtp"
                    )
                if n == WEB:
                    return http("/healthz") == b"ok"
                return '"UP"' in run(
                    "docker",
                    "exec",
                    ident,
                    "curl",
                    "--noproxy",
                    "*",
                    "-fsS",
                    "--max-time",
                    "4",
                    "--cacert",
                    "/trust/ca.crt",
                    f"https://{n}:{PORTS[n]}/actuator/health",
                )

            wait(probe)
            if n == USER:
                run(
                    "docker",
                    "exec",
                    "-i",
                    ids[PG],
                    "psql",
                    "-U",
                    "dtp",
                    "-v",
                    "ON_ERROR_STOP=1",
                    input=SEED,
                )
        bad = subprocess.run(
            [
                "docker",
                "exec",
                ids[USER],
                "curl",
                "--noproxy",
                "*",
                "--silent",
                "--max-time",
                "5",
                "--cacert",
                "/trust/ca.crt",
                "https://localhost:8081/actuator/health",
            ],
            capture_output=True,
        )
        assert bad.returncode == 60
        exercise()
    finally:
        for ident in reversed(ids.values()):
            run("docker", "stop", "-t", "45", ident)
            run("docker", "rm", "-v", ident)
        run("docker", "network", "rm", name)


def kind(root, name, text, data, persistent=False):
    namespace = "dtp-persistent" if persistent else "dtp-lab"
    database = "StatefulSet" if persistent else "Deployment"
    # Never mutate the current context. Kind gets a unique name and its own kubeconfig.
    if "v0.30.0" not in run("kind", "version"):
        raise RuntimeError("Use Kind v0.30.0")
    if run("docker", "info", "--format", "{{.CgroupDriver}}") == "none":
        raise RuntimeError("Kind needs delegated cgroups. Use an isolated Linux runner.")
    os.environ["KUBECONFIG"] = str(root / "kubeconfig")
    context = "kind-" + name

    def kube(*args, **kw):
        return run("kubectl", "--context", context, "-n", namespace, *args, **kw)

    def apply(doc):
        kube("apply", "--server-side", "-f", "-", input=json.dumps(doc))

    def ready(n):
        print("Waiting for", n, flush=True)
        if os.getenv("GITHUB_ACTIONS") and n in (PG, USER, WEB):
            print(f"::notice::Checking {n}", flush=True)
        if persistent and n == PG:
            kube("wait", "--for=condition=Ready", "pod/postgres-0", "--timeout=300s", timeout=320)
            return
        kube(
            "rollout",
            "status",
            "deployment/" + n,
            "--timeout=300s",
            timeout=320,
        )

    res = resources(text)
    assert name not in run("kind", "get", "clusters").split()
    print("Creating private Kind cluster", name, flush=True)
    try:
        run("kind", "create", "cluster", "--name", name, "--image", NODE, "--wait", "120s", timeout=360)
        images = [
            res[database if n == PG else "Deployment", n]["spec"]["template"]["spec"]["containers"][0][
                "image"
            ]
            for n in PORTS
        ]
        # Digest references need the original index/manifest in containerd.
        print("Loading application images", flush=True)
        run("kind", "load", "docker-image", "--name", name, *images[:-1], timeout=480)
        run("docker", "exec", name + "-control-plane", "crictl", "pull", images[-1], timeout=150)
        run(
            "kubectl",
            "--context",
            context,
            "apply",
            "-f",
            "-",
            input=json.dumps(res["Namespace", namespace]),
        )
        for key, values in data.items():
            apply(
                dict(
                    apiVersion="v1",
                    kind="Secret",
                    metadata={"name": key},
                    data={k: base64.b64encode(v.encode()).decode() for k, v in values.items()},
                )
            )
        for folder in root.iterdir():
            if folder.is_dir() and (folder.name.endswith("-tls") or folder.name == "service-trust"):
                apply(
                    dict(
                        apiVersion="v1",
                        kind="Secret",
                        metadata={"name": folder.name},
                        data={f.name: base64.b64encode(f.read_bytes()).decode() for f in folder.iterdir()},
                    )
                )
        for (typ, _), doc in res.items():
            if typ not in ("Deployment", "Namespace", "StatefulSet"):
                apply(doc)
        if persistent:
            from recovery import evidence
            from persistent import bootstrap, drill

            bootstrap(res, apply, kube)
        for n in (PG, USER):
            if n != PG or not persistent:
                apply(res["Deployment", n])
            ready(n)
        kube(
            "exec",
            "-i",
            database.lower() + "/postgres",
            "--",
            "psql",
            "-v",
            "ON_ERROR_STOP=1",
            "-U",
            "dtp",
            input=SEED,
        )
        if persistent:
            dbcmd = ["kubectl", "--context", context, "-n", namespace, "exec", "-i", "postgres-0", "--"]
            from recovery import runtime_grants

            runtime_grants(dbcmd)
            evidence(dbcmd)
            assert REV in kube(
                "get", "deployment/user-service", "-o", "jsonpath={.spec.template.spec.containers[0].image}"
            )
        for n in APPS:
            if n not in (USER, GATEWAY, WEB):
                apply(res["Deployment", n])
        for n in APPS:
            if n not in (USER, GATEWAY, WEB, ENGINE):
                ready(n)
        for n in (GATEWAY, WEB):
            apply(res["Deployment", n])
            ready(n)
        assert not kube("get", "pods", "-l", "app=" + ENGINE, "-o", "name")
        from boundaries import network_control

        network_control(kube)
        # Stock Kind may accept NetworkPolicy without enforcing it. Test a forbidden edge.
        result = kube(
            "exec",
            "deployment/user-service",
            "--",
            "sh",
            "-c",
            "curl --noproxy '*' -fsS --max-time 5 --cacert /trust/ca.crt https://api-gateway:8080/actuator/health >/dev/null && echo OPEN || echo BLOCKED",
        )
        print("::notice::User to gateway negative probe", result, flush=True)
        if result == "OPEN":
            print(
                "::warning::Kind accepted policies but did not block the denied connection. Require an enforcing CNI before shared use.",
                flush=True,
            )
        with subprocess.Popen(
            [
                "kubectl",
                "--context",
                context,
                "-n",
                namespace,
                "port-forward",
                "--address",
                "127.0.0.1",
                "svc/frontend",
                "18080:8080",
            ],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        ) as forward:
            try:
                wait(lambda: forward.poll() is None and http("/healthz") == b"ok", 30)
                with contextlib.closing(HTTPConnection("127.0.0.1", 18080, timeout=5)) as client:
                    client.request("GET", "/api/v1/instruments", headers={"Host": "unapproved.invalid"})
                    assert client.getresponse().status == 421
                markers = exercise()
                markers.extend(v for values in data.values() for v in values.values() if len(v) > 16)
                markers.extend(
                    [
                        "PRIVATE KEY-----",
                        '"availableBalance":',
                        '"blockedBalance":',
                        "Authorization: Bearer ",
                    ]
                )
                for n in (*APPS, PG):
                    if n == ENGINE:
                        continue
                    output = kube("logs", (database.lower() if n == PG else "deployment") + "/" + n)
                    if any(value in output for value in markers):
                        raise ValueError("Sensitive output from " + n)
                if persistent:
                    drill(kube, ready, dbcmd, name)
                    return
                run(
                    "npx",
                    "--no-install",
                    "playwright",
                    "test",
                    "--config=playwright.container.config.ts",
                    cwd=ROOT / "frontend",
                    timeout=150,
                )
                print("Chromium journey through Nginx passed", flush=True)
                assert forward.poll() is None
            finally:
                forward.terminate()
        kube("rollout", "restart", "deployment/order-service")
        ready(ORDER)
        assert (
            kube(
                "exec",
                database.lower() + "/postgres",
                "--",
                "psql",
                "-U",
                "dtp",
                "-Atc",
                "select count(*)=2 and sum(available_balance)=10900 and bool_and(blocked_balance=0) from accounts",
            )
            == "t"
        )
    finally:
        run("kind", "delete", "cluster", "--name", name, timeout=150)
        assert name not in run("kind", "get", "clusters").split()


def main():
    if not __debug__:
        raise SystemExit("Assertions required")
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=["docker", "kind", "persistent"])
    mode = parser.parse_args().mode
    if os.getenv("DOCKER_HOST") or not run(
        "docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"
    ).startswith("unix://"):
        raise SystemExit("Local Docker only")
    text = render()
    verify(text, True)
    persistent = mode == "persistent"
    if persistent:
        from persistent import validate

        text = validate()
    project = "dtp-" + secrets.token_hex(8)
    os.umask(0o077)
    with tempfile.TemporaryDirectory(dir=ROOT, prefix=".dtp-test-") as directory:
        root = ROOT / directory
        data = material(root, "dtp-persistent" if persistent else "dtp-lab", persistent)
        if persistent:
            data["postgres-admin"] = {"POSTGRES_PASSWORD": secrets.token_hex(32)}
        if mode == "docker":
            docker(root, project, resources(text), data)
        else:
            kind(root, project, text, data, persistent)


if __name__ == "__main__":
    main()
