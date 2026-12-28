"""Negative controls for the required check. No network or persistent databases."""
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import check
import report


class Gates(unittest.TestCase):
    def test_risk(self):
        self.assertEqual(check.risk(["docs/guide.md"]), "LOW")
        dto = "services/market-data-service/src/main/java/com/dtp/marketdataservice/dto/response/Page.java"
        self.assertEqual(check.risk(["README.md", dto]), "MEDIUM")
        self.assertEqual(check.risk([]), "HIGH")
        for name in ("services/order-service/Trade.java", "services/user-service/Security.java",
                     "scripts/ci/report.py", ".github/workflows/dtp-ci.yml", "V12.sql",
                     "unknown", "services/account-service/src/test/Test.java"):
            self.assertEqual(check.risk([dto, name]), "HIGH")

    def test_workflow_and_credentials(self):
        with self.assertRaises(SystemExit):
            check.workflow({"on": ["pull_request"], "permissions": "write-all"})
        with self.assertRaises(SystemExit):
            check.workflow({"on": ["pull_request_target"], "permissions": {"contents": "read"}})
        self.assertTrue(check.SECRET.search(b"ghp_" + b"x" * 36))

    def test_threshold_uses_unrounded_ratio(self):
        report.threshold(9, 10, 90, "pass")
        for hit, total in [(0, 0), (89999, 100000)]:
            with self.assertRaises(SystemExit):
                report.threshold(hit, total, 90, "failure")

    def test_failed_skipped_and_incomplete_reports(self):
        with tempfile.TemporaryDirectory() as folder:
            target = Path(folder)
            for key in ("failures", "errors", "skipped", "tests"):
                directory = target / "surefire-reports"
                directory.mkdir(exist_ok=True)
                (directory / "TEST-case.xml").write_text(
                    f'<testsuite tests="2"><testcase/></testsuite>' if key == "tests" else
                    f'<testsuite tests="1" {key}="1"><testcase/></testsuite>')
                with self.assertRaises(SystemExit):
                    report.tests(target)

    def test_real_diff_and_coverage(self):
        with tempfile.TemporaryDirectory() as folder:
            previous = Path.cwd()
            self.addCleanup(os.chdir, previous)
            os.chdir(folder)

            def git(*args):
                return subprocess.check_output(["git", *args], text=True).strip()

            git("init", "-q")
            source = Path("services/demo-service/src/main/java/demo/Test.java")
            source.parent.mkdir(parents=True)
            source.write_text("class Test {\n}\n")
            git("add", ".")
            git("-c", "user.name=CI", "-c", "user.email=ci@example.invalid", "commit", "-qm", "base")
            base = git("rev-parse", "HEAD")
            source.write_text("class Test {\n int value = 1;\n}\n")
            git("-c", "user.name=CI", "-c", "user.email=ci@example.invalid", "commit", "-qam", "change")
            self.assertEqual(report.changed(base), {str(source): {2}})
            target = Path("services/demo-service/target")
            xml = target / "site/jacoco/jacoco.xml"
            xml.parent.mkdir(parents=True)
            cases = target / "surefire-reports/TEST-demo.xml"
            cases.parent.mkdir()
            cases.write_text('<testsuite tests="1"><testcase/></testsuite>')
            with patch.dict(report.BASELINE, {"demo": (1, 95, 97)}, clear=True), patch("builtins.print"):
                for ci, mb in [(0, 0), (1, 1), (1, 0)]:
                    xml.write_text(f"""<report><package name="demo"><sourcefile name="Test.java">
                        <line nr="2" ci="{ci}" cb="1" mb="{mb}"/></sourcefile></package>
                        <counter type="LINE" covered="100" missed="1"/>
                        <counter type="BRANCH" covered="100" missed="1"/></report>""")
                    if not ci or mb:
                        with self.assertRaises(SystemExit):
                            report.report(base)
                    else:
                        report.report(base)

    def test_maven_nonzero_is_fatal(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            module = root / "services/user-service"
            module.mkdir(parents=True)
            (root / "scripts").symlink_to(Path("scripts").resolve())
            docker = root / "docker"
            docker.write_text("#!/bin/sh\nexit 0\n")
            docker.chmod(0o700)
            # Even stale outputs cannot turn a failed invocation green.
            (module / "target/site/jacoco").mkdir(parents=True)
            (module / "target/site/jacoco/jacoco.xml").write_text("stale")
            (module / "target/app.jar").touch()
            for reason in ("There are test failures", "COMPILATION ERROR"):
                (module / "mvnw").write_text(
                    'if [ "$1" = -v ]; then echo "Apache Maven 3.9.16"; echo "Java version: 21.0"; exit 0; fi\n'
                    f'echo "{reason}"; exit 1\n')
                run = subprocess.run(["bash", "scripts/ci/verify.sh"], cwd=root, capture_output=True,
                                     env=dict(os.environ, PATH=folder + ":" + os.environ["PATH"]))
                self.assertNotEqual(run.returncode, 0)
                self.assertIn(b"user-service verification failed", run.stdout)
                self.assertNotIn(b"Verify account-service", run.stdout)
