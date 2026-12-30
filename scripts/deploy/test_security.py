"""Only disposable certificates and rendered resources. Never read live Secrets."""

from pathlib import Path
import subprocess
import tempfile
import time
import unittest

from boundaries import audit, certificate, network_control
from smoke import material
from validate import render, resources, WEB, USER


class SecurityPolicy(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.text = render("overlays/persistent-lab")

    def test_recipient_graph(self):
        docs = resources(self.text)
        audit(docs, "dtp-persistent")
        web = docs["Deployment", WEB]["spec"]["template"]["spec"]
        web["containers"][0].setdefault("envFrom", []).append({"secretRef": {"name": "jwt"}})
        with self.assertRaises(AssertionError):
            audit(docs, "dtp-persistent")

    def test_workload_identity_and_files(self):
        for change in (
            {"automountServiceAccountToken": True},
            {"hostNetwork": True},
            {"volumes": [{"name": "data", "hostPath": {"path": "/"}}]},
        ):
            docs = resources(self.text)
            docs["Deployment", USER]["spec"]["template"]["spec"].update(change)
            with self.assertRaises(AssertionError):
                audit(docs, "dtp-persistent")

    def test_configmap_cannot_supply_credentials(self):
        docs = resources(self.text)
        docs["ConfigMap", "runtime"]["data"]["DB_PASSWORD"] = "forbidden"
        with self.assertRaises(AssertionError):
            audit(docs, "dtp-persistent")

    def test_session_check_fails_closed_on_missing_or_plain_connections(self):
        from persistent import verify_sessions
        from unittest.mock import patch

        for result in ("", "f", "t"):
            with patch("persistent.run", return_value=result) as probe:
                if result == "t":
                    verify_sessions([])
                else:
                    with self.assertRaises(ValueError):
                        verify_sessions([])
                self.assertIn("postgres", probe.call_args.args)

    def test_denial_needs_working_positive_controls(self):
        for status in (["0", "0", "0"], ["0", "60", "0"], ["7", "28", "0"], ["0", "28", "7"]):
            with self.assertRaises(ValueError):
                network_control(lambda *args: status.pop(0) if args[0] == "exec" else "127.0.0.1")

    def test_rotation_requires_overlap_correct_identity_and_matching_key(self):
        with tempfile.TemporaryDirectory() as tmp:
            old, new = Path(tmp) / "old", Path(tmp) / "new"
            for root in (old, new):
                root.mkdir()
                data = material(root, "dtp-persistent", True)
                values = [
                    v
                    for record in data.values()
                    for key, v in record.items()
                    if not key.endswith(("USER", "USERNAME"))
                ]
                self.assertTrue(len(set(values)) == len(values))
            first, second = [r / "service-trust/ca.crt" for r in (old, new)]
            server = new / "postgres-tls"
            with self.assertRaises(subprocess.CalledProcessError):
                certificate(first, "postgres", server)
            bundle = Path(tmp) / "overlap.pem"
            bundle.write_bytes(first.read_bytes() + second.read_bytes())
            for root in (old, new):
                certificate(bundle, "postgres.dtp-persistent.svc", root / "postgres-tls")
            with self.assertRaises(subprocess.CalledProcessError):
                certificate(second, "postgres", old / "postgres-tls")
            with self.assertRaises(subprocess.CalledProcessError):
                certificate(second, "api-gateway", server)
            with self.assertRaises(subprocess.CalledProcessError):
                certificate(second, "postgres", server, int(time.time()) + 90000)
            (server / "tls.key").write_bytes((old / "postgres-tls/tls.key").read_bytes())
            with self.assertRaises(ValueError):
                certificate(second, "postgres", server)
