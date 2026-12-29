import unittest
from types import SimpleNamespace
from unittest.mock import patch
import bench


class BenchTest(unittest.TestCase):
    def test_quantiles(self):
        self.assertEqual(bench.distribution(range(1, 101)), dict(p50=50, p95=95, p99=99, max=100))

    def test_throttle(self):
        row = bench.summary([("read", 429, 2), ("read", 200, 1)], 2)["all"]
        self.assertEqual(row["codes"], {"200": 1, "429": 1})
        self.assertEqual(row["rps"], 1)

    def test_persistent(self):
        with self.assertRaises(RuntimeError):
            bench.verify(SimpleNamespace(disposable=False))

    def test_mount(self):
        local = SimpleNamespace(
            disposable=True,
            state=bench.ROOT / ".dtp-test-a",
            inventory=lambda: {"postgres": ("id", "RUNNING")},
        )
        with patch.object(bench, "local_only"), patch.object(
            bench, "run", return_value="device /var/lib/postgresql/data ext4 rw 0 0"
        ):
            with self.assertRaisesRegex(RuntimeError, "persistent"):
                bench.verify(local)

    def test_load_errors(self):
        with patch.object(bench, "verify", return_value={"api-gateway": "id"}), patch.object(
            bench, "run", return_value='{"ok":3,"limited":0,"server":1}'
        ):
            with self.assertRaises(RuntimeError):
                bench.market(None, 1, 4, 2)

    def test_restores(self):
        trial = object.__new__(bench.Trial)
        trial.ids = {"redis": "abc"}
        trial.local = None
        with patch.object(bench, "verify", return_value=trial.ids), patch.object(
            bench, "run", return_value="T (stopped)"
        ) as docker:
            with self.assertRaises(ValueError):
                with trial.unavailable("redis"):
                    raise ValueError()
            docker.assert_called_with("docker", "kill", "--signal=CONT", "abc")

    def test_failed_injection_restores_postgres(self):
        trial = object.__new__(bench.Trial)
        trial.ids = {"postgres": "abc"}
        trial.local = None
        with patch.object(bench, "verify", return_value=trial.ids), patch.object(
            bench, "run", return_value="S (sleeping)"
        ) as docker:
            with self.assertRaisesRegex(RuntimeError, "Fault not active"):
                with trial.unavailable("postgres"):
                    self.fail("fault not verified")
            docker.assert_any_call("docker", "kill", "--signal=CONT", "abc")
            docker.assert_called_with("docker", "exec", "-u", "postgres", "abc", "pkill", "-CONT", "-x", "postgres")

    def test_foreign_container(self):
        trial = object.__new__(bench.Trial)
        trial.ids = {"redis": "abc"}
        trial.local = None
        with patch.object(bench, "verify", return_value={"redis": "replaced"}), patch.object(bench, "run") as docker:
            with self.assertRaisesRegex(RuntimeError, "identity changed"):
                with trial.unavailable("redis"):
                    self.fail("wrong ownership")
            docker.assert_not_called()

    def test_remote(self):
        with patch.dict(bench.os.environ, {"DOCKER_HOST": "tcp://localhost:1234"}):
            with self.assertRaisesRegex(RuntimeError, "Local Docker"):
                bench.local_only()
