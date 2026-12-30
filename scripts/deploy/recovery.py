"""Offline lab recovery. No existing restore target can be supplied."""

import argparse, fcntl, hashlib, json, os, re, secrets, shutil, subprocess, tempfile, time, zlib
from pathlib import Path
from validate import ROOT, REV, PG, USER, render, resources
from smoke import run, wait, material

NS = "dtp-persistent"
CLAIM = "data-postgres-0"
TABLES = """users accounts instruments orders trades holdings wallet_transactions order_placements
wallet_reservations share_reservations match_claims settlements cash_captures inventory_transfers
cash_payouts order_fills residual_releases domain_outbox audit_inbox trading_event_audit flyway_schema_history""".split()
CHECK = Path(__file__).with_name("integrity.sql").read_text()
MIG = ROOT / "services/user-service/src/main/resources/db/migration"
LIMIT = 256 * 1024**2


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def schema():
    out = {}
    for row in (ROOT / "scripts/ci/migrations.sha256").read_text().splitlines():
        sha, name = row.split()
        raw = (MIG / name).read_bytes()
        require(hashlib.sha256(raw).hexdigest() == sha, "Migration changed")
        crc = zlib.crc32(b"".join(raw.splitlines()))
        out[name] = crc if crc < 2**31 else crc - 2**32
    require(set(out) == {p.name for p in MIG.glob("V*.sql")}, "Migration inventory mismatch")
    return out


def binary(cmd, data=None):
    result = subprocess.run(cmd, input=data, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=150)
    require(
        result.returncode == 0,
        (
            "Database command failed: " + cmd[cmd.index("--") + 1]
            if "--" in cmd
            else "Database command failed"
        ),
    )
    return result.stdout


def sql(prefix, query):
    return (
        binary([*prefix, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-U", "dtp", "-d", "dtp", "-c", query])
        .decode()
        .strip()
    )


def runtime_grants(prefix):
    sql(prefix, (ROOT / "infrastructure/k8s/overlays/persistent-lab/runtime.sql").read_text())
    # The probe runs only during disposable provisioning, never in release preflight.
    # Roll back even if an accidental privilege would permit the operation.
    binary(
        [
            *prefix,
            "psql",
            "-Xq",
            "-v",
            "ON_ERROR_STOP=1",
            "-U",
            "postgres",
            "-d",
            "dtp",
            "-c",
            """
        begin;
        set local role dtp_app;
        do $$
        begin
          begin
            create table public.dtp_privilege_probe(id int);
            raise exception 'Unexpected runtime CREATE';
          exception when insufficient_privilege then null;
          end;
          begin
            update flyway_schema_history set success=success where false;
            raise exception 'Unexpected migration history write';
          exception when insufficient_privilege then null;
          end;
        end $$;
        rollback;
        """,
        ]
    )
    require(
        sql(
            prefix,
            """select not has_schema_privilege('dtp_app','public','CREATE')
        and not has_database_privilege('dtp_app','dtp','CREATE')
        and not has_table_privilege('dtp_app','flyway_schema_history','INSERT,UPDATE,DELETE,TRUNCATE')
        and not pg_has_role('dtp_app','dtp','MEMBER')
        and has_table_privilege('dtp_app','accounts','UPDATE')
        and has_table_privilege('dtp_app','wallet_transactions','INSERT')
        and not has_table_privilege('dtp_app','wallet_transactions','UPDATE,DELETE,TRUNCATE')""",
        )
        == "t",
        "Unexpected runtime privileges",
    )


def evidence(prefix):
    hashes = "".join(
        f"select count(*),encode(sha256(convert_to(coalesce(string_agg(h,'' order by h),''),'UTF8')),'hex') from (select encode(sha256(convert_to(to_jsonb(t)::text,'UTF8')),'hex') h from {table} t) s;"
        for table in TABLES
    )
    rows = sql(
        prefix,
        """begin isolation level repeatable read read only; set local timezone='UTC';
 select current_setting('server_version_num')::int/10000,current_database(),current_user;
 select json_object_agg(script,checksum) from flyway_schema_history where success and type='SQL' and split_part(script,'__',1)='V'||version;
 select count(*) from flyway_schema_history;
 """ + CHECK + hashes + "commit;",
    ).splitlines()
    require(
        rows[0] == "16|dtp|dtp" and json.loads(rows[1]) == schema() and int(rows[2]) == len(schema()),
        "Schema/version mismatch",
    )
    require(rows[3] == "t", "Financial invariant failed")
    return dict(backlog=json.loads(rows[4]), tables=dict(zip(TABLES, rows[5:], strict=True)))


def private(path, mode):
    st = path.lstat()
    require(
        path.resolve() == path.absolute()
        and st.st_uid == os.getuid()
        and st.st_mode == mode
        and not path.resolve().is_relative_to(ROOT),
        "Require private operator storage outside checkout",
    )


def check(path):
    private(path.parent, 0o40700)
    private(path, 0o40700)
    for name in ("data.dump", "metadata.json"):
        private(path / name, 0o100600)
    m = json.loads((path / "metadata.json").read_text())
    require(
        m["postgres"] == 16
        and m["schema"] == schema()
        and m["namespace"] == NS
        and m["claim"] == CLAIM
        and set(m["evidence"]["tables"]) == set(TABLES),
        "Incompatible archive",
    )
    require(
        0 < m["timestamp"] <= time.time() and re.fullmatch("[a-f0-9-]{32,36}", m["uid"]), "Invalid metadata"
    )
    require((path / "data.dump").stat().st_size <= LIMIT, "Oversize backup")
    data = (path / "data.dump").read_bytes()
    require(
        data.startswith(b"PGDMP") and hashlib.sha256(data).hexdigest() == m["sha256"], "Corrupt archive"
    )
    return m, data


def backup(prefix, folder, uid, maximum=7):
    private(folder, 0o40700)
    lock = os.open(folder, os.O_RDONLY)
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        require(
            0 < maximum <= 30 and len(list(folder.glob("dtp-*"))) < maximum,
            "Retention cap; review older copies",
        )
        require(shutil.disk_usage(folder).free > LIMIT * 2, "Low disk space")
        start = time.time()
        before = evidence(prefix)
        require(int(sql(prefix, "select pg_database_size('dtp')")) < LIMIT, "Lab size limit")
        data = binary([*prefix, "pg_dump", "-Fc", "-U", "dtp", "-d", "dtp"])
        require(evidence(prefix) == before, "Source changed; quiesce and retry")
        meta = dict(
            timestamp=start,
            namespace=NS,
            claim=CLAIM,
            uid=uid,
            postgres=16,
            schema=schema(),
            evidence=before,
            sha256=hashlib.sha256(data).hexdigest(),
        )
        with tempfile.TemporaryDirectory(dir=folder) as tmp:
            path = Path(tmp)
            for name, content in [("data.dump", data), ("metadata.json", json.dumps(meta).encode())]:
                with (path / name).open("xb") as f:
                    os.fchmod(f.fileno(), 0o600)
                    f.write(content)
                    f.flush()
                    os.fsync(f.fileno())
            check(path)
            final = folder / (
                time.strftime("dtp-%Y%m%dT%H%M%SZ", time.gmtime(start)) + "-" + secrets.token_hex(4)
            )
            path.rename(final)
            os.fsync(lock)
        print("Backup verified", final.name, round(time.time() - start, 3), "seconds")
        return final
    finally:
        os.close(lock)


def owned(kube, uid):
    pvc = json.loads(kube("get", "pvc", CLAIM, "-o", "json"))
    pod = json.loads(kube("get", "pod", "postgres-0", "-o", "json"))
    m = pvc["metadata"]
    require(
        m["namespace"] == NS
        and m["uid"] == uid
        and m["labels"]["dtp-owner"] == "persistent-lab"
        and pvc["status"]["phase"] == "Bound"
        and pvc["spec"]["storageClassName"] == "standard"
        and pod["metadata"]["namespace"] == NS
        and pod["metadata"]["ownerReferences"][0]["kind"] == "StatefulSet"
        and pod["metadata"]["ownerReferences"][0]["name"] == "postgres"
        and any(
            v["name"] == "data" and v.get("persistentVolumeClaim", {}).get("claimName") == CLAIM
            for v in pod["spec"]["volumes"]
        ),
        "Unexpected storage owner",
    )
    return pvc["spec"]["volumeName"]


def local_only():
    require(
        not os.getenv("DOCKER_HOST")
        and run("docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}").startswith(
            "unix://"
        ),
        "Local Docker only",
    )


def restore(path, revision=REV):
    start = time.monotonic()
    meta, data = check(path)
    local_only()
    image = "dtp/user-service:" + revision
    require(
        json.loads(run("docker", "image", "inspect", image))[0]["Config"]["Labels"][
            "org.opencontainers.image.revision"
        ]
        == revision,
        "Missing matching User image",
    )
    pg = resources(render("overlays/persistent-lab"))["StatefulSet", PG]["spec"]["template"]["spec"][
        "containers"
    ][0]
    network = "restore-" + secrets.token_hex(12)
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        values = material(root, NS, True)
        config = root / "config"
        config.mkdir()
        for item in ("init.sql", "pg_hba.conf", "pg_ident.conf"):
            shutil.copyfile(ROOT / "infrastructure/k8s/overlays/persistent-lab" / item, config / item)
        # Only generated certificates in a private parent are shared with non-root containers.
        for folder in (config, root / "postgres-tls", root / "service-trust", root / "user-service-tls"):
            folder.chmod(0o755)
            for f in folder.iterdir():
                f.chmod(0o444)
        ids = []

        def start_container(image, env, alias, options, args=()):
            ident = run(
                "docker",
                "run",
                "--pull=never",
                "-d",
                "--network",
                network,
                "--network-alias",
                alias,
                "--read-only",
                "--cap-drop=ALL",
                "--security-opt=no-new-privileges",
                "--tmpfs",
                "/tmp:rw,mode=1777",
                *options,
                *[a for k in env for a in ("-e", k)],
                image,
                *args,
                env={**os.environ, **env},
            )
            ids.append(ident)
            return ident

        run("docker", "network", "create", "--internal", network)
        try:
            db = start_container(
                pg["image"],
                dict(
                    POSTGRES_DB="dtp",
                    POSTGRES_PASSWORD=secrets.token_hex(32),
                    SPRING_FLYWAY_PASSWORD=values["migration-login"]["SPRING_FLYWAY_PASSWORD"],
                    DB_PASSWORD=values["db-login"]["DB_PASSWORD"],
                    PGDATA="/data/pg",
                ),
                PG,
                [
                    "--user",
                    "999:999",
                    "--tmpfs",
                    "/data:rw,size=768m,uid=999",
                    "--tmpfs",
                    "/var/run/postgresql:rw,uid=999",
                    "-v",
                    str(root / "postgres-tls") + ":/certs:ro",
                    "-v",
                    str(config) + ":/docker-entrypoint-initdb.d:ro",
                ],
                [
                    "sh",
                    "-ec",
                    "cp /certs/tls.key /tmp/key; chmod 600 /tmp/key; exec docker-entrypoint.sh postgres -c ssl=on -c ssl_key_file=/tmp/key -c ssl_cert_file=/certs/tls.crt -c hba_file=/docker-entrypoint-initdb.d/pg_hba.conf -c ident_file=/docker-entrypoint-initdb.d/pg_ident.conf",
                ],
            )
            prefix = ["docker", "exec", "-i", db]
            wait(
                lambda: "accepting"
                in run(*prefix, "pg_isready", "-h", "127.0.0.1", "-U", "dtp", "-d", "dtp", probing=True),
                40,
            )
            require(
                sql(prefix, "select count(*) from pg_tables where schemaname='public'") == "0",
                "Nonempty restore target",
            )
            binary(
                [
                    *prefix,
                    "pg_restore",
                    "-U",
                    "dtp",
                    "-d",
                    "dtp",
                    "--single-transaction",
                    "--no-owner",
                    "--no-privileges",
                ],
                data,
            )
            require(evidence(prefix) == meta["evidence"], "Restored evidence differs")
            runtime_grants(prefix)
            base = resources(render("base"))
            env = {
                **values["db-login"],
                **values["jwt"],
                **values["migration-login"],
                **base["ConfigMap", "runtime"]["data"],
                **base["ConfigMap", "database"]["data"],
                "MANAGEMENT_HEALTH_REDIS_ENABLED": "false",
            }
            user = start_container(
                image,
                env,
                USER,
                [
                    "-v",
                    str(root / "service-trust") + ":/trust:ro",
                    "-v",
                    str(root / "user-service-tls") + ":/tls:ro",
                    "--memory=768m",
                    "--cpus=2",
                ],
            )
            wait(
                lambda: '"UP"'
                in run(
                    "docker",
                    "exec",
                    user,
                    "curl",
                    "--noproxy",
                    "*",
                    "-fsS",
                    "--cacert",
                    "/trust/ca.crt",
                    "https://user-service:8081/actuator/health",
                    probing=True,
                ),
                100,
            )
            require(evidence(prefix) == meta["evidence"], "Startup changed evidence")
            print(
                "Restore and isolated User startup verified", round(time.monotonic() - start, 3), "seconds"
            )
        finally:
            for ident in reversed(ids):
                run("docker", "rm", "-fv", ident)
            run("docker", "network", "rm", network)


def source(context, uid):
    require(re.fullmatch("kind-dtp-[a-f0-9]{16}", context), "Only owned lab Kind contexts")
    cmd = ["kubectl", "--context", context, "-n", NS]
    require(
        re.fullmatch(
            r"https://127[.]0[.]0[.]1:[0-9]+",
            run(
                "kubectl",
                "config",
                "view",
                "--context",
                context,
                "--minify",
                "-o",
                "jsonpath={.clusters[0].cluster.server}",
            ),
        ),
        "Local Kind only",
    )
    owned(lambda *args: run(*cmd, *args), uid)
    return [*cmd, "exec", "postgres-0", "--"]


if __name__ == "__main__":
    os.umask(0o077)
    cli = argparse.ArgumentParser()
    subs = cli.add_subparsers(required=True, dest="action")
    b = subs.add_parser("backup")
    b.add_argument("directory", type=Path)
    b.add_argument("context")
    b.add_argument("uid")
    b.add_argument("--maximum", type=int, default=7)
    r = subs.add_parser("restore")
    r.add_argument("archive", type=Path)
    r.add_argument("--approve-isolated-drill", required=True, action="store_true")
    args = cli.parse_args()
    if args.action == "backup":
        backup(source(args.context, args.uid), args.directory, args.uid, args.maximum)
    else:
        restore(args.archive)
