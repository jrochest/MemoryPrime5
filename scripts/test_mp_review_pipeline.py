import json
import os
import sqlite3
import tempfile
import unittest

import mp_review


class MpReviewPipelineTest(unittest.TestCase):
    def test_prepare_wave_chunks_overlays_mlx_and_splits_into_chunks(self):
        with tempfile.TemporaryDirectory() as tmp:
            ids_dir = os.path.join(tmp, "nightly_test_ids")
            os.makedirs(ids_dir, exist_ok=True)

            wave1_notes = [
                {
                    "id": 100 + i,
                    "questionTranscript": f"Old Q {i}",
                    "answerTranscript": f"Old A {i}",
                }
                for i in range(60)
            ]
            with open(os.path.join(ids_dir, "chunk_001.json"), "w") as f:
                json.dump(wave1_notes, f)

            mlx_w1 = [
                {
                    "id": 100 + i,
                    "questionTranscript": f"Fresh Q {i}",
                    "answerTranscript": f"Fresh A {i}",
                    "questionTranscriptModel": "mlx-whisper-large-v3-turbo-mac",
                    "answerTranscriptModel": "mlx-whisper-large-v3-turbo-mac",
                }
                for i in range(60)
            ]
            with open(os.path.join(tmp, "nightly_test_mlx_w1.json"), "w") as f:
                json.dump(mlx_w1, f)

            res = mp_review.prepare_wave_chunks(
                batch_id="nightly_test",
                wave=1,
                chunk_size=25,
                wave_size=100,
                reviews_dir=tmp,
            )
            self.assertEqual(res["notes"], 60)
            self.assertEqual(res["chunkNums"], [1, 2, 3])
            self.assertEqual(res["combinedTranscripts"], 60)

            with open(os.path.join(tmp, "nightly_test", "chunk_001.json"), "r") as f:
                chunk1 = json.load(f)
            with open(os.path.join(tmp, "nightly_test", "chunk_003.json"), "r") as f:
                chunk3 = json.load(f)
            self.assertEqual(len(chunk1), 25)
            self.assertEqual(len(chunk3), 10)
            self.assertEqual(chunk1[0]["questionTranscript"], "Fresh Q 0")
            self.assertEqual(chunk3[-1]["answerTranscript"], "Fresh A 59")

    def test_audit_passes_clean_chunk_and_catches_violations(self):
        with tempfile.TemporaryDirectory() as tmp:
            in_notes = [
                {"id": 1, "questionTranscript": "What protocol secures web traffic?"},
                {"id": 2, "questionTranscript": "♪"},
                {"id": 3, "questionTranscript": "Android constant"},
            ]
            with open(os.path.join(tmp, "chunk_001.json"), "w") as f:
                json.dump(in_notes, f)

            clean_out = [
                {
                    "id": 1,
                    "isDubious": True,
                    "dubiousReason": "Tightened wording.",
                    "suggestedQuestion": "In web security, what cryptographic protocol encrypts HTTP? (Hint: Tango acronym)",
                    "suggestedAnswer": "TLS.",
                    "hint": "Successor to SSL operating at the transport layer.",
                },
                {
                    "id": 2,
                    "isDubious": True,
                    "dubiousReason": "Question clip is a music snippet.",
                    "suggestedQuestion": "Identify this song snippet.",
                    "suggestedAnswer": "Example Song.",
                    "hint": "Classic 1980s synth-pop opening riff.",
                    "useTtsForQuestion": False,
                },
                {
                    "id": 3,
                    "isDubious": False,
                    "dubiousReason": "",
                    "suggestedQuestion": "In Kotlin, what keyword declares an immutable reference?",
                    "suggestedAnswer": "Val.",
                    "hint": "Short for value, contrasted with mutable var.",
                },
            ]
            with open(os.path.join(tmp, "reviewed_chunk_001.json"), "w") as f:
                json.dump(clean_out, f)

            ok = mp_review.audit_reviewed_batch(tmp, chunk_num=1)
            self.assertEqual(ok["errors"], [])
            self.assertEqual(ok["stats"]["hintsPopulated"], 3)
            self.assertEqual(ok["stats"]["audioKept"], 1)

            bad_out = [
                {
                    "id": 1,
                    "isDubious": True,
                    "dubiousReason": "Test bad cases",
                    "suggestedQuestion": "In web security, what protocol encrypts HTTP? (Hint: Bravo)",
                    "suggestedAnswer": "Transport encryption.",
                    "hint": "Uses encrypted transport channels.",  # leaks transport + stem encrypt
                },
                {
                    "id": 2,
                    "isDubious": True,
                    "dubiousReason": "Missed music flag",
                    "suggestedQuestion": "Song?",
                    "suggestedAnswer": "Track.",
                    "hint": "Opening guitar riff.",
                },
                {
                    "id": 3,
                    "isDubious": True,
                    "dubiousReason": "Raw constant",
                    "suggestedQuestion": "What does AUDIOFOCUS_LOSS mean?",
                    "suggestedAnswer": "Permanent focus drop.",
                    "hint": "Losing playback priority cleanly.",
                },
            ]
            with open(os.path.join(tmp, "reviewed_chunk_001.json"), "w") as f:
                json.dump(bad_out, f)

            bad = mp_review.audit_reviewed_batch(tmp, chunk_num=1)
            errs = "\n".join(bad["errors"])
            self.assertIn("hint leaks answer", errs)
            self.assertIn("NATO cue", errs)
            self.assertIn("music clip missing useTtsForQuestion=false", errs)
            self.assertIn("ALL_CAPS_UNDERSCORE", errs)

    def test_soundanalysis_high_confidence_music_enforced_by_audit_and_merge(self):
        with tempfile.TemporaryDirectory() as tmp:
            batch_dir = os.path.join(tmp, "music_batch")
            os.makedirs(batch_dir, exist_ok=True)
            in_notes = [
                {
                    "id": 501,
                    "questionTranscript": "garbled lyrics",
                    "answerTranscript": "Song by Band.",
                    "questionMusicDetected": True,
                    "questionMusicConfidence": "high",
                    "questionMusicSummary": "music=0.81, dom=1.00, speech=0.22",
                }
            ]
            with open(os.path.join(batch_dir, "chunk_001.json"), "w") as f:
                json.dump(in_notes, f)

            # Reviewer forgot useTtsForQuestion=false -> audit MUST fail
            forgot_out = [
                {
                    "id": 501,
                    "isDubious": True,
                    "dubiousReason": "Cleaned title.",
                    "suggestedQuestion": "Identify this song clip.",
                    "suggestedAnswer": "Song by Band.",
                    "hint": "Classic 1960s soul call-and-response anthem.",
                }
            ]
            with open(os.path.join(batch_dir, "reviewed_chunk_001.json"), "w") as f:
                json.dump(forgot_out, f)

            audit_fail = mp_review.audit_reviewed_batch(batch_dir, chunk_num=1)
            self.assertTrue(
                any("SoundAnalysis detected high-confidence music" in e for e in audit_fail["errors"])
            )

            # Even if merge is called anyway, hard safety net forces useTtsForQuestion=False
            old_reviews = mp_review.REVIEWS_DIR
            old_reviewed_file = mp_review.REVIEWED_IDS_FILE
            try:
                mp_review.REVIEWS_DIR = tmp
                mp_review.REVIEWED_IDS_FILE = os.path.join(tmp, "reviewed_ids.json")
                ns = type(
                    "Args",
                    (),
                    {
                        "batch_id": "music_batch",
                        "include_transcripts": None,
                        "tts_all": True,
                        "stage_pending": False,
                        "clear_marked": False,
                        "model": "test-model",
                        "output": None,
                        "no_default_output": True,
                    },
                )()
                mp_review.cmd_merge(ns)
                with open(os.path.join(batch_dir, "push_payload.json"), "r") as f:
                    payload = json.load(f)
                self.assertEqual(len(payload), 1)
                self.assertFalse(payload[0]["useTtsForQuestion"])
                self.assertTrue(payload[0]["useTtsForAnswer"])
            finally:
                mp_review.REVIEWS_DIR = old_reviews
                mp_review.REVIEWED_IDS_FILE = old_reviewed_file

            # When reviewer explicitly sets useTtsForQuestion=False -> audit PASSES
            forgot_out[0]["useTtsForQuestion"] = False
            with open(os.path.join(batch_dir, "reviewed_chunk_001.json"), "w") as f:
                json.dump(forgot_out, f)
            audit_ok = mp_review.audit_reviewed_batch(batch_dir, chunk_num=1)
            self.assertEqual(audit_ok["errors"], [])

    def test_retire_to_deck_protects_inactive_and_personal_decks(self):
        with tempfile.TemporaryDirectory() as tmp:
            db_path = os.path.join(tmp, "test.db")
            conn = sqlite3.connect(db_path)
            conn.execute("CREATE TABLE decks (_id INTEGER PRIMARY KEY, name TEXT)")
            conn.execute("CREATE TABLE notes (_id INTEGER PRIMARY KEY, category TEXT, lapses INTEGER)")
            conn.executemany(
                "INSERT INTO decks (_id, name) VALUES (?, ?)",
                [
                    (1, "New Trivia (saved) active"),
                    (1003, "personal archive inactive"),
                    (1009, "Retired (saved) inactive"),
                ],
            )
            conn.executemany(
                "INSERT INTO notes (_id, category, lapses) VALUES (?, ?, ?)",
                [
                    (10, "1", 12),
                    (11, "1", 2),
                    (12, "1003", 15),
                    (13, "1009", 9),
                ],
            )
            conn.commit()
            conn.close()

            payload, skipped = mp_review.build_retire_to_deck_payload(
                candidate_ids=[10, 11, 12, 13],
                db_path=db_path,
                deck_name="Retired (saved) inactive",
                min_lapses=4,
            )
            self.assertEqual(
                payload,
                [{"id": 10, "moveToDeckName": "Retired (saved) inactive", "onlyFromCategory": 1}],
            )
            self.assertEqual(skipped, [12, 13])


if __name__ == "__main__":
    unittest.main()
