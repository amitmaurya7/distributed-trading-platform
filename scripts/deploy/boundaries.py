"""Static workload policy, offline TLS checks and bounded disposable network controls."""

import re
import subprocess
from validate import TOKENS, PEERS, USER, PG, ORDER


def audit(res, namespace):
    if not __debug__:
        raise ValueError("Policy checks require assertions")
    assert (
        res["Namespace", namespace]["metadata"]["labels"]["pod-security.kubernetes.io/enforce"]
        == "restricted"
    )
    for (kind, name), obj in res.items():
        if kind == "Namespace":
            assert name == namespace
            continue
        assert obj["metadata"]["namespace"] == namespace
        if kind == "ConfigMap":
            assert not obj.get("binaryData")
            assert not any(
                re.search(r"PASSWORD|SECRET|TOKEN|PRIVATE_KEY$", key)
                and key != "SERVER_SSL_CERTIFICATE_PRIVATE_KEY"
                for key in obj["data"]
            )
            assert all("PRIVATE KEY-----" not in value for value in obj["data"].values())
            if "SERVER_SSL_CERTIFICATE_PRIVATE_KEY" in obj["data"]:
                assert obj["data"]["SERVER_SSL_CERTIFICATE_PRIVATE_KEY"] == "file:/tls/tls.key"
        if kind == "Service":
            assert obj["spec"]["type"] == "ClusterIP" and not obj["spec"].get("externalIPs")
        if kind not in ("Deployment", "StatefulSet"):
            continue
        pod = obj["spec"]["template"]["spec"]
        assert not any(
            pod.get(k)
            for k in [
                "hostNetwork",
                "hostPID",
                "hostIPC",
                "serviceAccountName",
                "automountServiceAccountToken",
            ]
        )
        assert pod["automountServiceAccountToken"] is False
        assert pod["securityContext"]["seccompProfile"]["type"] == "RuntimeDefault"
        assert pod["securityContext"]["runAsNonRoot"] and pod["securityContext"]["runAsUser"] > 0
        for volume in pod["volumes"]:
            assert set(volume) - {"name"} in ({"secret"}, {"emptyDir"}, {"configMap"})
            if "secret" in volume:
                assert volume["secret"]["defaultMode"] == 0o440
                assert volume["secret"]["secretName"] in (name + "-tls", "service-trust")
        for c in pod["containers"] + pod.get("initContainers", []):
            sc = c["securityContext"]
            assert (
                sc["readOnlyRootFilesystem"]
                and not sc.get("privileged")
                and not sc["allowPrivilegeEscalation"]
            )
            assert sc["capabilities"] == {"drop": ["ALL"]}
            assert not any(p.get("hostPort") for p in c.get("ports", []))
            refs = [e["secretRef"]["name"] for e in c.get("envFrom", []) if "secretRef" in e]
            keyed = {
                e["name"]: e["valueFrom"]["secretKeyRef"] for e in c.get("env", []) if "valueFrom" in e
            }
            if c in pod.get("initContainers", []):
                assert not refs and not keyed and all(v["name"] == "trust" for v in c["volumeMounts"])
            elif name == PG:
                expected = {
                    "POSTGRES_USER": ("db-login", "DB_USERNAME"),
                    "POSTGRES_PASSWORD": ("db-login", "DB_PASSWORD"),
                }
                if kind == "StatefulSet":
                    expected = {
                        key: (secret, key)
                        for key, secret in [
                            ("POSTGRES_PASSWORD", "postgres-admin"),
                            ("SPRING_FLYWAY_PASSWORD", "migration-login"),
                            ("DB_PASSWORD", "db-login"),
                        ]
                    }
                assert not refs and keyed == {k: dict(name=n, key=v) for k, (n, v) in expected.items()}
            else:
                expected = {key for key, (_, uses) in TOKENS.items() if name in uses}
                if PG in PEERS[name]:
                    expected.add("db-login")
                if name == USER and namespace == "dtp-persistent":
                    expected.add("migration-login")
                assert not keyed and set(refs) == expected and len(refs) == len(expected)


def certificate(ca, name, folder, at=None):
    """Check both trust and key pairing without printing PEM contents."""

    def openssl(*args):
        return subprocess.run(["openssl", *args], capture_output=True, check=True, timeout=10).stdout

    leaf = folder / "tls.crt"
    when = [] if at is None else ["-attime", str(at)]
    openssl("verify", "-purpose", "sslserver", "-CAfile", ca, "-verify_hostname", name, *when, leaf)
    if openssl("x509", "-in", leaf, "-pubkey", "-noout") != openssl(
        "pkey", "-in", folder / "tls.key", "-pubout"
    ):
        raise ValueError("Certificate and key differ")


def network_control(kube):
    # Pin one target address. DNS failure or TLS rejection must not count as a denied flow.
    address = kube("get", "pod", "-l", "app=account-service", "-o", "jsonpath={.items[0].status.podIP}")

    def probe(client):
        return kube(
            "exec",
            "deployment/" + client,
            "--",
            "sh",
            "-c",
            """curl --noproxy '*' -fsS --max-time 5 --cacert /trust/ca.crt --resolve "account-service:8082:$1" https://account-service:8082/actuator/health >/dev/null 2>&1; echo $?""",
            "probe",
            address,
        )

    if probe(ORDER) != "0":
        raise ValueError("Allowed edge failed")
    result = probe(USER)
    if result == "0":
        raise ValueError("Forbidden edge is reachable")
    if result not in ("7", "28"):
        raise ValueError("Inconclusive network probe")
    if probe(ORDER) != "0":
        raise ValueError("Lost positive control")
    print(
        "::notice::Account TLS probe from Order passed twice. User connection denied with curl code "
        + result,
        flush=True,
    )
