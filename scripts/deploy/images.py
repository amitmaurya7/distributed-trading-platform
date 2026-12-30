"""Runtime and supply-chain gates. No registry pull or application credentials."""

import json
import subprocess
import tempfile
from pathlib import Path
from validate import APPS, WEB, REV


def read(*args):
    return subprocess.check_output(args, text=True)


if __name__ == "__main__":
    if not __debug__:
        raise SystemExit("Assertions required")
    assert "Version: 0.69.3" in read("trivy", "--version")
    failed = []
    for name in APPS:
        image = "dtp/" + name + ":" + REV
        meta = json.loads(read("docker", "image", "inspect", image))[0]
        cfg = meta["Config"]
        assert meta["Architecture"] == "amd64" and cfg["User"] == "10001:10001"
        assert cfg["Labels"]["org.opencontainers.image.revision"] == REV
        assert cfg["Labels"]["org.opencontainers.image.title"] == name
        assert all(
            not any(s in item.split("=")[0].upper() for s in ["PASSWORD", "SECRET", "TOKEN"])
            for item in cfg["Env"]
        )
        assert cfg["Entrypoint"][0] == ("nginx" if name == WEB else "java")
        if name != WEB:
            assert "openjdk 21." in read(
                "docker",
                "run",
                "--rm",
                "--network=none",
                "--read-only",
                "--tmpfs",
                "/tmp",
                "--entrypoint",
                "java",
                image,
                "--version",
            )
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "scan.json"
            subprocess.run(
                [
                    "trivy",
                    "image",
                    "--image-src",
                    "docker",
                    "--offline-scan",
                    "--scanners",
                    "vuln,secret",
                    "--format",
                    "json",
                    "--output",
                    path,
                    image,
                ],
                check=True,
            )
            report = json.loads(path.read_text())
            assert report["Metadata"]["OS"]["Family"] and report["Results"]
            critical = [
                v["VulnerabilityID"]
                for result in report["Results"]
                for v in result.get("Vulnerabilities", [])
                if v["Severity"] in ("CRITICAL", "HIGH")
            ]
            secrets = sum(len(r.get("Secrets", [])) for r in report["Results"])
            print(
                name,
                meta["Size"],
                "bytes",
                cfg["User"],
                "high/critical",
                sorted(set(critical)),
                "secrets",
                secrets,
                flush=True,
            )
            if critical or secrets:
                failed.append(name)
    if failed:
        raise SystemExit("Image gate failed for " + ", ".join(failed))
