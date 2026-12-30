import io
import unittest
from contextlib import redirect_stdout

from acceptance import CHECKS, report


class AcceptanceTest(unittest.TestCase):
    def setUp(self):
        self.run_data = dict(workflowName="DTP CI", event="pull_request", headSha="abc",
                             url="example", conclusion="success", jobs=[
            dict(name=name, conclusion="success", steps=[
                dict(name=check, conclusion="success") for check in checks
            ]) for name, checks in CHECKS.items()
        ])

    def test_wrong_revision(self):
        with self.assertRaises(SystemExit):
            report(self.run_data, "different")

    def test_missing_skipped_and_failed_steps_block_acceptance(self):
        steps = self.run_data["jobs"][0]["steps"]
        with redirect_stdout(io.StringIO()) as output:
            self.assertTrue(report(self.run_data, "abc"))
            steps[0]["conclusion"] = "skipped"
            self.assertFalse(report(self.run_data, "abc"))
            self.assertIn("NOT TESTED", output.getvalue())
            steps[0]["conclusion"] = "failure"
            self.assertFalse(report(self.run_data, "abc"))
            self.assertIn("FAIL", output.getvalue())
            steps.pop(0)
            self.assertFalse(report(self.run_data, "abc"))
