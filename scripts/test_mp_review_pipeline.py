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
                {"id": 1, "questionTranscript": "What protocol secures web traffic? Tango acronym."},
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
                },
                {
                    "id": 2,
                    "isDubious": True,
                    "dubiousReason": "Question clip is a music snippet.",
                    "suggestedQuestion": "Identify this song snippet.",
                    "suggestedAnswer": "Example Song.",
                    "useTtsForQuestion": False,
                },
                {
                    "id": 3,
                    "isDubious": False,
                    "dubiousReason": "",
                    "suggestedQuestion": "In Kotlin, what keyword declares an immutable reference?",
                    "suggestedAnswer": "Val.",
                },
            ]
            with open(os.path.join(tmp, "reviewed_chunk_001.json"), "w") as f:
                json.dump(clean_out, f)

            ok = mp_review.audit_reviewed_batch(tmp, chunk_num=1)
            self.assertEqual(ok["errors"], [])
            self.assertEqual(ok["stats"]["audioKept"], 1)

            bad_out = [
                {
                    "id": 1,
                    "isDubious": True,
                    "dubiousReason": "Test bad cases",
                    "suggestedQuestion": "In web security, what protocol encrypts HTTP? (Hint: Bravo)",
                    "suggestedAnswer": "Transport encryption.",
                },
                {
                    "id": 2,
                    "isDubious": True,
                    "dubiousReason": "Missed music flag",
                    "suggestedQuestion": "Song?",
                    "suggestedAnswer": "Track.",
                },
                {
                    "id": 3,
                    "isDubious": True,
                    "dubiousReason": "Raw constant",
                    "suggestedQuestion": "What does AUDIOFOCUS_LOSS mean?",
                    "suggestedAnswer": "Permanent focus drop.",
                },
            ]
            with open(os.path.join(tmp, "reviewed_chunk_001.json"), "w") as f:
                json.dump(bad_out, f)

            bad = mp_review.audit_reviewed_batch(tmp, chunk_num=1)
            errs = "\n".join(bad["errors"])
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

    def test_queue_export_continues_to_upcoming_due_soonest_in_practiced_deck(self):
        with tempfile.TemporaryDirectory() as tmp:
            db_path = os.path.join(tmp, "test.db")
            conn = sqlite3.connect(db_path)
            conn.execute("CREATE TABLE decks (_id INTEGER PRIMARY KEY, name TEXT)")
            conn.execute(
                """
                CREATE TABLE notes (
                    _id INTEGER PRIMARY KEY, grade TEXT, question TEXT, answer TEXT,
                    category TEXT, lapses INTEGER, last_rep INTEGER, next_rep INTEGER,
                    priority INTEGER, question_transcript TEXT, answer_transcript TEXT,
                    question_transcript_model TEXT, answer_transcript_model TEXT,
                    ai_reviewed_at INTEGER, ai_suggestion_status INTEGER,
                    use_tts_for_question INTEGER, use_tts_for_answer INTEGER
                )
                """
            )
            conn.execute("CREATE TABLE reps (_id INTEGER PRIMARY KEY, note_id INTEGER, time_stamp INTEGER)")
            days = mp_review.current_days_since_start()
            conn.executemany(
                "INSERT INTO decks (_id, name) VALUES (?, ?)",
                [(1, "Main Active"), (2, "Dormant Active")],
            )
            conn.executemany(
                """
                INSERT INTO notes VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                [
                    (101, "4", "1.m4a", "2.m4a", "1", 0, days - 5, days - 1, 100, "Q overdue", "A", "", "", 0, 0, 0, 0),
                    (102, "4", "3.m4a", "4.m4a", "1", 0, days - 2, days + 2, 100, "Q soon", "A", "", "", 0, 0, 0, 0),
                    (103, "4", "5.m4a", "6.m4a", "1", 0, days - 2, days + 20, 100, "Q later", "A", "", "", 0, 0, 0, 0),
                    (201, "4", "7.m4a", "8.m4a", "2", 0, days - 10, days - 5, 100, "Q dormant", "A", "", "", 0, 0, 0, 0),
                ],
            )
            # Only Deck #1 was practiced recently
            conn.execute("INSERT INTO reps VALUES (1, 101, 1795500000000)")
            conn.commit()
            conn.close()

            old_db = mp_review.LOCAL_DB
            old_latest_db = mp_review.LATEST_DEVICE_DB
            old_reviews = mp_review.REVIEWS_DIR
            old_reviewed_file = mp_review.REVIEWED_IDS_FILE
            try:
                mp_review.LOCAL_DB = db_path
                mp_review.LATEST_DEVICE_DB = db_path
                mp_review.REVIEWS_DIR = tmp
                mp_review.REVIEWED_IDS_FILE = os.path.join(tmp, "reviewed_ids.json")
                ns = type(
                    "Args",
                    (),
                    {
                        "order": "queue",
                        "deck": None,
                        "limit": 3,
                        "chunk_size": 10,
                        "allow_untranscribed": True,
                        "include_reviewed": False,
                        "max_id": None,
                        "min_id": None,
                        "transcripts_json": None,
                        "batch_id": "qtest",
                        "db": db_path,
                    },
                )()
                mp_review.cmd_export(ns)
                with open(os.path.join(tmp, "qtest", "chunk_001.json")) as f:
                    exported = json.load(f)
                self.assertEqual([n["id"] for n in exported], [101, 102, 103])
            finally:
                mp_review.LOCAL_DB = old_db
                mp_review.LATEST_DEVICE_DB = old_latest_db
                mp_review.REVIEWS_DIR = old_reviews
                mp_review.REVIEWED_IDS_FILE = old_reviewed_file

    def test_audit_rejects_splits_and_retire_and_merge_writes_flagged_leeches(self):
        with tempfile.TemporaryDirectory() as tmp:
            batch_dir = os.path.join(tmp, "leech_batch")
            os.makedirs(batch_dir, exist_ok=True)
            in_notes = [
                {
                    "id": 701,
                    "deck": "New Trivia (saved) active",
                    "lapses": 6,
                    "questionTranscript": "What is MRSA?",
                    "answerTranscript": "A drug-resistant staph bacterium.",
                }
            ]
            with open(os.path.join(batch_dir, "chunk_001.json"), "w") as f:
                json.dump(in_notes, f)

            bad_out = [
                {
                    "id": 701,
                    "isDubious": False,
                    "dubiousReason": "",
                    "suggestedQuestion": "What is MRSA?",
                    "suggestedAnswer": "A drug-resistant staph bacterium.",
                    "suggestRetire": True,
                    "proposedSplits": [{"question": "Q2", "answer": "A2"}],
                }
            ]
            with open(os.path.join(batch_dir, "reviewed_chunk_001.json"), "w") as f:
                json.dump(bad_out, f)

            bad_res = mp_review.audit_reviewed_batch(batch_dir, chunk_num=1)
            errs = "\n".join(bad_res["errors"])
            self.assertIn("suggestRetire is disabled", errs)
            self.assertIn("proposedSplits is disabled", errs)

            good_out = [
                {
                    "id": 701,
                    "isDubious": False,
                    "dubiousReason": "",
                    "suggestedQuestion": "What is MRSA?",
                    "suggestedAnswer": "A drug-resistant staph bacterium.",
                    "flagLeech": True,
                    "leechReason": "6 lapses — consider reviewing yourself.",
                }
            ]
            with open(os.path.join(batch_dir, "reviewed_chunk_001.json"), "w") as f:
                json.dump(good_out, f)

            ok_res = mp_review.audit_reviewed_batch(batch_dir, chunk_num=1)
            self.assertEqual(ok_res["errors"], [])
            self.assertEqual(ok_res["stats"]["flaggedLeeches"], 1)

            old_reviews = mp_review.REVIEWS_DIR
            old_reviewed_file = mp_review.REVIEWED_IDS_FILE
            try:
                mp_review.REVIEWS_DIR = tmp
                mp_review.REVIEWED_IDS_FILE = os.path.join(tmp, "reviewed_ids.json")
                ns = type(
                    "Args",
                    (),
                    {
                        "batch_id": "leech_batch",
                        "include_transcripts": None,
                        "tts_all": True,
                        "stage_pending": False,
                        "clear_marked": False,
                        "force_update": True,
                        "model": "test-model",
                        "output": None,
                        "no_default_output": True,
                    },
                )()
                mp_review.cmd_merge(ns)
                with open(os.path.join(batch_dir, "push_payload.json"), "r") as f:
                    payload = json.load(f)
                self.assertTrue(payload[0]["forceUpdate"])
                with open(os.path.join(batch_dir, "flagged_leeches.json"), "r") as f:
                    leeches = json.load(f)
                self.assertEqual(len(leeches), 1)
                self.assertEqual(leeches[0]["id"], 701)
            finally:
                mp_review.REVIEWS_DIR = old_reviews
                mp_review.REVIEWED_IDS_FILE = old_reviewed_file

    def test_action_report_prioritizes_active_marked_and_omits_leeches_and_runs(self):
        state = {
            "runs": [
                {
                    "timestamp": "2026-12-01 01:00",
                    "note": "Routine nightly sync",
                    "transcribed": 500,
                    "reviewed": 500,
                    "autoApplied": 500,
                    "markedCount": 2,
                    "backupPath": "/tmp/backup.db",
                }
            ],
            "diagnosesById": {
                "10": {
                    "id": 10,
                    "diagnosis": "Audio noun misheard.",
                    "proposedQuestion": "Corrected Q?",
                    "proposedAnswer": "Corrected A.",
                }
            },
            "feedbackById": {
                "10": {
                    "id": 10,
                    "deck": "Main Active",
                    "signalKinds": ["edited_q"],
                    "aiOriginalSuggestedQ": "Wrong Q?",
                    "finalQ": "User Q?",
                    "userEditedQ": True,
                },
                "20": {
                    "id": 20,
                    "deck": "Main Active",
                    "signalKinds": ["feedback", "edited_q"],
                    "aiOriginalSuggestedQ": "Pattern Q?",
                    "finalQ": "Patent Q?",
                    "userEditedQ": True,
                    "feedback": "patent not pattern",
                },
            },
            "ruleProposals": ["Keep domain nouns faithful to audio."],
            "flaggedLeeches": {
                "999": {
                    "id": 999,
                    "deck": "Main Active",
                    "lapses": 15,
                    "question": "Chronic leech card?",
                    "answer": "Leech answer.",
                    "reason": "15 lapses",
                }
            },
        }
        marked_items = [
            {
                "id": 10,
                "deck": "Main Active",
                "status": "approved",
                "ttsMode": "tts_both",
                "markedForReviewAt": 1700000001000,
                "reviewModel": "test",
                "questionAudio": "1.m4a",
                "answerAudio": "2.m4a",
                "originalTranscriptQ": "Orig Q?",
                "originalTranscriptA": "Orig A.",
                "finalQ": "User Q?",
                "finalA": "Orig A.",
                "dubiousReason": "",
                "feedback": "",
                "feedbackAudio": "",
                "feedbackAudioTranscript": "",
                "userEditedQ": True,
                "userEditedA": False,
                "aiOriginalSuggestedQ": "Wrong Q?",
            },
            {
                "id": 11,
                "deck": "Main Active",
                "status": "approved",
                "ttsMode": "tts_both",
                "markedForReviewAt": 1700000000000,
                "reviewModel": "test",
                "questionAudio": "3.m4a",
                "answerAudio": "4.m4a",
                "originalTranscriptQ": "Voice Q?",
                "originalTranscriptA": "Voice A.",
                "finalQ": "Voice Q?",
                "finalA": "Voice A.",
                "dubiousReason": "",
                "feedback": "",
                "feedbackAudio": "5.m4a",
                "feedbackAudioTranscript": "Please adjust this wording.",
                "userEditedQ": False,
                "userEditedA": False,
            },
            {
                "id": 12,
                "deck": "Archive (inactive)",
                "status": "approved",
                "ttsMode": "tts_both",
                "markedForReviewAt": 1700000002000,
                "reviewModel": "test",
                "questionAudio": "",
                "answerAudio": "",
                "originalTranscriptQ": "Old archived Q?",
                "originalTranscriptA": "Old archived A.",
                "finalQ": "Old archived Q?",
                "finalA": "Old archived A.",
                "dubiousReason": "",
                "feedback": "",
                "feedbackAudio": "",
                "feedbackAudioTranscript": "",
                "userEditedQ": False,
                "userEditedA": False,
            },
        ]

        action_md = mp_review.render_action_markdown(state, marked_items)
        # Voice-feedback active card (#11) is prioritized ahead of #10
        self.assertLess(action_md.index("NOTE #11"), action_md.index("NOTE #10"))
        # Inactive card (#12) is separated under the inactive section
        self.assertIn("MARKED NOTES IN INACTIVE DECKS (1", action_md)
        self.assertIn("**#12**", action_md)
        # Rule proposal and non-duplicate feedback (#20) are prominently present
        self.assertIn("Keep domain nouns faithful to audio.", action_md)
        self.assertIn("NOTE #20", action_md)
        self.assertNotIn("1. NOTE #10", action_md)  # deduplicated from Other Edits
        # Run history and leech wall are omitted from the action-only report
        self.assertNotIn("Routine nightly sync", action_md)
        self.assertNotIn("Chronic leech card?", action_md)

        cum_md = mp_review.render_cumulative_markdown(state, marked_items)
        # Cumulative report puts Active Marked & Rule Updates BEFORE Run History & Leeches
        self.assertLess(cum_md.index("Marked Notes for Discussion — Active Decks"), cum_md.index("Run History"))
        self.assertLess(cum_md.index("Proposed `docs/note_rules.md` Updates"), cum_md.index("Flagged Leeches"))
        self.assertIn("action_report.md", cum_md)

    def test_per_part_locale_audit_and_merge(self):
        self.assertEqual(mp_review.normalize_note_locale("es"), ("es", True))
        self.assertEqual(mp_review.normalize_note_locale("es_mx"), ("es-MX", True))
        self.assertEqual(mp_review.normalize_note_locale("en-US"), ("", True))
        self.assertEqual(mp_review.normalize_note_locale("en, es"), ("", False))

        with tempfile.TemporaryDirectory() as tmp:
            batch_dir = os.path.join(tmp, "locale_batch")
            os.makedirs(batch_dir, exist_ok=True)
            in_notes = [
                {
                    "id": 801,
                    "deck": "Main Active",
                    "questionTranscript": "How do you say good morning in Spanish?",
                    "answerTranscript": "Buenos días.",
                }
            ]
            with open(os.path.join(batch_dir, "chunk_001.json"), "w") as f:
                json.dump(in_notes, f)

            # Mixed locale tag must fail audit
            bad_out = [
                {
                    "id": 801,
                    "isDubious": False,
                    "dubiousReason": "",
                    "suggestedQuestion": "How do you say good morning in Spanish?",
                    "suggestedAnswer": "Buenos días.",
                    "answerLocale": "en, es",
                }
            ]
            with open(os.path.join(batch_dir, "reviewed_chunk_001.json"), "w") as f:
                json.dump(bad_out, f)
            bad_res = mp_review.audit_reviewed_batch(batch_dir, chunk_num=1)
            self.assertTrue(any("invalid answerLocale" in e for e in bad_res["errors"]))

            # Clean single locale tag passes audit and flows into push_payload.json
            good_out = [
                {
                    "id": 801,
                    "isDubious": False,
                    "dubiousReason": "",
                    "suggestedQuestion": "How do you say good morning in Spanish?",
                    "suggestedAnswer": "Buenos días.",
                    "questionLocale": "",
                    "answerLocale": "es_mx",
                }
            ]
            with open(os.path.join(batch_dir, "reviewed_chunk_001.json"), "w") as f:
                json.dump(good_out, f)
            ok_res = mp_review.audit_reviewed_batch(batch_dir, chunk_num=1)
            self.assertEqual(ok_res["errors"], [])
            self.assertEqual(ok_res["stats"]["localeTagged"], 1)

            old_reviews = mp_review.REVIEWS_DIR
            old_reviewed_file = mp_review.REVIEWED_IDS_FILE
            try:
                mp_review.REVIEWS_DIR = tmp
                mp_review.REVIEWED_IDS_FILE = os.path.join(tmp, "reviewed_ids.json")
                ns = type(
                    "Args",
                    (),
                    {
                        "batch_id": "locale_batch",
                        "include_transcripts": None,
                        "tts_all": True,
                        "stage_pending": False,
                        "clear_marked": False,
                        "force_update": False,
                        "model": "test-model",
                        "output": None,
                        "no_default_output": True,
                    },
                )()
                mp_review.cmd_merge(ns)
                with open(os.path.join(batch_dir, "push_payload.json"), "r") as f:
                    payload = json.load(f)
                self.assertEqual(payload[0]["questionLocale"], "")
                self.assertEqual(payload[0]["answerLocale"], "es-MX")
                self.assertTrue(payload[0]["useTtsForAnswer"])
            finally:
                mp_review.REVIEWS_DIR = old_reviews
                mp_review.REVIEWED_IDS_FILE = old_reviewed_file

    def test_queue_export_includes_approved_note_with_fresh_rerecording(self):
        with tempfile.TemporaryDirectory() as tmp:
            db_path = os.path.join(tmp, "memory_droid.db")
            conn = sqlite3.connect(db_path)
            conn.execute("CREATE TABLE decks (_id INTEGER PRIMARY KEY, name TEXT)")
            conn.execute("INSERT INTO decks VALUES (1, 'Main Active')")
            conn.execute(
                """
                CREATE TABLE notes (
                    _id INTEGER PRIMARY KEY, category INTEGER, grade INTEGER,
                    lapses INTEGER, last_rep INTEGER, next_rep INTEGER, priority INTEGER,
                    question TEXT, answer TEXT,
                    question_transcript TEXT, answer_transcript TEXT,
                    question_transcript_model TEXT, answer_transcript_model TEXT,
                    ai_reviewed_at INTEGER, ai_suggestion_status INTEGER,
                    use_tts_for_question INTEGER, use_tts_for_answer INTEGER,
                    question_audio_updated_at INTEGER, answer_audio_updated_at INTEGER
                )
                """
            )
            # Note 901: approved, but Question audio was re-recorded after ai_reviewed_at -> MUST export.
            conn.execute(
                """
                INSERT INTO notes VALUES (
                    901, 1, 1, 0, 100, 100, 100, 'new_q.m4a', 'old_a.m4a',
                    NULL, 'Answer text.', NULL, 'mlx-whisper-large-v3-turbo-mac',
                    1000, 2, 0, 1, 2000, 500
                )
                """
            )
            # Note 902: approved, no newer audio update -> MUST skip.
            conn.execute(
                """
                INSERT INTO notes VALUES (
                    902, 1, 1, 0, 100, 100, 100, 'q2.m4a', 'a2.m4a',
                    'Q2 text.', 'A2 text.', 'mlx-whisper-large-v3-turbo-mac', 'mlx-whisper-large-v3-turbo-mac',
                    1000, 2, 1, 1, 500, 500
                )
                """
            )
            conn.commit()
            conn.close()

            old_db = mp_review.LOCAL_DB
            old_reviews = mp_review.REVIEWS_DIR
            old_reviewed = mp_review.REVIEWED_IDS_FILE
            try:
                mp_review.LOCAL_DB = db_path
                mp_review.REVIEWS_DIR = tmp
                mp_review.REVIEWED_IDS_FILE = os.path.join(tmp, "reviewed_ids.json")
                with open(mp_review.REVIEWED_IDS_FILE, "w") as f:
                    json.dump({"901": {}, "902": {}}, f)
                ns = type(
                    "Args",
                    (),
                    {
                        "order": "queue",
                        "deck": None,
                        "limit": 10,
                        "chunk_size": 10,
                        "min_id": None,
                        "max_id": None,
                        "include_reviewed": False,
                        "allow_untranscribed": True,
                        "transcripts_json": None,
                        "batch_id": "rerec_export",
                    },
                )()
                mp_review.cmd_export(ns)
                with open(os.path.join(tmp, "rerec_export", "chunk_001.json"), "r") as f:
                    exported = json.load(f)
                self.assertEqual([n["id"] for n in exported], [901])
            finally:
                mp_review.LOCAL_DB = old_db
                mp_review.REVIEWS_DIR = old_reviews
                mp_review.REVIEWED_IDS_FILE = old_reviewed


    def test_audit_catches_answer_leaks_unsolicited_nato_and_bloat_warnings(self):
        with tempfile.TemporaryDirectory() as tmp:
            in_notes = [
                {
                    "id": 10,
                    "questionTranscript": "Famous World War I flying ace nickname.",
                    "answerTranscript": "Red Baron.",
                },
                {
                    "id": 11,
                    "questionTranscript": "What package provides functional pipeline APIs in Java?",
                    "answerTranscript": "java.util.stream",
                },
                {
                    "id": 12,
                    "questionTranscript": "Who composed Symphony Example?",
                    "answerTranscript": "Clara Vance.",
                },
                {
                    "id": 13,
                    "questionTranscript": "Who wrote the novel?",
                    "answerTranscript": "Jane Doe.",
                    "aiFeedback": "Add NATO hint Juliett, Delta please",
                },
                {
                    "id": 14,
                    "questionTranscript": "Is it Silver Lake or Silvers Lake?",
                    "answerTranscript": "Silver Lake.",
                },
            ]
            with open(os.path.join(tmp, "chunk_001.json"), "w") as f:
                json.dump(in_notes, f)

            bad_out = [
                {
                    "id": 10,
                    "isDubious": True,
                    "dubiousReason": "Clarified nickname.",
                    "suggestedQuestion": "In aviation history, what was the baronial nickname of the famous red-plane pilot?",
                    "suggestedAnswer": "Red Baron.",
                },
                {
                    "id": 11,
                    "isDubious": True,
                    "dubiousReason": "Clarified package.",
                    "suggestedQuestion": "In Java, which package provides high-level streaming utilities for functional pipelines?",
                    "suggestedAnswer": "java dot util dot stream.",
                },
                {
                    "id": 12,
                    "isDubious": False,
                    "dubiousReason": "",
                    "suggestedQuestion": "In 1998 classical music, which celebrated symphonic composer created the award winning orchestral work Symphony Example? (Hint: Charlie, Victor)",
                    "suggestedAnswer": "Clara Vance.",
                },
                {
                    "id": 13,
                    "isDubious": True,
                    "dubiousReason": "Added requested hint.",
                    "suggestedQuestion": "Who wrote the novel? (Hint: Juliett, Delta)",
                    "suggestedAnswer": "Jane Doe.",
                },
                {
                    "id": 14,
                    "isDubious": False,
                    "dubiousReason": "",
                    "suggestedQuestion": "In geography, is the landmark Silver Lake or Silvers Lake?",
                    "suggestedAnswer": "Silver Lake.",
                },
            ]
            with open(os.path.join(tmp, "reviewed_chunk_001.json"), "w") as f:
                json.dump(bad_out, f)

            res = mp_review.audit_reviewed_batch(tmp, chunk_num=1)
            errs = "\n".join(res["errors"])
            warns = "\n".join(res["warnings"])

            self.assertIn("#10: answer-word/stem leak", errs)
            self.assertIn("baronial", errs)
            self.assertIn("#11: answer-word/stem leak", errs)
            self.assertIn("#12: unsolicited NATO hint", errs)
            # #13 explicitly asked for hint in feedback -> must NOT trigger unsolicited NATO error
            self.assertNotIn("#13:", errs)
            # #14 is forced-choice ("or") -> must NOT trigger leak error
            self.assertNotIn("#14:", errs)
            # #12 injected unmentioned year 1998 and bloated 4 -> 18 words -> both warnings
            self.assertIn("#12: injected unmentioned year", warns)
            self.assertIn("#12: heavy question expansion", warns)

    def test_audit_accepts_spoken_letter_cues_accents_and_soft_prefix_overlap(self):
        with tempfile.TemporaryDirectory() as tmp:
            in_notes = [
                {"id": 20, "questionTranscript": "M-word for a negative supplement label.", "answerTranscript": "Mislabeled."},
                {"id": 21, "questionTranscript": "One driver of strength gains, P phrase.", "answerTranscript": "Progressive overload."},
                {"id": 22, "questionTranscript": "SC, the thing that wraps a callback.", "answerTranscript": "suspendCoroutine"},
                {"id": 23, "questionTranscript": "The siege plan against Münster, three words.", "answerTranscript": "Wall around Münster."},
                {"id": 24, "questionTranscript": "What replaced the zoom setter method?", "answerTranscript": "setTextSize"},
            ]
            out = [
                {"id": 20, "isDubious": False, "dubiousReason": "", "suggestedQuestion": "What negative word describes many supplements? (Hint: Mike)", "suggestedAnswer": "Mislabeled."},
                {"id": 21, "isDubious": False, "dubiousReason": "", "suggestedQuestion": "In strength training, what drives muscle growth? (Hint: Papa phrase)", "suggestedAnswer": "Progressive overload."},
                {"id": 22, "isDubious": False, "dubiousReason": "", "suggestedQuestion": "In Kotlin, what wraps a callback as a suspending call? (Hint: Sierra, Charlie)", "suggestedAnswer": "suspendCoroutine"},
                {"id": 23, "isDubious": False, "dubiousReason": "", "suggestedQuestion": "During the Münster Rebellion, what was the three-word siege plan?", "suggestedAnswer": "Wall around Münster."},
                {"id": 24, "isDubious": False, "dubiousReason": "", "suggestedQuestion": "In Android, which method came before setTextZoom?", "suggestedAnswer": "setTextSize."},
            ]
            with open(os.path.join(tmp, "chunk_001.json"), "w") as f:
                json.dump(in_notes, f)
            with open(os.path.join(tmp, "reviewed_chunk_001.json"), "w") as f:
                json.dump(out, f)
            res = mp_review.audit_reviewed_batch(tmp, chunk_num=1)
            self.assertEqual(res["errors"], [])
            self.assertIn("#24: possible answer-prefix overlap", "\n".join(res["warnings"]))

    def test_dual_visual_and_spoken_tts_audit_merge_and_report(self):
        self.assertEqual(mp_review.normalize_tts_text_override("!!", "Exclamation point, exclamation point."), ("Exclamation point, exclamation point.", True))
        self.assertEqual(mp_review.normalize_tts_text_override("BinarySearch", "BinarySearch"), ("", True))
        self.assertEqual(mp_review.normalize_tts_text_override("!!", 123), ("", False))

        with tempfile.TemporaryDirectory() as tmp:
            batch_dir = os.path.join(tmp, "dual_tts_batch")
            os.makedirs(batch_dir, exist_ok=True)
            in_notes = [
                {
                    "id": 950,
                    "deck": "Main Active",
                    "questionTranscript": "In Kotlin, what operator asserts non-null? Echo, Papa, Echo, Papa.",
                    "answerTranscript": "Exclamation point, exclamation point.",
                },
                {
                    "id": 951,
                    "deck": "Main Active",
                    "questionTranscript": "What Android constant lowers volume briefly during audio focus loss?",
                    "answerTranscript": "AudioFocus loss transient can duck.",
                },
                {
                    "id": 952,
                    "deck": "Main Active",
                    "questionTranscript": "What TypeScript union syntax holds string or number?",
                    "answerTranscript": "string pipe number.",
                },
            ]
            with open(os.path.join(batch_dir, "chunk_001.json"), "w") as f:
                json.dump(in_notes, f)

            # Bad case: raw symbols or ALL_CAPS_UNDERSCORE inside spoken override, plus leak in spoken Q.
            bad_out = [
                {
                    "id": 950,
                    "isDubious": False,
                    "dubiousReason": "",
                    "suggestedQuestion": "In Kotlin, what operator asserts non-null? (Hint: Echo, Papa, Echo, Papa)",
                    "suggestedAnswer": "!!",
                    "answerTtsText": "!!",
                },
                {
                    "id": 951,
                    "isDubious": False,
                    "dubiousReason": "",
                    "suggestedQuestion": "What Android constant lowers volume briefly during audio focus loss?",
                    "suggestedAnswer": "AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK",
                    "answerTtsText": "AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK",
                },
                {
                    "id": 952,
                    "isDubious": False,
                    "dubiousReason": "",
                    "suggestedQuestion": "What TypeScript syntax holds string or number?",
                    "questionTtsText": "What TypeScript syntax uses string | number?",
                    "suggestedAnswer": "string | number",
                    "answerTtsText": "string | number",
                },
            ]
            with open(os.path.join(batch_dir, "reviewed_chunk_001.json"), "w") as f:
                json.dump(bad_out, f)
            bad_res = mp_review.audit_reviewed_batch(batch_dir, chunk_num=1)
            bad_errs = "\n".join(bad_res["errors"])
            self.assertIn("#951 (A): raw ALL_CAPS_UNDERSCORE", bad_errs)
            self.assertIn("#952 (Q): spoken TTS override still contains raw symbol", bad_errs)

            # Clean dual visual + spoken case passes audit (including visual ALL_CAPS_UNDERSCORE + NATO on spoken answer)
            good_out = [
                {
                    "id": 950,
                    "isDubious": False,
                    "dubiousReason": "",
                    "suggestedQuestion": "In Kotlin, what operator asserts non-null? (Hint: Echo, Papa, Echo, Papa)",
                    "suggestedAnswer": "!!",
                    "answerTtsText": "Exclamation point, exclamation point.",
                },
                {
                    "id": 951,
                    "isDubious": False,
                    "dubiousReason": "",
                    "suggestedQuestion": "What Android constant lowers volume briefly during audio focus loss?",
                    "suggestedAnswer": "AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK",
                    "answerTtsText": "AudioFocus loss transient can duck.",
                },
                {
                    "id": 952,
                    "isDubious": False,
                    "dubiousReason": "",
                    "suggestedQuestion": "What TypeScript union syntax holds string or number?",
                    "questionTtsText": "What TypeScript union syntax holds string or number?",
                    "suggestedAnswer": "string | number",
                    "answerTtsText": "string pipe number.",
                },
            ]
            with open(os.path.join(batch_dir, "reviewed_chunk_001.json"), "w") as f:
                json.dump(good_out, f)
            ok_res = mp_review.audit_reviewed_batch(batch_dir, chunk_num=1)
            self.assertEqual(ok_res["errors"], [])
            self.assertEqual(ok_res["stats"]["dualTtsText"], 3)
            self.assertTrue(any("#952: questionTtsText is identical" in w for w in ok_res["warnings"]))

            old_reviews = mp_review.REVIEWS_DIR
            old_reviewed_file = mp_review.REVIEWED_IDS_FILE
            try:
                mp_review.REVIEWS_DIR = tmp
                mp_review.REVIEWED_IDS_FILE = os.path.join(tmp, "reviewed_ids.json")
                ns = type(
                    "Args",
                    (),
                    {
                        "batch_id": "dual_tts_batch",
                        "include_transcripts": None,
                        "tts_all": False,
                        "stage_pending": False,
                        "clear_marked": False,
                        "force_update": False,
                        "model": "test-model",
                        "output": None,
                        "no_default_output": True,
                    },
                )()
                mp_review.cmd_merge(ns)
                with open(os.path.join(batch_dir, "push_payload.json"), "r") as f:
                    payload = json.load(f)
                self.assertEqual(payload[0]["aiSuggestedAnswer"], "!!")
                self.assertEqual(payload[0]["answerTtsText"], "Exclamation point, exclamation point.")
                self.assertEqual(payload[0]["aiSuggestionStatus"], 2)
                self.assertEqual(payload[1]["aiSuggestedAnswer"], "AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK")
                self.assertEqual(payload[1]["answerTtsText"], "AudioFocus loss transient can duck.")
                # Identical questionTtsText normalizes to empty string on merge.
                self.assertEqual(payload[2]["questionTtsText"], "")
                self.assertEqual(payload[2]["answerTtsText"], "string pipe number.")
            finally:
                mp_review.REVIEWS_DIR = old_reviews
                mp_review.REVIEWED_IDS_FILE = old_reviewed_file

        # Verify decision_signature stays backwards-compatible when TTS overrides are empty
        sig_old = mp_review.decision_signature(2, True, True, 0, 100, "", "Q", "A", "", "", "", "")
        sig_same = mp_review.decision_signature(2, True, True, 0, 100, "", "Q", "A", "", "", "", "", "", "")
        sig_dual = mp_review.decision_signature(2, True, True, 0, 100, "", "Q", "!!", "", "", "", "", "", "Exclamation point, exclamation point.")
        self.assertEqual(sig_old, sig_same)
        self.assertNotEqual(sig_old, sig_dual)

        # Verify action & cumulative markdown render spoken TTS lines cleanly
        item = {
            "id": 950,
            "deck": "Main Active",
            "status": "approved",
            "statusCode": 2,
            "ttsMode": "tts_both",
            "markedForReview": True,
            "markedForReviewAt": 1700000000000,
            "decidedAt": 0,
            "reviewModel": "test",
            "questionAudio": "",
            "answerAudio": "",
            "originalTranscriptQ": "In Kotlin, what operator asserts non-null?",
            "originalTranscriptA": "Exclamation point, exclamation point.",
            "finalQ": "In Kotlin, what operator asserts non-null?",
            "finalA": "!!",
            "questionTtsText": "",
            "answerTtsText": "Exclamation point, exclamation point.",
            "dubiousReason": "",
            "feedback": "",
            "signalKinds": ["marked"],
        }
        empty_state = {
            "runs": [],
            "feedbackById": {},
            "diagnosesById": {},
            "proposedSplits": [],
            "retireCandidates": {},
            "flaggedLeeches": {},
            "ruleProposals": [],
        }
        action_md = mp_review.render_action_markdown(empty_state, [item])
        cum_md = mp_review.render_cumulative_markdown(empty_state, [item])
        self.assertIn("**SPOKEN A (TTS):** Exclamation point, exclamation point.", action_md)
        self.assertIn("**Spoken A (TTS):** Exclamation point, exclamation point.", cum_md)


if __name__ == "__main__":
    unittest.main()
