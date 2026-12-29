import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase
from unittest.mock import patch, Mock

import config
import monitoring
import stack


class MonitoringTest(TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.state = Path(temp.name)
        self.local = stack.Stack(self.state)
        self.data = config.credentials(self.state / "credentials")

    def test_private_bindings_mode_and_ownership(self):
        for full in (True, False):
            cfg = config.compose(self.state, self.local.project, self.data, full, False)
            volume = cfg["volumes"].copy()
            monitoring.configure(cfg, self.state, full)
            self.assertEqual(cfg["volumes"], volume)
            services = cfg["services"]
            self.assertTrue(
                all(b.startswith("127.0.0.1:") and ":1008" not in b for b in services["redis"]["ports"])
            )
            targets = json.loads((self.state / "monitoring/targets.json").read_text())
            self.assertEqual(len(targets), 7 if full else 6)
            self.assertEqual(stack.ENGINE in {t["labels"]["service"] for t in targets}, full)
            for target in targets:
                name = target["labels"]["service"]
                app = services[name]["environment"]
                self.assertEqual(app["OTEL_EXPORTER_PROMETHEUS_HOST"], "127.0.0.1")
                self.assertEqual(app["OTEL_PROPAGATORS"], "tracecontext")
                self.assertNotIn("OUTBOX_ENABLED", app)
                self.assertNotIn("ports", services[name])
            self.assertNotIn("agent.jar", json.dumps(services["frontend"]))
            for name in monitoring.UI:
                service = services[name]
                self.assertNotIn("docker.sock", str(service))
                self.assertEqual(service["cap_drop"], ["ALL"])
                self.assertEqual(service["labels"]["dtp.owner"], self.local.project)
                self.assertFalse(any(k in str(service) for k in self.data.values()))
                self.assertNotIn(":latest", service["image"])
                self.assertTrue((self.state / name).is_dir())

    def test_ports(self):
        with patch.dict(os.environ, DTP_PROMETHEUS_PORT="5173"), self.assertRaises(RuntimeError):
            monitoring.ports()
        with patch.dict(os.environ, DTP_TEMPO_PORT="12345"):
            self.assertEqual(monitoring.ports()["tempo"], 12345)

    def test_unverified_agent_never_attached(self):
        (self.state / "agent.jar").write_bytes(b"not an agent")
        with self.assertRaisesRegex(RuntimeError, "checksum"):
            monitoring.prepare(self.state)

    def test_readiness_is_bounded(self):
        cfg = {"services": {"redis": {"ports": ["127.0.0.1:3200:3200"]}}}
        with patch("monitoring.urlopen", side_effect=OSError()), patch(
            "monitoring.time.sleep"
        ), self.assertRaisesRegex(RuntimeError, "readiness"):
            monitoring.wait_ready(cfg)

    def test_telemetry_does_not_gate_core(self):
        for disposable in (False, True):
            launcher = stack.Stack(self.state, disposable)
            launcher.inventory = Mock(return_value={})
            launcher.up = Mock()
            launcher.sql = Mock(side_effect=["1", "0|0|0"])
            launcher.status = Mock(return_value=True)
            launcher.stop = Mock()
            with patch("stack.prerequisites"), patch("stack.build"), patch("stack.ports_free"), patch(
                "monitoring.prepare"
            ), patch("monitoring.wait_ready", side_effect=RuntimeError), patch("stack.signal.signal"):
                if disposable:
                    with self.assertRaises(RuntimeError):
                        launcher.start(True, observability=True)
                    launcher.stop.assert_called_once()
                else:
                    launcher.start(True, observability=True)
                    launcher.up.assert_any_call("frontend")
                    launcher.stop.assert_not_called()

    def test_demo_and_full_orchestration(self):
        for full in (False, True):
            launcher = stack.Stack(self.state, True)
            launcher.inventory = Mock(return_value={})
            launcher.up = Mock()
            launcher.sql = Mock(side_effect=["1", "0|0|0"])
            launcher.status = Mock(return_value=True)
            launcher.dc = Mock()
            with patch("stack.prerequisites"), patch("stack.build"), patch("stack.ports_free"), patch(
                "monitoring.prepare"
            ), patch("monitoring.wait_ready"):
                launcher.start(full, observability=True)
            self.assertEqual(launcher.dc.call_count, 4 if full else 0)
            launcher.up.assert_any_call(*monitoring.UI)

    def test_structured_log_output(self):
        self.local.inventory = Mock(return_value={"order-service": ("a", "RUNNING")})
        trace = "2" * 32
        line = json.dumps(
            {"timestamp": "now", "trace_id": trace, "operation": "SERVER orders", "secret": "never"}
        )
        with patch("stack.run", return_value=line), patch("builtins.print") as out:
            self.local.logs("order-service")
            self.assertIn(trace, str(out.call_args_list))
            self.assertNotIn("never", str(out.call_args_list))

    def test_unhealthy_exporter_reports_degraded_without_core_shutdown(self):
        cfg = {"services": {"tempo": {}, "redis": {"ports": ["127.0.0.1:3200:3200"]}}}
        self.local.file.write_text(json.dumps(cfg))
        row = self.local.project + " tempo running"
        with patch("stack.run", side_effect=["abc", row]), patch("monitoring.healthy", return_value=False):
            self.assertEqual(self.local.inventory()["tempo"], ("abc", "UNHEALTHY"))
        rows = {name: ("abc", "RUNNING") for name in stack.NAMES if name not in monitoring.UI}
        rows["tempo"] = ("def", "UNHEALTHY")
        with patch.object(self.local, "inventory", return_value=rows), patch("stack.probe") as probe, patch("builtins.print"):
            self.assertFalse(self.local.status())
            self.assertTrue(self.local.status(require_monitoring=False))
            probe.assert_called_once()

    def test_repeat_start_cannot_silently_change_profile(self):
        with patch.object(self.local, "inventory", return_value={"tempo": ("abc", "RUNNING")}), patch(
            "stack.prerequisites"
        ), patch.object(self.local, "status", return_value=True):
            with self.assertRaisesRegex(RuntimeError, "stop.sh"):
                self.local.start()
            self.local.start(observability=True)
