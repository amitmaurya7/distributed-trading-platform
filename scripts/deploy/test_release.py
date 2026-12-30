import json, tempfile, unittest
from pathlib import Path
from unittest.mock import patch
import recovery as db
import release as rc
import persistent


class Policy(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.uid = "a" * 32
        self.images = {n: f"sha256:{i:064x}" for i, n in enumerate(rc.APPS)}

    def archive(self):
        with patch.object(
            db, "evidence", return_value={"tables": dict.fromkeys(db.TABLES, "0")}
        ), patch.object(db, "sql", return_value="123"), patch.object(
            db, "binary", return_value=b"PGDMPexample"
        ):
            return db.backup([], self.root, self.uid, 1)

    def test_corrupt(self):
        path = self.archive()
        (path / "data.dump").write_bytes(b"PGDMPbroken")
        with self.assertRaises(ValueError):
            db.restore(path)

    def test_compatibility(self):
        path = self.archive()
        meta = path / "metadata.json"
        data = json.loads(meta.read_text())
        data["postgres"] = 15
        meta.write_text(json.dumps(data))
        with self.assertRaises(ValueError):
            db.restore(path)

    def test_retention(self):
        first = self.archive()
        with self.assertRaises(ValueError):
            self.archive()
        db.check(first)

    def test_permissions(self):
        self.root.chmod(0o755)
        with self.assertRaises(ValueError):
            self.archive()

    def test_interruption(self):
        with patch.object(db, "check", side_effect=KeyboardInterrupt):
            with self.assertRaises(KeyboardInterrupt):
                self.archive()
        self.assertFalse(list(self.root.iterdir()))

    def test_shared_context(self):
        with self.assertRaises(ValueError):
            db.source("shared", self.uid)

    def test_wrong_owner(self):
        with self.assertRaises(ValueError):
            db.owned(lambda *a: '{"metadata":{"namespace":"shared"}}', self.uid)

    def test_no_live_restore(self):
        with self.assertRaises(TypeError):
            db.restore(self.root, target="live")

    def test_schema(self):
        self.assertEqual(len(db.schema()), 13)
        self.assertEqual(len(db.TABLES), 21)

    def test_manifest(self):
        persistent.validate()

    def test_retention_drift(self):
        text = persistent.render("overlays/persistent-lab")
        with patch.object(
            persistent,
            "render",
            side_effect=[
                text.replace("whenDeleted: Retain", "whenDeleted: Delete"),
                persistent.render("base"),
            ],
        ):
            with self.assertRaisesRegex(ValueError, "Unsafe storage"):
                persistent.validate()

    def test_digests(self):
        self.images[rc.USER] = "latest"
        with self.assertRaises(ValueError):
            rc.identities(self.images)

    def test_schema_drift(self):
        with self.assertRaisesRegex(ValueError, "Forward fix"):
            rc.rollback({"schema": {}})

    def test_dry_run(self):
        with patch.object(rc, "run") as run:
            previous = rc.plan(self.images, "checked")
            previous["secret"] = "sensitive"
            result = rc.plan(self.images, "checked", previous)
            self.assertNotIn("sensitive", json.dumps(result))
            self.assertFalse(result["authorized"])
            self.assertEqual(result["order"][1:4], [rc.USER, "verify revision and Flyway", rc.ACCOUNT])
            self.assertIn(rc.ENGINE, result["disabled"])
            run.assert_not_called()

    def test_manifest_records_inputs_without_credentials(self):
        manifest = rc.build_manifest(self.images)
        self.assertEqual(set(manifest), {"revision", "platform", "localConfigDigests", "inputSha256"})
        self.assertEqual(len(manifest["inputSha256"]), 11)
        self.assertEqual(manifest["revision"], rc.REV)

    def test_failed_ci(self):
        with patch.object(rc, "run", return_value='{"check_runs":[]}'):
            with self.assertRaises(ValueError):
                rc.checks()
