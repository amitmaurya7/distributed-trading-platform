"""Checks and disposable Kind lifecycle. Never called against an operator cluster."""

import json, subprocess, tempfile, time, sys
from pathlib import Path
from validate import PG, ORDER, WEB, REV, render, resources, verify
from recovery import NS, CLAIM, backup, restore, owned, sql, evidence, require
from smoke import wait, run


def validate():
    text = render("overlays/persistent-lab")
    subprocess.run(
        ["kubeconform", "-strict", "-summary", "-kubernetes-version", "1.34.0"],
        input=text,
        text=True,
        check=True,
        stdout=sys.stderr,
    )
    from boundaries import audit

    res = resources(text)
    audit(res, NS)
    base = render("base")
    verify(base, False)
    for (kind, name), obj in resources(base).items():
        if kind == "Namespace":
            name = obj["metadata"]["name"] = NS
        else:
            obj["metadata"]["namespace"] = NS
        if kind == "Deployment" and name == "user-service":
            obj["spec"]["template"]["spec"]["containers"][0]["envFrom"].append(
                {"secretRef": {"name": "migration-login"}}
            )
        require(res[kind, name] == obj, "Base security or application drift")
    require(
        len(res) == len(resources(base)) + 3 and res["Service", PG]["spec"]["type"] == "ClusterIP",
        "Unexpected resources",
    )
    spec = res["StatefulSet", PG]["spec"]
    (claim,) = spec["volumeClaimTemplates"]
    require(
        spec["replicas"] == 1
        and spec["persistentVolumeClaimRetentionPolicy"] == dict(whenDeleted="Retain", whenScaled="Retain")
        and claim["metadata"]["name"] == "data"
        and claim["spec"]["storageClassName"] == "standard"
        and claim["spec"]["accessModes"] == ["ReadWriteOnce"],
        "Unsafe storage",
    )
    pod = spec["template"]["spec"]
    (c,) = pod["containers"]
    require(
        not pod["automountServiceAccountToken"]
        and pod["securityContext"]["runAsNonRoot"]
        and c["securityContext"]["readOnlyRootFilesystem"]
        and not c["securityContext"]["allowPrivilegeEscalation"]
        and all("hostPath" not in v and v["name"] != "data" for v in pod["volumes"]),
        "Unsafe pod",
    )
    require(
        {"name": "data", "mountPath": "/data"} in c["volumeMounts"]
        and {"name": "ALLOW_INIT", "value": "no"} in c["env"]
        and "ssl=on" in c["command"][-1]
        and "hostssl dtp dtp,dtp_app all scram-sha-256" in text,
        "Unsafe database configuration",
    )
    return text


def bootstrap(res, apply, kube):
    require(not kube("get", "pvc", "-o", "name"), "Unexpected existing claim")
    sts = res["StatefulSet", PG]
    flag = next(
        e for e in sts["spec"]["template"]["spec"]["containers"][0]["env"] if e["name"] == "ALLOW_INIT"
    )
    flag["value"] = "yes"
    apply(sts)
    kube("wait", "--for=create", "pod/postgres-0", "--timeout=90s", timeout=100)
    kube("wait", "--for=condition=Ready", "pod/postgres-0", "--timeout=300s", timeout=320)
    flag["value"] = "no"
    apply(sts)
    wait(
        lambda: kube("get", "statefulset/postgres", "-o", "jsonpath={.status.updateRevision}")
        != kube("get", "pod/postgres-0", "-o", "jsonpath={.metadata.labels.controller-revision-hash}")
    )


def verify_sessions(cmd):
    # PG16 filters other roles' TLS rows. Inspect only a boolean from the disposable
    # database's local admin socket, without granting pg_read_all_stats to workloads.
    result = run(
        *cmd,
        "psql",
        "-XqAt",
        "-v",
        "ON_ERROR_STOP=1",
        "-U",
        "postgres",
        "-d",
        "dtp",
        "-c",
        """begin read only;
        select count(*) filter (where usename='dtp_app') > 0
           and bool_and(coalesce(ssl,false))
        from pg_stat_activity left join pg_stat_ssl using(pid)
        where datname='dtp' and client_addr is not null;
        commit;""",
    )
    require(result == "t", "Expected encrypted runtime sessions")
    print(
        "::notice::PostgreSQL runtime connections present and all database TCP sessions encrypted",
        flush=True,
    )


def drill(kube, ready, cmd, name):
    uid = kube("get", "pvc", CLAIM, "-o", "jsonpath={.metadata.uid}")
    volume = owned(kube, uid)
    verify_sessions(cmd)
    require(
        sql(
            cmd,
            "select count(*)=1 and sum(available_balance)=1000 and sum(blocked_balance)=0 from accounts",
        )
        == "t",
        "Balance",
    )
    require(sql(cmd, "select count(*)=1 from orders where status='CANCELLED'") == "t", "Cancellation")
    require(
        sql(cmd, "select count(*)=1 from wallet_transactions where reference_id='fund'") == "t",
        "Deposit replay",
    )
    require(sql(cmd, "select count(*)=2 from domain_outbox") == "t", "Outbox")
    # Disposable audit fixture derives identities from genuine order events. No broker offsets are changed.
    sql(
        cmd,
        """insert into audit_inbox select 'drill',id,now(),'drill',0,aggregate_sequence from domain_outbox;
 insert into trading_event_audit select 'drill',id,event_type,aggregate_type,aggregate_id,aggregate_sequence,occurred_at,jsonb_build_object('eventId',id,'payload',payload) from domain_outbox;""",
    )
    before = evidence(cmd)
    with tempfile.TemporaryDirectory() as root:
        start = time.monotonic()
        path = backup(cmd, Path(root), uid)
        elapsed = time.monotonic() - start
        kube("rollout", "restart", "deployment/" + ORDER)
        ready(ORDER)
        require(evidence(cmd) == before, "Restart drift")
        # A label-only image revision exercises real replacement with identical assets.
        image = "dtp/frontend:" + REV
        candidate = "dtp/frontend:" + name
        run(
            "docker",
            "build",
            "--network=none",
            "-t",
            candidate,
            "-",
            input="FROM " + image + "\nLABEL drill=compatible\n",
        )
        try:
            run("kind", "load", "docker-image", "--name", name, candidate, timeout=180)
        finally:
            run("docker", "image", "rm", candidate)
        kube("set", "image", "deployment/" + WEB, "app=" + candidate)
        ready(WEB)
        require(evidence(cmd) == before, "Rollout drift")
        old = kube("get", "pod", "postgres-0", "-o", "jsonpath={.metadata.uid}")
        kube("delete", "pod", "postgres-0", timeout=150)
        wait(lambda: kube("get", "pod", "postgres-0", "-o", "jsonpath={.metadata.uid}") != old)
        ready(PG)
        require(owned(kube, uid) == volume and evidence(cmd) == before, "Lost persistence")
        run(
            "docker",
            "pull",
            resources(render("overlays/persistent-lab"))["StatefulSet", PG]["spec"]["template"]["spec"][
                "containers"
            ][0]["image"],
            timeout=180,
        )
        start = time.monotonic()
        restore(path)
        duration = time.monotonic() - start

        def catalog():
            response = kube(
                "exec",
                "deployment/api-gateway",
                "--",
                "curl",
                "--noproxy",
                "*",
                "-fsS",
                "--max-time",
                "10",
                "--cacert",
                "/trust/ca.crt",
                "--resolve",
                "api-gateway:8080:127.0.0.1",
                "https://api-gateway:8080/api/v1/instruments?search=TCS",
                probing=True,
            )
            return bool(json.loads(response)["content"])

        wait(catalog, 90)
        require(evidence(cmd) == before, "Source drift")
        print(
            f"::notice::PVC and replay evidence retained across restarts and compatible rollout. Backup {elapsed:.3f}s. Isolated restore including User startup and cleanup {duration:.3f}s. All 21 table fingerprints match.",
            flush=True,
        )
