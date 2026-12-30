import json
import os
import sqlite3
import tempfile
import time
import unittest

import mac_transcriber


def _create_db(path: str, notes: list[tuple[int, int, int, int, int]], reps_count: int):
    conn = sqlite3.connect(path)
    conn.execute(
        "CREATE TABLE notes ("
        "_id INTEGER PRIMARY KEY, acq_reps INTEGER, ret_reps INTEGER, lapses INTEGER, last_rep INTEGER)"
    )
    conn.execute("CREATE TABLE reps (_id INTEGER PRIMARY KEY AUTOINCREMENT, note_id INTEGER)")
    conn.executemany(
        "INSERT INTO notes (_id, acq_reps, ret_reps, lapses, last_rep) VALUES (?, ?, ?, ?, ?)",
        notes,
    )
    conn.executemany("INSERT INTO reps (note_id) VALUES (?)", [(1,) for _ in range(reps_count)])
    conn.commit()
    conn.close()


class MonotonicHistoryInvariantTest(unittest.TestCase):
    def test_monotonic_progress_passes_cleanly(self):
        with tempfile.TemporaryDirectory() as tmp:
            ref = os.path.join(tmp, "ref.db")
            new = os.path.join(tmp, "new.db")
            _create_db(ref, [(1, 2, 5, 1, 100), (2, 1, 3, 0, 95)], reps_count=10)
            _create_db(new, [(1, 2, 6, 1, 101), (2, 1, 3, 0, 95), (3, 1, 0, 0, 101)], reps_count=12)

            report = mac_transcriber.verify_monotonic_history(new, ref)
            self.assertEqual(report["errors"], [])
            self.assertEqual(report["warnings"], [])
            self.assertEqual(report["reps_delta"], 2)
            self.assertEqual(report["regressed_ids"], [])

    def test_single_undo_warns_without_failing(self):
        with tempfile.TemporaryDirectory() as tmp:
            ref = os.path.join(tmp, "ref.db")
            new = os.path.join(tmp, "new.db")
            _create_db(ref, [(1, 2, 5, 1, 100), (2, 1, 3, 0, 95)], reps_count=10)
            _create_db(new, [(1, 2, 4, 1, 99), (2, 1, 3, 0, 95)], reps_count=10)

            report = mac_transcriber.verify_monotonic_history(new, ref)
            self.assertEqual(report["errors"], [])
            self.assertEqual(report["regressed_ids"], [1])
            self.assertEqual(len(report["warnings"]), 1)

    def test_reps_table_shrink_triggers_hard_error(self):
        with tempfile.TemporaryDirectory() as tmp:
            ref = os.path.join(tmp, "ref.db")
            new = os.path.join(tmp, "new.db")
            _create_db(ref, [(1, 2, 5, 1, 100)], reps_count=50)
            _create_db(new, [(1, 2, 5, 1, 100)], reps_count=49)

            report = mac_transcriber.verify_monotonic_history(new, ref)
            self.assertTrue(any("reps table shrank" in e for e in report["errors"]))

    def test_bulk_note_regression_triggers_hard_error(self):
        with tempfile.TemporaryDirectory() as tmp:
            ref = os.path.join(tmp, "ref.db")
            new = os.path.join(tmp, "new.db")
            _create_db(ref, [(1, 2, 5, 1, 100), (2, 2, 5, 1, 100), (3, 2, 5, 1, 100)], reps_count=50)
            _create_db(new, [(1, 2, 4, 1, 99), (2, 2, 4, 1, 99), (3, 2, 4, 1, 99)], reps_count=50)

            report = mac_transcriber.verify_monotonic_history(new, ref)
            self.assertTrue(any("surviving notes regressed" in e for e in report["errors"]))

    def test_catastrophic_note_wipe_triggers_hard_error(self):
        with tempfile.TemporaryDirectory() as tmp:
            ref = os.path.join(tmp, "ref.db")
            new = os.path.join(tmp, "new.db")
            ref_notes = [(i, 1, 1, 0, 10) for i in range(1, 201)]
            new_notes = ref_notes[:100]
            _create_db(ref, ref_notes, reps_count=200)
            _create_db(new, new_notes, reps_count=200)

            report = mac_transcriber.verify_monotonic_history(new, ref)
            self.assertTrue(any("notes table shrank sharply" in e for e in report["errors"]))


class TranscriptionHardeningTest(unittest.TestCase):
    def test_run_with_timeout_returns_result(self):
        self.assertEqual(mac_transcriber.run_with_timeout(lambda: "ok", 5), "ok")

    def test_run_with_timeout_raises_clip_timeout_error(self):
        with self.assertRaises(mac_transcriber.ClipTimeoutError):
            mac_transcriber.run_with_timeout(lambda: time.sleep(3), 1)

    def test_write_json_atomic_writes_cleanly(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = os.path.join(tmp, "out.json")
            mac_transcriber._write_json_atomic(target, [{"id": 1, "questionTranscript": "hello"}])
            self.assertFalse(os.path.exists(target + ".tmp"))
            with open(target) as f:
                self.assertEqual(json.load(f), [{"id": 1, "questionTranscript": "hello"}])


class DailySnapshotTest(unittest.TestCase):
    def test_first_snapshot_of_day_is_kept_on_rerun(self):
        with tempfile.TemporaryDirectory() as tmp:
            db = os.path.join(tmp, "live.db")
            backups = os.path.join(tmp, "backups")
            os.makedirs(backups)
            with open(db, "wb") as f:
                f.write(b"pre-push")
            path, created = mac_transcriber.save_daily_snapshot(db, backups, day_tag="20260101")
            self.assertTrue(created)

            with open(db, "wb") as f:
                f.write(b"post-push")
            path2, created2 = mac_transcriber.save_daily_snapshot(db, backups, day_tag="20260101")
            self.assertEqual(path, path2)
            self.assertFalse(created2)
            with open(path, "rb") as f:
                self.assertEqual(f.read(), b"pre-push")

            _, created3 = mac_transcriber.save_daily_snapshot(db, backups, day_tag="20260102")
            self.assertTrue(created3)


class ImportLogClassificationTest(unittest.TestCase):
    def test_success_line_is_ok(self):
        lines = [
            "Importing transcripts from /data/x.json in background...",
            "Successfully updated 3 notes (newlyApplied=3, newlyPending=0, moved=0), created 0 TTS cards.",
        ]
        status, line = mac_transcriber.classify_import_log(lines)
        self.assertEqual(status, "ok")
        self.assertIn("updated 3 notes", line)

    def test_error_line_is_failed(self):
        lines = ["Importing transcripts from /data/x.json in background...", "Error parsing or importing transcripts"]
        self.assertEqual(mac_transcriber.classify_import_log(lines)[0], "failed")

    def test_in_progress_is_pending(self):
        lines = ["Importing transcripts from /data/x.json in background..."]
        self.assertEqual(mac_transcriber.classify_import_log(lines), ("pending", ""))


if __name__ == "__main__":
    unittest.main()


class AuthoritativeDeviceGuardTest(unittest.TestCase):
    AUTH = "AUTH_PHONE_SERIAL"
    TEST = "TEST_PHONE_SERIAL"

    def setUp(self):
        self._orig_list = mac_transcriber.list_adb_devices
        self._orig_env = os.environ.get("MP_AUTHORITATIVE_SERIAL")
        os.environ["MP_AUTHORITATIVE_SERIAL"] = self.AUTH

    def tearDown(self):
        mac_transcriber.list_adb_devices = self._orig_list
        if self._orig_env is None:
            os.environ.pop("MP_AUTHORITATIVE_SERIAL", None)
        else:
            os.environ["MP_AUTHORITATIVE_SERIAL"] = self._orig_env

    def _connected(self, *serials):
        mac_transcriber.list_adb_devices = lambda physical_only=False: [(s, f"{s} device") for s in serials]

    def test_auto_resolve_ignores_test_phone_when_authoritative_absent(self):
        self._connected(self.TEST)
        self.assertIsNone(mac_transcriber.resolve_device_serial(None, physical_only=True))

    def test_auto_resolve_picks_authoritative_even_with_test_phone_connected(self):
        self._connected(self.TEST, self.AUTH)
        self.assertEqual(mac_transcriber.resolve_device_serial(None, physical_only=True), self.AUTH)

    def test_pull_from_explicit_test_phone_is_refused(self):
        self._connected(self.TEST)
        with self.assertRaises(mac_transcriber.NonAuthoritativeDeviceError):
            mac_transcriber.resolve_device_serial(self.TEST, physical_only=True, require_authoritative=True)

    def test_explicit_push_to_test_phone_still_allowed(self):
        self._connected(self.TEST)
        self.assertEqual(mac_transcriber.resolve_device_serial(self.TEST), self.TEST)

    def test_sync_backup_from_test_phone_returns_3_without_touching_local_db(self):
        self._connected(self.TEST)
        self.assertEqual(mac_transcriber.sync_backup_from_device(adb_serial=self.TEST), 3)

    def test_sync_backup_with_only_test_phone_reports_not_connected(self):
        self._connected(self.TEST)
        self.assertEqual(mac_transcriber.sync_backup_from_device(adb_serial=None), 2)
