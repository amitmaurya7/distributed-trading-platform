"""Render the local overlay, check the API schema and enforce the application trust graph."""

from pathlib import Path
import re
import subprocess
import sys
import yaml

ROOT = Path(__file__).resolve().parents[2]
REV = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
PG = "postgres"
USER, ACCOUNT, MARKET, ORDER, ENGINE, PORTFOLIO, GATEWAY, WEB = APPS = (
    "user-service",
    "account-service",
    "market-data-service",
    "order-service",
    "matching-engine-service",
    "portfolio-service",
    "api-gateway",
    "frontend",
)
PORTS = dict(zip(APPS, [8081, 8082, 8083, 8084, 8085, 8086, 8080, 8080]))
PORTS[PG] = 5432
PEERS = {
    USER: [PG],
    ACCOUNT: [USER, PG],
    MARKET: [USER, PG],
    ORDER: [USER, ACCOUNT, MARKET, PORTFOLIO, PG],
    ENGINE: [USER, ORDER, ACCOUNT, PORTFOLIO, PG],
    PORTFOLIO: [USER, ACCOUNT, MARKET, PG],
    GATEWAY: [USER, ACCOUNT, MARKET, ORDER, PORTFOLIO],
    WEB: [GATEWAY],
    PG: [],
}
TOKENS = {
    "jwt": ("JWT_SECRET_BASE64", [USER]),
    "cash": ("ORDER_RESERVATION_TOKEN", [ORDER, ACCOUNT]),
    "shares": ("ORDER_SHARE_TOKEN", [ORDER, PORTFOLIO]),
    "eligibility": ("PORTFOLIO_ACCOUNT_TOKEN", [ACCOUNT, PORTFOLIO]),
    "matching": ("MATCHING_TOKEN", [ORDER, ENGINE]),
    "settlement": ("SETTLEMENT_TOKEN", [ACCOUNT, PORTFOLIO, ORDER, ENGINE]),
}


def render(overlay="local"):
    text = subprocess.check_output(
        ["kubectl", "kustomize", ROOT / "infrastructure/k8s" / overlay], text=True
    )
    return text.replace(":unbuilt", ":" + REV)


def resources(text):
    result = {}
    for doc in yaml.safe_load_all(text):
        key = (doc["kind"], doc["metadata"]["name"])
        assert key not in result and key[0] in (
            "Namespace",
            "Service",
            "Deployment",
            "StatefulSet",
            "NetworkPolicy",
            "ConfigMap",
        )
        result[key] = doc
    return result


def verify(text, local):
    from boundaries import audit

    res = resources(text)
    audit(res, "dtp-lab")
    assert not any(k == "StatefulSet" for k, _ in res)
    assert res["NetworkPolicy", "deny-default"]["spec"] == {
        "podSelector": {},
        "policyTypes": ["Ingress", "Egress"],
    }
    assert ("sslmode=verify-full" in res["ConfigMap", "database"]["data"]["DB_URL"]) == (not local)
    assert set(n for k, n in res if k == "Deployment") == set(APPS + ((PG,) if local else ()))
    assert {n for k, n in res if k == "NetworkPolicy"} == set(PORTS) | {"dns", "deny-default"}
    assert {n for k, n in res if k == "Service"} == {n for k, n in res if k == "Deployment"}
    assert res["ConfigMap", "runtime"]["data"]["SERVER_SSL_ENABLED"] == "true"
    for n, port in PORTS.items():
        policy = res["NetworkPolicy", n]["spec"]
        assert policy["podSelector"] == {"matchLabels": {"app": n}}
        for direction, field, expected in (
            ("ingress", "from", [s for s in PEERS if n in PEERS[s]]),
            ("egress", "to", PEERS[n]),
        ):
            actual = []
            for rule in policy[direction]:
                assert set(rule) == {field, "ports"}
                for peer in rule[field]:
                    s = peer["podSelector"]["matchLabels"]["app"]
                    assert rule["ports"] == [
                        {"protocol": "TCP", "port": port if field == "from" else PORTS[s]}
                    ]
                    actual.append(s)
            assert sorted(actual) == sorted(expected)
        if n == PG and not local:
            continue
        svc = res["Service", n]["spec"]
        d = res["Deployment", n]["spec"]
        pod = d["template"]["spec"]
        assert svc["type"] == "ClusterIP" and svc["selector"] == d["selector"]["matchLabels"] == d[
            "template"
        ]["metadata"]["labels"] == {"app": n}
        assert d["replicas"] == int(n != ENGINE) and d["strategy"]["type"] == "Recreate"
        assert (
            pod["securityContext"]["runAsNonRoot"]
            and pod["securityContext"]["seccompProfile"]["type"] == "RuntimeDefault"
        )
        assert not pod["automountServiceAccountToken"] and not pod.get("hostNetwork")
        assert all("hostPath" not in v for v in pod["volumes"])
        for c in pod["containers"] + pod.get("initContainers", []):
            sc = c["securityContext"]
            assert (
                sc["readOnlyRootFilesystem"]
                and not sc["allowPrivilegeEscalation"]
                and not sc.get("privileged")
            )
            assert sc["capabilities"]["drop"] == ["ALL"]
            for r in ("requests", "limits"):
                assert all(c["resources"][r][key] for key in ("cpu", "memory"))
        (c,) = pod["containers"]
        assert (
            svc["ports"] == [dict(port=port, targetPort=c["ports"][0]["name"])]
            and c["ports"][0]["containerPort"] == port
        )
        if n == PG:
            assert pod["volumes"][-1]["emptyDir"]["medium"] == "Memory"
            continue
        assert {v["secret"]["secretName"] for v in pod["volumes"] if "secret" in v} == (
            {"service-trust"} if n == WEB else {"service-trust", n + "-tls"}
        )
        assert c["readinessProbe"]["httpGet"]["scheme"] == ("HTTP" if n == WEB else "HTTPS")
        assert c["image"] == f"dtp/{n}:{REV}" and c["imagePullPolicy"] == "Never"
        assert c["readinessProbe"]["httpGet"]["path"] == ("/healthz" if n == WEB else "/actuator/health")
        for key in ("startupProbe", "livenessProbe"):
            assert c[key]["tcpSocket"]["port"] == "http"
        assert bool(pod.get("initContainers")) == (n not in [USER, WEB, GATEWAY])
        names = {x["secretRef"]["name"] for x in c.get("envFrom", []) if "secretRef" in x}
        assert names == {k for k, (_, uses) in TOKENS.items() if n in uses} | (
            {"db-login"} if PG in PEERS[n] else set()
        )
        origins = {
            entry["name"]: entry["value"]
            for entry in c.get("env", [])
            if entry["name"].endswith("_BASE_URL")
        }
        assert origins == {
            peer.replace("-service", "").replace("-", "_").upper()
            + "_SERVICE_BASE_URL": f"https://{peer}:{PORTS[peer]}"
            for peer in PEERS[n]
            if peer not in (PG, GATEWAY) and not (peer == USER and n in (ENGINE, MARKET))
        }
        for env in c.get("env", []):
            if env["name"].endswith("_ENABLED"):
                assert env["value"] == "false"


if __name__ == "__main__":
    if not __debug__:
        raise SystemExit("Assertions required")
    for f in (ROOT / "infrastructure/images").glob("*.Dockerfile"):
        s = f.read_text()
        assert (
            len(re.findall(r"^FROM [^ ]+@sha256:[a-f0-9]{64}", s, re.M)) == s.count("FROM ") >= 2
            and "USER 10001:10001" in s
        )
        assert Path(str(f) + ".dockerignore").read_text().startswith("**\n")
    for name in ("base", "local"):
        text = render(name)
        verify(text, name == "local")
        subprocess.run(
            ["kubeconform", "-strict", "-summary", "-kubernetes-version", "1.34.0"],
            input=text,
            text=True,
            check=True,
        )
