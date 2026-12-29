import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch, Mock

import config
import stack


class Lifecycle(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name)
        self.local = stack.Stack(self.path)
        self.key = self.path / "credentials"
        self.data = config.credentials(self.key)

    def test_private_persistent_secrets(self):
        self.assertEqual(self.key.stat().st_mode & 0o777, 0o600)
        self.assertEqual(config.credentials(self.key), self.data)
        self.assertEqual(len(set(self.data.values())), 7)
        self.key.chmod(0o644)
        with self.assertRaises(RuntimeError):
            config.credentials(self.key)

    def test_missing_database_or_internal_material(self):
        for key in ("DB_PASSWORD", "ORDER_SHARE_TOKEN"):
            self.key.write_text(json.dumps({k: v for k, v in self.data.items() if k != key}))
            with self.assertRaises(RuntimeError):
                config.credentials(self.key)

    def test_duplicate(self):
        self.key.write_text(json.dumps(dict(self.data, MATCHING_TOKEN=self.data["SETTLEMENT_TOKEN"])))
        with self.assertRaises(RuntimeError):
            config.credentials(self.key)

    def test_config(self):
        for full in (False, True):
            cfg = config.compose(self.path, self.local.project, self.data, full, full)
            services = cfg["services"]
            self.assertEqual(stack.ENGINE in services, full)
            self.assertEqual("volumes" in services["postgres"], not full)
            self.assertEqual([k for k, v in services.items() if "ports" in v], ["redis"])
            for name, service in services.items():
                self.assertIn("healthcheck", service)
                self.assertIn("max-size", service["logging"]["options"])
                if name in ("frontend", "api-gateway"):
                    self.assertFalse(any(v in json.dumps(service) for v in self.data.values()))
            for key, expected in config.SHARED.items():
                readers = {
                    name
                    for name, v in services.items()
                    if v.get("environment", {}).get(key) == self.data[key]
                }
                self.assertEqual(
                    readers,
                    set(expected) if full or not key.startswith(("MATCHING", "SETTLEMENT")) else set(),
                )
            order = services["order-service"]["environment"]
            self.assertEqual(order["MATCHING_ENABLED"], str(full).lower())
            self.assertEqual(order["MATCHING_PARTIAL_ENABLED"], str(full).lower())
            self.assertNotIn("MARKET_CACHE_ENABLED", services["market-data-service"]["environment"])
            self.assertNotIn("KAFKA_BOOTSTRAP_SERVERS", order)

    def test_missing_prerequisite(self):
        with patch("config.shutil.which", return_value=None), self.assertRaises(RuntimeError):
            config.prerequisites()

    def test_versions_daemon(self):
        good = ["openjdk 21.0.1", "v" + config.NODE, "11.1", "2.40.0"]
        for replies in [["openjdk 17.0"], good[:1] + ["v18"], good + [RuntimeError("daemon")]]:
            with patch("config.run", side_effect=replies), self.assertRaises(RuntimeError):
                config.prerequisites()

    def test_port_collision(self):
        with patch("stack.socket.socket") as socket:
            socket.return_value.__enter__.return_value.bind.side_effect = OSError()
            with self.assertRaisesRegex(RuntimeError, "8080"):
                stack.ports_free()

    def test_safe_stop(self):
        (self.path / "stale.pid").write_text(str(os.getpid()))
        with patch("stack.run", return_value="") as run:
            self.local.stop()
            self.assertEqual(run.call_count, 1)
        with patch("stack.run", side_effect=["abc", "other redis running healthy"]) as run:
            with self.assertRaises(RuntimeError):
                self.local.stop()
            self.assertEqual(run.call_count, 2)

    def test_redaction(self):
        self.local.inventory = Mock(return_value={"redis": ("abc", "RUNNING")})
        with patch(
            "stack.run", return_value="Authorization: private\njava.lang.IllegalStateException: balance"
        ), patch("builtins.print") as out:
            self.local.logs("all")
            self.assertNotIn("private", str(out.call_args_list))
            self.assertNotIn("balance", str(out.call_args_list))
            self.assertIn("IllegalStateException", str(out.call_args_list))

    def test_routes(self):
        with patch("stack.HTTP.open") as get:
            get.return_value.__enter__.return_value.read.side_effect = [
                b'{"content":[]}',
                b'{"content":[]}',
                b"bad",
            ]
            with self.assertRaisesRegex(RuntimeError, "Dashboard"):
                stack.probe()
            self.assertIn("8080/api/v1/instruments", get.call_args_list[0].args[0])
            self.assertIn("5173/api/v1/instruments", get.call_args_list[1].args[0])

    def simulate(self):
        for name in ("prerequisites", "build", "ports_free", "compose"):
            method = patch("stack." + name, return_value={"services": {}})
            method.start()
            self.addCleanup(method.stop)
        for method in ("inventory", "status", "up", "sql", "stop"):
            setattr(self.local, method, Mock())
        self.local.inventory.return_value = {}
        self.local.sql.return_value = "1"

    def test_order_and_duplicate_start(self):
        self.simulate()
        self.local.start()
        calls = [entry.args for entry in self.local.up.call_args_list]
        self.assertEqual(
            calls[2:],
            [
                ("user-service",),
                ("account-service", "market-data-service"),
                ("portfolio-service",),
                ("order-service",),
                ("api-gateway",),
                ("frontend",),
            ],
        )
        self.local.inventory.return_value = {"redis": ("abc", "RUNNING")}
        self.local.start()
        self.assertEqual(self.local.up.call_count, len(calls))

    @patch("stack.signal.signal")
    def test_review_before_full(self, _):
        self.simulate()
        self.local.sql.side_effect = ["1", "1|0|0"]
        with self.assertRaisesRegex(RuntimeError, "Review"):
            self.local.start(full=True)
        self.local.stop.assert_called_once()
        self.assertEqual(self.local.up.call_count, 3)

    @patch("stack.signal.signal")
    def test_interrupt_and_failure_cleanup(self, _):
        for error in (KeyboardInterrupt, RuntimeError):
            self.simulate()
            self.local.up.side_effect = error()
            with self.assertRaises(error):
                self.local.start()
            self.local.stop.assert_called_once()

    @patch("stack.signal.signal")
    def test_migration_failure(self, _):
        self.simulate()
        self.local.sql.return_value = "0"
        with self.assertRaisesRegex(RuntimeError, "Flyway"):
            self.local.start()
        self.local.stop.assert_called_once()

    def test_cli(self):
        for command in ("stop", "status", "logs", "start"):
            with patch("stack.ROOT", self.path), patch("stack.Stack") as factory, patch(
                "sys.argv", ["stack", command]
            ):
                stack.main()
                self.assertTrue(getattr(factory.return_value, command).called)

    def test_status_and_unhealthy(self):
        with patch("stack.run", side_effect=["abc", self.local.project + " redis running unhealthy"]):
            self.assertEqual(self.local.inventory()["redis"][1], "UNHEALTHY")
        with patch.object(self.local, "inventory", return_value={}), patch("builtins.print"):
            self.assertFalse(self.local.status())

    def test_readiness_timeout(self):
        with patch.object(self.local, "dc", side_effect=RuntimeError), patch.object(
            self.local, "logs"
        ) as logs:
            with self.assertRaisesRegex(RuntimeError, "kafka"):
                self.local.up("kafka")
            logs.assert_called_once()

    def test_resume(self):
        self.simulate()
        self.local.sql.side_effect = ["1", "1|1|0"]
        self.local.start(full=True, resume=True)
        self.assertEqual(self.local.up.call_args_list[-2].args, (stack.ENGINE,))

    def test_persistence(self):
        cfg = config.compose(self.path, self.local.project, self.data, False, False)
        self.assertEqual(cfg["volumes"]["postgres-data"]["name"], self.local.project + "_postgres-data")
        with patch.object(
            self.local, "inventory", side_effect=[{"postgres": ("abc", "RUNNING")}, {}]
        ), patch.object(self.local, "dc") as dc, patch("stack.run") as run:
            self.local.stop()
            run.assert_called_once_with("docker", "stop", "-t", "30", "abc")
            dc.assert_called_once_with("down", "--timeout", "30", timeout=120)

    def test_origin_validation(self):
        with patch("stack.HTTP.open") as get:
            get.return_value.__enter__.return_value.read.return_value = b'{"content":null}'
            with self.assertRaisesRegex(RuntimeError, "Gateway"):
                stack.probe()

    def test_config_loss(self):
        self.simulate()
        self.local.file.write_text("{}")
        self.key.unlink()
        with self.assertRaisesRegex(RuntimeError, "credentials"):
            self.local.start()
        self.local.up.assert_not_called()

    def test_unknown_project(self):
        (self.path / "project").write_text("another-project")
        with self.assertRaisesRegex(RuntimeError, "identity"):
            stack.Stack(self.path)

    def test_unsupported_arch_and_compose(self):
        for version in ("2.20.0", "2.40.3"):
            with patch(
                "config.run", side_effect=["openjdk 21.0.1", "v" + config.NODE, "11.1", version, "other"]
            ), self.assertRaises(RuntimeError):
                config.prerequisites()

    def test_failed_shutdown(self):
        with patch.object(
            self.local, "inventory", return_value={"postgres": ("abc", "STOPPED")}
        ), patch.object(self.local, "dc"), self.assertRaisesRegex(RuntimeError, "incomplete"):
            self.local.stop()

    def test_build_failure_hides_output(self):
        with patch("config.subprocess.run", side_effect=OSError("private")), self.assertRaises(
            RuntimeError
        ) as exc:
            config.run("docker", "info")
        self.assertNotIn("private", str(exc.exception))
