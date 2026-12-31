#!/usr/bin/env python3
import argparse
import concurrent.futures
import difflib
import glob
import hashlib
import json
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import time
from collections import Counter
from datetime import datetime

APP_PACKAGE = "com.jrochest.mp.debug"
DEVICE_DB_REL_PATH = "files/com.md.MemoryPrime/memory_droid.db"
# Anchor epoch from CategorySingleton.java (Sat, 04 Sep 2010 11:00:00 GMT)
REVIEW_START_EPOCH_MS = 1283598000000
PRIVATE_DATA_DIR = os.path.expanduser(os.environ.get("MP_DATA_DIR", "~/MemoryPrimePrivate"))
LOCAL_DB = os.path.join(PRIVATE_DATA_DIR, "device_data", "files", "com.md.MemoryPrime", "memory_droid.db")
AUDIO_ROOT = os.path.join(PRIVATE_DATA_DIR, "device_data", "files", "com.md.MemoryPrime", "AudioMemo")
MUSIC_DETECTOR_BIN = os.path.join(PRIVATE_DATA_DIR, "bin", "detect_music")
MUSIC_DETECTOR_SWIFT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "detect_music.swift")
REVIEWS_DIR = os.path.join(PRIVATE_DATA_DIR, "reviews")
REVIEWED_IDS_FILE = os.path.join(REVIEWS_DIR, "reviewed_ids.json")
FEEDBACK_STATE_FILE = os.path.join(REVIEWS_DIR, "feedback_state.json")
CUMULATIVE_STATE_FILE = os.path.join(REVIEWS_DIR, "cumulative_state.json")
CUMULATIVE_REPORT_FILE = os.path.join(REVIEWS_DIR, "cumulative_report.md")
ACTION_REPORT_FILE = os.path.join(REVIEWS_DIR, "action_report.md")
LATEST_DEVICE_DB = os.path.join(REVIEWS_DIR, "latest_device.db")
DEFAULT_PUSH_JSON = os.path.join(PRIVATE_DATA_DIR, "update_transcripts.json")

STATUS_LABELS = {
    0: "none",
    1: "pending",
    2: "approved",
    3: "dismissed",
}


def open_db_readonly(db_path: str | None = None) -> sqlite3.Connection:
    resolved = db_path or LOCAL_DB
    if not os.path.exists(resolved):
        raise FileNotFoundError(f"Database not found: {resolved}")
    conn = sqlite3.connect(f"file:{resolved}?mode=ro", uri=True)
    conn.row_factory = sqlite3.Row
    return conn


def get_table_columns(conn: sqlite3.Connection, table_name: str = "notes") -> set[str]:
    rows = conn.execute(f"PRAGMA table_info({table_name})").fetchall()
    return {r[1] for r in rows}


def load_reviewed_ids() -> dict[str, dict]:
    if not os.path.exists(REVIEWED_IDS_FILE):
        return {}
    with open(REVIEWED_IDS_FILE, "r") as f:
        data = json.load(f)
    if isinstance(data, list):
        return {str(x): {} for x in data}
    if isinstance(data, dict):
        return data
    return {}


def save_reviewed_ids(reviewed: dict[str, dict]):
    os.makedirs(REVIEWS_DIR, exist_ok=True)
    with open(REVIEWED_IDS_FILE, "w") as f:
        json.dump(reviewed, f, indent=2, sort_keys=True)


def load_transcripts_override(path: str | None) -> dict[int, dict]:
    if not path:
        return {}
    expanded = os.path.expanduser(path)
    if not os.path.exists(expanded):
        raise FileNotFoundError(f"Transcripts JSON not found: {expanded}")
    with open(expanded, "r") as f:
        items = json.load(f)
    by_id: dict[int, dict] = {}
    for item in items:
        if isinstance(item, dict) and "id" in item:
            by_id[int(item["id"])] = item
    return by_id


def parse_audio_timestamp_ms(filename: str | None) -> int | None:
    if not filename:
        return None
    clean = filename.strip()
    if clean.endswith(".m4a"):
        clean = clean[:-4]
    if not clean or clean.startswith("-"):
        return None
    try:
        val = int(clean)
    except ValueError:
        return None
    # Plausible epoch-ms range (2001 .. 2096)
    if 1_000_000_000_000 <= val <= 4_000_000_000_000:
        return val
    return None


def build_session_context(
    conn: sqlite3.Connection,
    target_specs: list[tuple[int, str, int | None]],
    transcripts_override: dict[int, dict] | None = None,
    window_ids: int = 5,
    window_minutes: int = 45,
    max_neighbors: int = 8,
) -> dict[int, list[dict]]:
    """
    For each (note_id, category_str, audio_ts_ms), finds neighboring notes in the same deck
    recorded within +-window_minutes (same study session) OR within +-window_ids (adjacent IDs).
    Returns {note_id: [{id, relation, q, a}, ...]}.
    """
    if not target_specs:
        return {}

    overrides = transcripts_override or {}
    cols = get_table_columns(conn, "notes")
    has_ai_cols = "ai_suggestion_status" in cols and "ai_suggested_question" in cols

    cats = sorted({cat for _, cat, _ in target_specs})
    min_id = min(nid for nid, _, _ in target_specs) - window_ids
    max_id = max(nid for nid, _, _ in target_specs) + window_ids

    select_cols = ["_id", "category", "question", "answer", "question_transcript", "answer_transcript"]
    if has_ai_cols:
        select_cols.extend(["ai_suggestion_status", "ai_suggested_question", "ai_suggested_answer"])

    placeholders = ",".join("?" for _ in cats)
    # Fetch candidate neighbors in the same decks: either within a generous ID range around targets
    # (which covers both adjacent IDs and same-session recordings).
    id_pad = max(window_ids, 60)
    rows = conn.execute(
        f"SELECT {', '.join(select_cols)} FROM notes "
        f"WHERE category IN ({placeholders}) AND _id BETWEEN ? AND ? ORDER BY _id ASC",
        [*cats, min_id - id_pad, max_id + id_pad],
    ).fetchall()

    by_cat: dict[str, list[dict]] = {}
    for r in rows:
        nid = int(r["_id"])
        cat_str = str(r["category"] or "")
        ov = overrides.get(nid, {})
        use_ai = has_ai_cols and int(r["ai_suggestion_status"] or 0) == 2
        q_txt = (
            (ov.get("questionTranscript") or "").strip()
            or ((r["ai_suggested_question"] or "").strip() if use_ai else "")
            or (r["question_transcript"] or "").strip()
        )
        a_txt = (
            (ov.get("answerTranscript") or "").strip()
            or ((r["ai_suggested_answer"] or "").strip() if use_ai else "")
            or (r["answer_transcript"] or "").strip()
        )
        if not q_txt and not a_txt:
            continue
        ts_ms = parse_audio_timestamp_ms(r["question"]) or parse_audio_timestamp_ms(r["answer"])
        by_cat.setdefault(cat_str, []).append(
            {
                "id": nid,
                "ts": ts_ms,
                "q": q_txt[:160],
                "a": a_txt[:120],
            }
        )

    window_ms = window_minutes * 60 * 1000
    result: dict[int, list[dict]] = {}
    for target_id, cat_str, target_ts in target_specs:
        scored: list[tuple[int, int, dict]] = []
        for cand in by_cat.get(cat_str, []):
            cid = cand["id"]
            if cid == target_id:
                continue
            id_diff = cid - target_id
            same_session = False
            ts_diff_min = None
            if target_ts and cand["ts"]:
                diff_ms = cand["ts"] - target_ts
                if abs(diff_ms) <= window_ms:
                    same_session = True
                    ts_diff_min = int(round(diff_ms / 60_000.0))

            if not same_session and abs(id_diff) > window_ids:
                continue

            if same_session:
                sign = "+" if (ts_diff_min or 0) >= 0 else ""
                relation = f"same_session ({sign}{ts_diff_min}m)"
                priority = 0
                distance = abs(cand["ts"] - target_ts) if (target_ts and cand["ts"]) else abs(id_diff) * 60_000
            else:
                sign = "+" if id_diff > 0 else ""
                relation = f"adjacent_id ({sign}{id_diff})"
                priority = 1
                distance = abs(id_diff)

            scored.append(
                (
                    priority,
                    distance,
                    {
                        "id": cid,
                        "relation": relation,
                        "q": cand["q"],
                        "a": cand["a"],
                    },
                )
            )
        scored.sort(key=lambda x: (x[0], x[1], x[2]["id"]))
        chosen = [x[2] for x in scored[:max_neighbors]]
        chosen.sort(key=lambda x: x["id"])
        result[target_id] = chosen

    return result


def current_days_since_start() -> int:
    return int(((int(time.time() * 1000) - REVIEW_START_EPOCH_MS) // 1000) // 86400)


def normalize_note_locale(raw) -> tuple[str, bool]:
    """
    Normalizes a single-part BCP-47 locale tag matching NoteLocale.normalize() on Android.
    Returns (normalized_tag, is_valid). Blank/default/en/en-US normalize to ("", True).
    Mixed or malformed values (e.g. "en, es") return ("", False).
    """
    if raw is None:
        return "", True
    if not isinstance(raw, str):
        return "", False
    trimmed = raw.strip()
    if not trimmed:
        return "", True
    if any(ch.isspace() or ch in ",;/|" for ch in trimmed):
        return "", False

    aliases = {
        "default": "",
        "english": "",
        "spanish": "es",
        "espanol": "es",
        "español": "es",
        "japanese": "ja",
        "french": "fr",
        "german": "de",
        "italian": "it",
        "portuguese": "pt",
        "chinese": "zh",
        "mandarin": "zh",
        "korean": "ko",
        "russian": "ru",
        "arabic": "ar",
        "hindi": "hi",
        "latin": "la",
    }
    lower = trimmed.lower()
    if lower in aliases:
        return aliases[lower], True

    parts = [p for p in trimmed.replace("_", "-").split("-") if p]
    if not parts or len(parts) > 3:
        return "", False

    lang = parts[0].lower()
    if not re.match(r"^[a-z]{2,3}$", lang) or lang == "und":
        return "", False

    script = None
    region = None
    for token in parts[1:]:
        if script is None and region is None and re.match(r"^[a-zA-Z]{4}$", token):
            script = token.capitalize()
        elif region is None and re.match(r"^([a-zA-Z]{2}|[0-9]{3})$", token):
            region = token.upper()
        else:
            return "", False

    if lang == "en" and script is None and region in (None, "US"):
        return "", True

    out = [lang]
    if script:
        out.append(script)
    if region:
        out.append(region)
    return "-".join(out), True


RAW_TTS_OPERATOR_RE = re.compile(
    r"(!!|\?\?|\?:|::|=>|->|\|\||&&|\s\|\s|[⌘⌥⇧⌃])"
)


def normalize_tts_text_override(visual_text: str | None, raw_tts_text) -> tuple[str, bool]:
    """
    Normalizes an optional spoken TTS override (`questionTtsText` / `answerTtsText`)
    matching NoteTtsText.normalizeOverride() on Android.
    Returns (normalized_text, is_valid). Blank or identical-to-visual values normalize to ("", True).
    """
    if raw_tts_text is None:
        return "", True
    if not isinstance(raw_tts_text, str):
        return "", False
    spoken = raw_tts_text.strip()
    if not spoken:
        return "", True
    visual = (visual_text or "").strip()
    if visual and spoken == visual:
        return "", True
    return spoken, True


def cmd_export(args):
    conn = open_db_readonly()
    cols = get_table_columns(conn, "notes")
    has_ai_reviewed_at = "ai_reviewed_at" in cols
    has_tts_cols = "use_tts_for_question" in cols and "ai_suggestion_status" in cols
    has_locale_cols = "question_locale" in cols and "answer_locale" in cols
    has_tts_text_cols = "question_tts_text" in cols and "answer_tts_text" in cols
    has_audio_updated_cols = "question_audio_updated_at" in cols and "answer_audio_updated_at" in cols

    deck_rows = conn.execute("SELECT _id, name FROM decks").fetchall()
    deck_map = {str(r["_id"]): (r["name"] or f"Deck #{r['_id']}") for r in deck_rows}

    reviewed_ids = {} if args.include_reviewed else load_reviewed_ids()
    transcripts_override = load_transcripts_override(args.transcripts_json)

    select_cols = [
        "_id",
        "category",
        "grade",
        "lapses",
        "last_rep",
        "next_rep",
        "priority",
        "question",
        "answer",
        "question_transcript",
        "answer_transcript",
        "question_transcript_model",
        "answer_transcript_model",
    ]
    if has_ai_reviewed_at:
        select_cols.append("ai_reviewed_at")
    if has_tts_cols:
        select_cols.extend(["ai_suggestion_status", "use_tts_for_question", "use_tts_for_answer"])
    if has_locale_cols:
        select_cols.extend(["question_locale", "answer_locale"])
    if has_tts_text_cols:
        select_cols.extend(["question_tts_text", "answer_tts_text"])
    if has_audio_updated_cols:
        select_cols.extend(["question_audio_updated_at", "answer_audio_updated_at"])

    deck_filter = (args.deck or "").strip().lower()

    if args.order == "queue":
        days = current_days_since_start()
        active_deck_ids = []
        for r in deck_rows:
            d_id = str(r["_id"])
            d_name = r["name"] or f"Deck #{d_id}"
            if deck_filter:
                if deck_filter == d_id.lower() or deck_filter in d_name.lower():
                    active_deck_ids.append(int(r["_id"]))
            elif "inactive" not in d_name.lower():
                active_deck_ids.append(int(r["_id"]))

        # Prioritize decks the user actually practices (reps in last 180d), falling back to deck ID order.
        recent_reps_by_deck: dict[int, int] = {}
        try:
            tables = {r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()}
            if "reps" in tables:
                rep_cols = [r[1] for r in conn.execute("PRAGMA table_info(reps)").fetchall()]
                ts_col = next((c for c in rep_cols if "time" in c.lower()), None)
                if ts_col:
                    max_ts = conn.execute(f"SELECT MAX({ts_col}) FROM reps").fetchone()[0] or 0
                    cutoff_ms = int(max_ts) - 180 * 86400 * 1000
                    for d_cat, cnt in conn.execute(
                        f"""
                        SELECT CAST(n.category AS INTEGER), COUNT(*)
                        FROM reps r
                        JOIN notes n ON n._id = r.note_id
                        WHERE r.{ts_col} >= ?
                        GROUP BY CAST(n.category AS INTEGER)
                        """,
                        (cutoff_ms,),
                    ).fetchall():
                        if d_cat is not None:
                            recent_reps_by_deck[int(d_cat)] = int(cnt)
        except Exception:
            pass
        active_deck_ids.sort(key=lambda did: (-recent_reps_by_deck.get(did, 0), did))

        ordered_rows = []
        for d_id in active_deck_ids:
            overdue = conn.execute(
                f"SELECT {', '.join(select_cols)} FROM notes "
                "WHERE CAST(grade AS INTEGER) >= 2 AND category = ? AND ? > next_rep ORDER BY _id ASC",
                (d_id, days),
            ).fetchall()
            acq = conn.execute(
                f"SELECT {', '.join(select_cols)} FROM notes "
                "WHERE CAST(grade AS INTEGER) < 2 AND category = ? ORDER BY _id ASC",
                (d_id,),
            ).fetchall()
            deck_due_now = list(overdue) + list(acq)
            deck_due_now.sort(
                key=lambda n: (
                    (int(n["next_rep"] or 0) - int(n["last_rep"] or 0)) * 10000
                    - (int(n["priority"]) if n["priority"] is not None else 100)
                )
            )
            upcoming = conn.execute(
                f"SELECT {', '.join(select_cols)} FROM notes "
                "WHERE CAST(grade AS INTEGER) >= 2 AND category = ? AND next_rep >= ? "
                "ORDER BY next_rep ASC, (next_rep - last_rep) ASC, _id ASC",
                (d_id, days),
            ).fetchall()
            ordered_rows.extend(deck_due_now)
            ordered_rows.extend(upcoming)
    else:
        where_clauses = []
        params: list = []

        if args.max_id is not None:
            where_clauses.append("_id <= ?")
            params.append(args.max_id)
        if args.min_id is not None:
            where_clauses.append("_id >= ?")
            params.append(args.min_id)
        if not args.include_reviewed and has_ai_reviewed_at:
            if has_audio_updated_cols:
                where_clauses.append(
                    "(ai_reviewed_at IS NULL OR ai_reviewed_at = 0"
                    " OR COALESCE(question_audio_updated_at, 0) > COALESCE(ai_reviewed_at, 0)"
                    " OR COALESCE(answer_audio_updated_at, 0) > COALESCE(ai_reviewed_at, 0))"
                )
            else:
                where_clauses.append("(ai_reviewed_at IS NULL OR ai_reviewed_at = 0)")

        where_sql = ("WHERE " + " AND ".join(where_clauses)) if where_clauses else ""
        sql = f"SELECT {', '.join(select_cols)} FROM notes {where_sql} ORDER BY _id DESC"
        ordered_rows = conn.execute(sql, params).fetchall()

    exported_notes = []
    target_specs: list[tuple[int, str, int | None]] = []

    for row in ordered_rows:
        n_id = int(row["_id"])
        if args.max_id is not None and n_id > args.max_id:
            continue
        if args.min_id is not None and n_id < args.min_id:
            continue
        if not args.include_reviewed:
            ai_rev = int(row["ai_reviewed_at"] or 0) if has_ai_reviewed_at else 0
            local_rev = int((reviewed_ids.get(str(n_id)) or {}).get("reviewedAt") or 0)
            effective_rev = max(ai_rev, local_rev)
            q_upd = int(row["question_audio_updated_at"] or 0) if has_audio_updated_cols else 0
            a_upd = int(row["answer_audio_updated_at"] or 0) if has_audio_updated_cols else 0
            has_fresh_rerecording = (q_upd > 0 and q_upd > effective_rev) or (a_upd > 0 and a_upd > effective_rev)
            if not has_fresh_rerecording:
                if args.order == "queue":
                    already_approved = has_tts_cols and int(row["ai_suggestion_status"] or 0) == 2
                    if already_approved or str(n_id) in reviewed_ids:
                        continue
                else:
                    if str(n_id) in reviewed_ids:
                        continue

        cat_str = str(row["category"] or "")
        deck_name = deck_map.get(cat_str, f"Deck #{cat_str}")
        if deck_filter and args.order != "queue":
            if deck_filter != cat_str.lower() and deck_filter not in deck_name.lower():
                continue

        override = transcripts_override.get(n_id, {})
        q_trans = override.get("questionTranscript") or row["question_transcript"] or ""
        a_trans = override.get("answerTranscript") or row["answer_transcript"] or ""
        q_model = override.get("questionTranscriptModel") or row["question_transcript_model"] or ""
        a_model = override.get("answerTranscriptModel") or row["answer_transcript_model"] or ""

        if not args.allow_untranscribed and not q_trans.strip() and not a_trans.strip():
            continue

        rec_ts = parse_audio_timestamp_ms(row["question"]) or parse_audio_timestamp_ms(row["answer"])
        target_specs.append((n_id, cat_str, rec_ts))
        note_entry = {
            "id": n_id,
            "deck": deck_name,
            "recordedAt": fmt_epoch_ms(rec_ts or 0) if rec_ts else None,
            "questionTranscript": q_trans.strip(),
            "answerTranscript": a_trans.strip(),
            "questionTranscriptModel": q_model,
            "answerTranscriptModel": a_model,
            "grade": int(row["grade"]) if str(row["grade"] or "").isdigit() else 0,
            "lapses": int(row["lapses"] or 0),
            "intervalDays": int(row["next_rep"] or 0) - int(row["last_rep"] or 0),
            "hasQuestionAudio": bool((row["question"] or "").strip()),
            "hasAnswerAudio": bool((row["answer"] or "").strip()),
        }
        if has_locale_cols:
            q_loc, _ = normalize_note_locale(row["question_locale"])
            a_loc, _ = normalize_note_locale(row["answer_locale"])
            if q_loc:
                note_entry["questionLocale"] = q_loc
            if a_loc:
                note_entry["answerLocale"] = a_loc
        if has_tts_text_cols:
            q_tts, _ = normalize_tts_text_override(q_trans, row["question_tts_text"])
            a_tts, _ = normalize_tts_text_override(a_trans, row["answer_tts_text"])
            if q_tts:
                note_entry["questionTtsText"] = q_tts
            if a_tts:
                note_entry["answerTtsText"] = a_tts
        exported_notes.append(note_entry)
        if len(exported_notes) >= args.limit:
            break

    session_ctx_map = build_session_context(
        conn,
        target_specs,
        transcripts_override=transcripts_override,
    )
    for note_obj in exported_notes:
        ctx = session_ctx_map.get(note_obj["id"], [])
        if ctx:
            note_obj["sessionContext"] = ctx

    conn.close()

    batch_id = args.batch_id or datetime.now().strftime("batch_%Y%m%d_%H%M%S")
    batch_dir = os.path.join(REVIEWS_DIR, batch_id)
    os.makedirs(batch_dir, exist_ok=True)

    if not batch_id.endswith("_ids"):
        flagged_music = annotate_notes_with_music_detection(exported_notes)
        if flagged_music:
            print(f"SoundAnalysis flagged {flagged_music} clip(s) with music/singing metadata.")

    chunk_size = max(1, args.chunk_size)
    chunk_files = []
    for idx in range(0, len(exported_notes), chunk_size):
        chunk_num = (idx // chunk_size) + 1
        chunk_name = f"chunk_{chunk_num:03d}.json"
        chunk_path = os.path.join(batch_dir, chunk_name)
        with open(chunk_path, "w") as f:
            json.dump(exported_notes[idx : idx + chunk_size], f, indent=2)
        chunk_files.append(chunk_name)

    manifest = {
        "batchId": batch_id,
        "createdAt": int(time.time() * 1000),
        "totalExported": len(exported_notes),
        "chunkSize": chunk_size,
        "chunks": chunk_files,
        "transcriptsJson": os.path.expanduser(args.transcripts_json) if args.transcripts_json else None,
    }
    with open(os.path.join(batch_dir, "manifest.json"), "w") as f:
        json.dump(manifest, f, indent=2)

    print(f"Exported {len(exported_notes)} notes into {batch_dir}")
    print(f"Chunks ({len(chunk_files)}): {', '.join(chunk_files)}")


def cmd_merge(args):
    batch_dir = os.path.join(REVIEWS_DIR, args.batch_id)
    if not os.path.isdir(batch_dir):
        raise FileNotFoundError(f"Batch directory not found: {batch_dir}")

    originals_by_id: dict[int, dict] = {}
    for chunk_path in sorted(glob.glob(os.path.join(batch_dir, "chunk_*.json"))):
        with open(chunk_path, "r") as f:
            for item in json.load(f):
                originals_by_id[int(item["id"])] = item

    reviewed_files = sorted(glob.glob(os.path.join(batch_dir, "reviewed_chunk_*.json")))
    if not reviewed_files:
        raise FileNotFoundError(f"No reviewed_chunk_*.json files found in {batch_dir}")

    transcripts_override: dict[int, dict] = {}
    if args.include_transcripts:
        transcripts_override = load_transcripts_override(args.include_transcripts)
    else:
        manifest_path = os.path.join(batch_dir, "manifest.json")
        if os.path.exists(manifest_path):
            with open(manifest_path, "r") as f:
                manifest = json.load(f)
            if manifest.get("transcriptsJson") and os.path.exists(manifest["transcriptsJson"]):
                transcripts_override = load_transcripts_override(manifest["transcriptsJson"])

    now_ms = int(time.time() * 1000)
    required_keys = {"id", "isDubious", "dubiousReason", "suggestedQuestion", "suggestedAnswer"}

    merged_payload = []
    flagged_leeches = []
    reviewed_ids = load_reviewed_ids()
    applied_count = 0
    pending_count = 0
    clean_count = 0
    auto_music_protected = 0
    locale_tagged_count = 0
    dual_tts_count = 0

    for rf in reviewed_files:
        with open(rf, "r") as f:
            items = json.load(f)
        if not isinstance(items, list):
            raise ValueError(f"Expected JSON array in {rf}")
        for idx, item in enumerate(items):
            if not isinstance(item, dict) or not required_keys.issubset(item.keys()):
                missing = required_keys - set(item.keys()) if isinstance(item, dict) else required_keys
                raise ValueError(f"Invalid review entry #{idx} in {rf}; missing {sorted(missing)}")

            n_id = int(item["id"])
            orig = originals_by_id.get(n_id, {})
            orig_q = (orig.get("questionTranscript") or "").strip()
            orig_a = (orig.get("answerTranscript") or "").strip()

            is_dubious = bool(item["isDubious"])
            reason = str(item["dubiousReason"] or "").strip()
            suggested_q = str(item["suggestedQuestion"] or "").strip() or orig_q
            suggested_a = str(item["suggestedAnswer"] or "").strip() or orig_a
            norm_q_tts, _ = normalize_tts_text_override(suggested_q, item.get("questionTtsText"))
            norm_a_tts, _ = normalize_tts_text_override(suggested_a, item.get("answerTtsText"))

            has_meaningful_rewrite = (
                (bool(suggested_q) and suggested_q != orig_q)
                or (bool(suggested_a) and suggested_a != orig_a)
                or bool(norm_q_tts)
                or bool(norm_a_tts)
            )
            should_flag = is_dubious or has_meaningful_rewrite

            if "aiSuggestionStatus" in item:
                status = int(item["aiSuggestionStatus"])
            elif should_flag or args.tts_all:
                status = 1 if args.stage_pending else 2
            else:
                status = 0

            if status == 2:
                applied_count += 1
            elif status == 1:
                pending_count += 1
            else:
                clean_count += 1

            default_tts_q = (status == 2) and bool(suggested_q)
            default_tts_a = (status == 2) and bool(suggested_a)
            use_tts_q = bool(item["useTtsForQuestion"]) if "useTtsForQuestion" in item else default_tts_q
            use_tts_a = bool(item["useTtsForAnswer"]) if "useTtsForAnswer" in item else default_tts_a

            # Hard safety net: never silently overwrite high-confidence music clips with TTS
            # unless the reviewer explicitly set notMusicConfirmed=true after audio verification.
            if (
                orig.get("questionMusicConfidence") == "high"
                and use_tts_q
                and not item.get("notMusicConfirmed")
            ):
                use_tts_q = False
                auto_music_protected += 1
                print(
                    f"Warning: auto-preserved original Question audio for high-confidence music clip #{n_id}",
                    file=sys.stderr,
                )
            if (
                orig.get("answerMusicConfidence") == "high"
                and use_tts_a
                and not item.get("notMusicConfirmed")
            ):
                use_tts_a = False
                auto_music_protected += 1
                print(
                    f"Warning: auto-preserved original Answer audio for high-confidence music clip #{n_id}",
                    file=sys.stderr,
                )

            entry = {
                "id": n_id,
                "aiIsDubious": should_flag,
                "aiDubiousReason": reason,
                "aiSuggestedQuestion": suggested_q,
                "aiSuggestedAnswer": suggested_a,
                "aiSuggestionStatus": status,
                "useTtsForQuestion": use_tts_q,
                "useTtsForAnswer": use_tts_a,
                "aiReviewedAt": now_ms,
                "aiReviewModel": args.model,
            }
            if args.clear_marked or item.get("clearMarkedForReview"):
                entry["clearMarkedForReview"] = True
            if getattr(args, "force_update", False) or item.get("forceUpdate"):
                entry["forceUpdate"] = True
            has_q_loc = "questionLocale" in item
            has_a_loc = "answerLocale" in item
            if has_q_loc:
                norm_q_loc, _ = normalize_note_locale(item.get("questionLocale"))
                entry["questionLocale"] = norm_q_loc
            if has_a_loc:
                norm_a_loc, _ = normalize_note_locale(item.get("answerLocale"))
                entry["answerLocale"] = norm_a_loc
            if entry.get("questionLocale") or entry.get("answerLocale"):
                locale_tagged_count += 1
            if "questionTtsText" in item:
                entry["questionTtsText"] = norm_q_tts
            if "answerTtsText" in item:
                entry["answerTtsText"] = norm_a_tts
            if norm_q_tts or norm_a_tts:
                dual_tts_count += 1

            t_over = transcripts_override.get(n_id)
            if t_over:
                for key in (
                    "questionTranscript",
                    "questionTranscriptConfidence",
                    "questionTranscriptModel",
                    "questionTranscriptGeneratedAt",
                    "answerTranscript",
                    "answerTranscriptConfidence",
                    "answerTranscriptModel",
                    "answerTranscriptGeneratedAt",
                ):
                    if key in t_over:
                        entry[key] = t_over[key]

            merged_payload.append(entry)
            if item.get("flagLeech"):
                flagged_leeches.append(
                    {
                        "id": n_id,
                        "deck": orig.get("deck") or "",
                        "lapses": int(orig.get("lapses") or 0),
                        "question": suggested_q or orig_q,
                        "answer": suggested_a or orig_a,
                        "reason": str(item.get("leechReason") or reason or "Chronic lapses (for your review)").strip(),
                        "batchId": args.batch_id,
                    }
                )
            reviewed_ids[str(n_id)] = {
                "reviewedAt": now_ms,
                "model": args.model,
                "status": status,
                "batchId": args.batch_id,
            }

    batch_payload_path = os.path.join(batch_dir, "push_payload.json")
    with open(batch_payload_path, "w") as f:
        json.dump(merged_payload, f, indent=2)

    save_reviewed_ids(reviewed_ids)

    written_paths = [batch_payload_path]
    if flagged_leeches:
        leeches_path = os.path.join(batch_dir, "flagged_leeches.json")
        with open(leeches_path, "w") as f:
            json.dump(flagged_leeches, f, indent=2)
        written_paths.append(leeches_path)
    if args.output:
        out_path = os.path.expanduser(args.output)
        os.makedirs(os.path.dirname(out_path) or ".", exist_ok=True)
        with open(out_path, "w") as f:
            json.dump(merged_payload, f, indent=2)
        written_paths.append(out_path)
    elif not args.no_default_output:
        os.makedirs(PRIVATE_DATA_DIR, exist_ok=True)
        with open(DEFAULT_PUSH_JSON, "w") as f:
            json.dump(merged_payload, f, indent=2)
        written_paths.append(DEFAULT_PUSH_JSON)

    extra_music = f", auto_music_protected={auto_music_protected}" if auto_music_protected else ""
    extra_locale = f", locale_tagged={locale_tagged_count}" if locale_tagged_count else ""
    extra_dual_tts = f", dual_tts_text={dual_tts_count}" if dual_tts_count else ""
    print(
        f"Merged {len(merged_payload)} reviewed notes "
        f"(auto_applied_tts={applied_count}, pending={pending_count}, clean={clean_count}, "
        f"flagged_leeches={len(flagged_leeches)}"
        f"{extra_music}{extra_locale}{extra_dual_tts}, model={args.model})."
    )
    for p in written_paths:
        print(f"Wrote: {p}")


def cmd_status(_args):
    conn = open_db_readonly()
    cols = get_table_columns(conn, "notes")
    total_notes = conn.execute("SELECT COUNT(*) FROM notes").fetchone()[0]
    with_q = conn.execute(
        "SELECT COUNT(*) FROM notes WHERE question_transcript IS NOT NULL AND question_transcript != ''"
    ).fetchone()[0]
    with_a = conn.execute(
        "SELECT COUNT(*) FROM notes WHERE answer_transcript IS NOT NULL AND answer_transcript != ''"
    ).fetchone()[0]
    missing_either = conn.execute(
        """
        SELECT COUNT(*) FROM notes
        WHERE (question IS NOT NULL AND question != '' AND (question_transcript IS NULL OR question_transcript = ''))
           OR (answer IS NOT NULL AND answer != '' AND (answer_transcript IS NULL OR answer_transcript = ''))
        """
    ).fetchone()[0]
    models = conn.execute(
        "SELECT question_transcript_model, COUNT(*) FROM notes GROUP BY question_transcript_model"
    ).fetchall()

    print(f"Local DB: {LOCAL_DB}")
    print(f"Total notes: {total_notes} (Q transcripts: {with_q}, A transcripts: {with_a}, missing Q/A: {missing_either})")
    print("Transcript models:", [(r[0], r[1]) for r in models])

    if "ai_suggestion_status" in cols:
        status_rows = conn.execute(
            "SELECT ai_suggestion_status, COUNT(*) FROM notes GROUP BY ai_suggestion_status"
        ).fetchall()
        reviewed_db = conn.execute("SELECT COUNT(*) FROM notes WHERE ai_reviewed_at > 0").fetchone()[0]
        print(f"DB AI reviewed count: {reviewed_db}, statuses: {[(r[0], r[1]) for r in status_rows]}")
        if "ai_feedback" in cols:
            fb_count = conn.execute(
                "SELECT COUNT(*) FROM notes WHERE ai_feedback IS NOT NULL AND TRIM(ai_feedback) != ''"
            ).fetchone()[0]
            print(f"DB notes with written feedback: {fb_count}")
        if "marked_for_review_at" in cols:
            marked_count = conn.execute(
                "SELECT COUNT(*) FROM notes WHERE marked_for_review_at > 0"
            ).fetchone()[0]
            print(f"DB notes marked for review: {marked_count}")
    else:
        print("DB schema is v31 (AI columns will be created on phone after app upgrade).")

    conn.close()

    reviewed_ids = load_reviewed_ids()
    print(f"Local Antigravity reviewed_ids.json count: {len(reviewed_ids)}")
    fb_state = load_feedback_state()
    if fb_state.get("seen"):
        print(f"Harvested user decisions tracked in feedback_state.json: {len(fb_state['seen'])}")
    if os.path.isdir(REVIEWS_DIR):
        batches = sorted(
            d for d in os.listdir(REVIEWS_DIR) if os.path.isdir(os.path.join(REVIEWS_DIR, d))
        )
        print(f"Batches in {REVIEWS_DIR}: {batches}")


def list_adb_devices(physical_only: bool = False) -> list[tuple[str, str]]:
    proc = subprocess.run(
        ["adb", "devices", "-l"],
        capture_output=True,
        text=True,
        check=True,
    )
    devices = []
    for line in proc.stdout.splitlines()[1:]:
        line = line.strip()
        if not line:
            continue
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            if physical_only and parts[0].startswith("emulator-"):
                continue
            devices.append((parts[0], line))
    return devices


AUTHORITATIVE_DEVICE_PATH = os.path.join(PRIVATE_DATA_DIR, "authoritative_device.json")


def load_authoritative_serial() -> str | None:
    """Single phone allowed as the source of private note data ($MP_AUTHORITATIVE_SERIAL or private JSON)."""
    env = os.environ.get("MP_AUTHORITATIVE_SERIAL", "").strip()
    if env:
        return env
    try:
        with open(AUTHORITATIVE_DEVICE_PATH, "r", encoding="utf-8") as f:
            return (json.load(f).get("serial") or "").strip() or None
    except FileNotFoundError:
        return None


def pull_db_only(adb_serial: str | None, dest_path: str, physical_only: bool = False) -> str:
    authoritative = load_authoritative_serial()
    serial = adb_serial
    if serial and authoritative and serial != authoritative:
        raise RuntimeError(
            f"NON_AUTHORITATIVE_DEVICE: refusing to pull private note data from {serial}; "
            f"only the authoritative phone configured in {AUTHORITATIVE_DEVICE_PATH} may be a source."
        )
    if not serial:
        devices = list_adb_devices(physical_only=physical_only)
        if authoritative:
            if authoritative not in {s for s, _ in devices}:
                raise RuntimeError(
                    f"DEVICE_NOT_CONNECTED: authoritative phone {authoritative} is not connected "
                    f"(other devices are ignored). Connect it or pass --db <path>."
                )
            serial = authoritative
        else:
            if not devices:
                raise RuntimeError("No connected ADB devices found. Connect your phone or pass --db <path>.")
            if len(devices) > 1:
                listing = "\n  ".join(desc for _, desc in devices)
                raise RuntimeError(
                    f"Multiple ADB devices connected; pass --adb-serial <serial>:\n  {listing}"
                )
            serial = devices[0][0]

    os.makedirs(os.path.dirname(dest_path) or ".", exist_ok=True)
    tmp_path = dest_path + ".tmp"
    cmd = ["adb", "-s", serial, "exec-out", "run-as", APP_PACKAGE, "cat", DEVICE_DB_REL_PATH]
    with open(tmp_path, "wb") as out_f:
        proc = subprocess.run(cmd, stdout=out_f, stderr=subprocess.PIPE)
    if proc.returncode != 0:
        err = proc.stderr.decode("utf-8", errors="replace").strip()
        if os.path.exists(tmp_path):
            os.remove(tmp_path)
        raise RuntimeError(f"Failed to pull DB from {serial}: {err or f'exit {proc.returncode}'}")

    if not os.path.exists(tmp_path) or os.path.getsize(tmp_path) == 0:
        if os.path.exists(tmp_path):
            os.remove(tmp_path)
        raise RuntimeError(f"Pulled empty database from {serial}")

    try:
        check_conn = sqlite3.connect(f"file:{tmp_path}?mode=ro", uri=True)
        integrity = check_conn.execute("PRAGMA integrity_check").fetchone()[0]
        check_conn.close()
        if integrity != "ok":
            raise RuntimeError(f"SQLite integrity check failed: {integrity}")
    except Exception:
        if os.path.exists(tmp_path):
            os.remove(tmp_path)
        raise

    os.replace(tmp_path, dest_path)
    return serial


def load_feedback_state() -> dict:
    if not os.path.exists(FEEDBACK_STATE_FILE):
        return {"lastHarvestedAt": 0, "seen": {}}
    with open(FEEDBACK_STATE_FILE, "r") as f:
        data = json.load(f)
    if not isinstance(data, dict):
        return {"lastHarvestedAt": 0, "seen": {}}
    data.setdefault("lastHarvestedAt", 0)
    data.setdefault("seen", {})
    return data


def save_feedback_state(state: dict):
    os.makedirs(REVIEWS_DIR, exist_ok=True)
    with open(FEEDBACK_STATE_FILE, "w") as f:
        json.dump(state, f, indent=2, sort_keys=True)


def load_pushed_originals() -> dict[int, tuple[str, str]]:
    """
    Recover the AI's original suggested Q/A from local batch push payloads.
    Used as a fallback for notes approved before DB v33 added ai_original_suggested_* columns.
    """
    originals: dict[int, tuple[str, str]] = {}
    if not os.path.isdir(REVIEWS_DIR):
        return originals
    candidates = []
    candidates.extend(glob.glob(os.path.join(REVIEWS_DIR, "*", "push_payload.json")))
    candidates.extend(glob.glob(os.path.join(REVIEWS_DIR, "pixel_push_*.json")))
    candidates.extend(glob.glob(os.path.join(REVIEWS_DIR, "pixel_fix_*.json")))
    candidates.sort(key=lambda p: os.path.getmtime(p))

    for path in candidates:
        try:
            with open(path, "r") as f:
                data = json.load(f)
            if not isinstance(data, list):
                continue
            for item in data:
                if not isinstance(item, dict) or "id" not in item:
                    continue
                q = str(item.get("aiSuggestedQuestion") or "").strip()
                a = str(item.get("aiSuggestedAnswer") or "").strip()
                if q or a:
                    originals[int(item["id"])] = (q, a)
        except Exception:
            continue
    return originals


def decision_signature(
    status: int,
    tts_q: bool,
    tts_a: bool,
    decided_at: int,
    marked_at: int,
    feedback: str,
    final_q: str,
    final_a: str,
    ai_hint: str = "",
    feedback_audio: str = "",
    q_locale: str = "",
    a_locale: str = "",
    q_tts_text: str = "",
    a_tts_text: str = "",
) -> str:
    items = [status, tts_q, tts_a, decided_at, marked_at, feedback, final_q, final_a, ai_hint, feedback_audio, q_locale, a_locale]
    if q_tts_text or a_tts_text:
        items.extend([q_tts_text, a_tts_text])
    payload = json.dumps(
        items,
        separators=(",", ":"),
        ensure_ascii=True,
    )
    return hashlib.sha256(payload.encode("utf-8")).hexdigest()


def load_feedback_audio_cache() -> dict[str, str]:
    path = os.path.join(REVIEWS_DIR, "feedback_audio_transcripts.json")
    if not os.path.exists(path):
        return {}
    try:
        with open(path, "r") as f:
            data = json.load(f)
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def load_cumulative_state() -> dict:
    if not os.path.exists(CUMULATIVE_STATE_FILE):
        return {
            "createdAt": int(time.time() * 1000),
            "runs": [],
            "feedbackById": {},
            "diagnosesById": {},
            "proposedSplits": [],
            "retireCandidates": {},
            "flaggedLeeches": {},
            "ruleProposals": [],
        }
    with open(CUMULATIVE_STATE_FILE, "r") as f:
        data = json.load(f)
    data.setdefault("runs", [])
    data.setdefault("feedbackById", {})
    data.setdefault("diagnosesById", {})
    data.setdefault("proposedSplits", [])
    data.setdefault("retireCandidates", {})
    data.setdefault("flaggedLeeches", {})
    data.setdefault("ruleProposals", [])
    return data


def save_cumulative_state(state: dict):
    os.makedirs(REVIEWS_DIR, exist_ok=True)
    with open(CUMULATIVE_STATE_FILE, "w") as f:
        json.dump(state, f, indent=2, sort_keys=True)


def extract_decisions_from_db(db_path: str) -> tuple[int, list[dict]]:
    """
    Reads all marked-for-review notes plus user-edited/dismissed/feedback notes from SQLite.
    Returns (user_version, items).
    """
    conn = open_db_readonly(db_path)
    user_version = conn.execute("PRAGMA user_version").fetchone()[0]
    cols = get_table_columns(conn, "notes")
    if "ai_suggestion_status" not in cols:
        conn.close()
        return user_version, []

    has_feedback_cols = all(
        c in cols
        for c in (
            "ai_feedback",
            "ai_original_suggested_question",
            "ai_original_suggested_answer",
            "ai_decided_at",
        )
    )
    has_marked_col = "marked_for_review_at" in cols
    has_hint_col = "ai_hint" in cols
    has_fb_audio_col = "ai_feedback_audio" in cols
    has_fb_audio_trans_col = "ai_feedback_audio_transcript" in cols
    has_locale_cols = "question_locale" in cols and "answer_locale" in cols
    has_tts_text_cols = "question_tts_text" in cols and "answer_tts_text" in cols
    has_audio_updated_cols = "question_audio_updated_at" in cols and "answer_audio_updated_at" in cols
    fb_audio_cache = load_feedback_audio_cache()

    deck_rows = conn.execute("SELECT _id, name FROM decks").fetchall()
    deck_map = {str(r["_id"]): (r["name"] or f"Deck #{r['_id']}") for r in deck_rows}

    select_cols = [
        "_id",
        "category",
        "question",
        "answer",
        "question_transcript",
        "answer_transcript",
        "ai_dubious_reason",
        "ai_suggested_question",
        "ai_suggested_answer",
        "ai_suggestion_status",
        "use_tts_for_question",
        "use_tts_for_answer",
        "ai_reviewed_at",
        "ai_review_model",
    ]
    where_parts = ["ai_suggestion_status IN (2, 3)"]
    if has_feedback_cols:
        select_cols.extend(
            [
                "ai_feedback",
                "ai_original_suggested_question",
                "ai_original_suggested_answer",
                "ai_decided_at",
            ]
        )
        where_parts.append("(ai_feedback IS NOT NULL AND TRIM(ai_feedback) != '')")
        where_parts.append("ai_decided_at > 0")
    if has_marked_col:
        select_cols.append("marked_for_review_at")
        where_parts.append("marked_for_review_at > 0")
    if has_hint_col:
        select_cols.append("ai_hint")
    if has_fb_audio_col:
        select_cols.append("ai_feedback_audio")
        where_parts.append("(ai_feedback_audio IS NOT NULL AND TRIM(ai_feedback_audio) != '')")
    if has_fb_audio_trans_col:
        select_cols.append("ai_feedback_audio_transcript")
    if has_locale_cols:
        select_cols.extend(["question_locale", "answer_locale"])
    if has_tts_text_cols:
        select_cols.extend(["question_tts_text", "answer_tts_text"])
    if has_audio_updated_cols:
        select_cols.extend(["question_audio_updated_at", "answer_audio_updated_at"])

    order_terms = []
    if has_marked_col:
        order_terms.append("marked_for_review_at DESC")
    if has_feedback_cols:
        order_terms.append("ai_decided_at DESC")
    order_terms.append("_id DESC")

    sql = f"SELECT {', '.join(select_cols)} FROM notes WHERE {' OR '.join(where_parts)} ORDER BY {', '.join(order_terms)}"
    rows = conn.execute(sql).fetchall()

    pushed_originals = load_pushed_originals()
    items = []
    marked_specs: list[tuple[int, str, int | None]] = []

    for row in rows:
        n_id = int(row["_id"])
        status_code = int(row["ai_suggestion_status"] or 0)
        tts_q = bool(row["use_tts_for_question"])
        tts_a = bool(row["use_tts_for_answer"])
        decided_at = int(row["ai_decided_at"] or 0) if has_feedback_cols else 0
        marked_at = int(row["marked_for_review_at"] or 0) if has_marked_col else 0
        feedback = (row["ai_feedback"] or "").strip() if has_feedback_cols else ""
        ai_hint = (row["ai_hint"] or "").strip() if has_hint_col else ""
        feedback_audio = (row["ai_feedback_audio"] or "").strip() if has_fb_audio_col else ""
        feedback_audio_transcript = (
            (row["ai_feedback_audio_transcript"] or "").strip() if has_fb_audio_trans_col else ""
        ) or (fb_audio_cache.get(feedback_audio, "").strip() if feedback_audio else "")
        q_locale = normalize_note_locale(row["question_locale"])[0] if has_locale_cols else ""
        a_locale = normalize_note_locale(row["answer_locale"])[0] if has_locale_cols else ""
        final_q = (row["ai_suggested_question"] or "").strip()
        final_a = (row["ai_suggested_answer"] or "").strip()
        q_tts_text = (
            normalize_tts_text_override(final_q or (row["question_transcript"] or ""), row["question_tts_text"])[0]
            if has_tts_text_cols
            else ""
        )
        a_tts_text = (
            normalize_tts_text_override(final_a or (row["answer_transcript"] or ""), row["answer_tts_text"])[0]
            if has_tts_text_cols
            else ""
        )

        db_orig_q = (row["ai_original_suggested_question"] or "").strip() if has_feedback_cols else ""
        db_orig_a = (row["ai_original_suggested_answer"] or "").strip() if has_feedback_cols else ""
        if db_orig_q or db_orig_a:
            ai_orig_q, ai_orig_a = db_orig_q, db_orig_a
            orig_source = "db"
        elif n_id in pushed_originals:
            ai_orig_q, ai_orig_a = pushed_originals[n_id]
            orig_source = "batch_payload"
        else:
            ai_orig_q, ai_orig_a = "", ""
            orig_source = "unavailable"

        user_edited_q = bool(ai_orig_q) and ai_orig_q != final_q
        user_edited_a = bool(ai_orig_a) and ai_orig_a != final_a

        if tts_q and tts_a:
            tts_mode = "tts_both"
        elif tts_q:
            tts_mode = "tts_q"
        elif tts_a:
            tts_mode = "tts_a"
        else:
            tts_mode = "text_only"

        signals = []
        if marked_at > 0:
            signals.append("marked")
        if "[ambiguous]" in feedback.lower():
            signals.append("ambiguous")
        if feedback:
            signals.append("feedback")
        if feedback_audio:
            signals.append("voice_feedback")
        if user_edited_q:
            signals.append("edited_q")
        if user_edited_a:
            signals.append("edited_a")
        if status_code == 3:
            signals.append("dismissed")
        elif status_code == 2 and decided_at > 0 and not signals:
            signals.append("approved_as_is")
        elif status_code == 2 and decided_at == 0 and not signals:
            signals.append("auto_applied")

        cat_str = str(row["category"] or "")
        rec_ts = parse_audio_timestamp_ms(row["question"]) or parse_audio_timestamp_ms(row["answer"])
        if marked_at > 0:
            marked_specs.append((n_id, cat_str, rec_ts))
        items.append(
            {
                "id": n_id,
                "deck": deck_map.get(cat_str, f"Deck #{cat_str}"),
                "recordedAt": fmt_epoch_ms(rec_ts or 0) if rec_ts else None,
                "status": STATUS_LABELS.get(status_code, str(status_code)),
                "statusCode": status_code,
                "ttsMode": tts_mode,
                "markedForReview": marked_at > 0,
                "markedForReviewAt": marked_at,
                "decidedAt": decided_at,
                "reviewedAt": int(row["ai_reviewed_at"] or 0),
                "reviewModel": row["ai_review_model"] or "",
                "dubiousReason": (row["ai_dubious_reason"] or "").strip(),
                "questionAudio": (row["question"] or "").strip(),
                "answerAudio": (row["answer"] or "").strip(),
                "originalTranscriptQ": (row["question_transcript"] or "").strip(),
                "originalTranscriptA": (row["answer_transcript"] or "").strip(),
                "aiOriginalSuggestedQ": ai_orig_q,
                "aiOriginalSuggestedA": ai_orig_a,
                "originalSuggestionSource": orig_source,
                "finalQ": final_q,
                "finalA": final_a,
                "aiHint": ai_hint,
                "questionLocale": q_locale,
                "answerLocale": a_locale,
                "questionTtsText": q_tts_text,
                "answerTtsText": a_tts_text,
                "userEditedQ": user_edited_q,
                "userEditedA": user_edited_a,
                "feedback": feedback,
                "feedbackAudio": feedback_audio,
                "feedbackAudioTranscript": feedback_audio_transcript,
                "signalKinds": signals,
                "signature": decision_signature(
                    status_code,
                    tts_q,
                    tts_a,
                    decided_at,
                    marked_at,
                    feedback,
                    final_q,
                    final_a,
                    ai_hint,
                    feedback_audio,
                    q_locale,
                    a_locale,
                    q_tts_text,
                    a_tts_text,
                ),
            }
        )
    if marked_specs:
        ctx_map = build_session_context(conn, marked_specs)
        for item in items:
            ctx = ctx_map.get(item["id"], [])
            if ctx:
                item["sessionContext"] = ctx
    conn.close()
    return user_version, items


def cmd_pull_feedback(args):
    source_desc: str
    if args.db:
        db_path = os.path.expanduser(args.db)
        source_desc = f"file:{db_path}"
    else:
        serial = pull_db_only(args.adb_serial, LATEST_DEVICE_DB, physical_only=args.physical_only)
        db_path = LATEST_DEVICE_DB
        source_desc = f"adb:{serial}"
        if args.update_local_db:
            os.makedirs(os.path.dirname(LOCAL_DB) or ".", exist_ok=True)
            tmp_local = LOCAL_DB + ".tmp"
            shutil.copy2(LATEST_DEVICE_DB, tmp_local)
            os.replace(tmp_local, LOCAL_DB)
            print(f"Also refreshed local DB copy at {LOCAL_DB}")

    user_version, all_items = extract_decisions_from_db(db_path)
    if user_version < 32:
        print(f"Database (v{user_version}) has no AI suggestion columns yet; nothing to harvest.")
        return

    state = load_feedback_state()
    seen: dict = state.get("seen", {})

    now_ms = int(time.time() * 1000)
    items = []
    pending_state_updates: dict[str, dict] = {}

    for item in all_items:
        # Skip purely auto-applied notes that have no mark, edit, dismissal, or written feedback
        # unless --all was explicitly requested.
        if not args.all and item["signalKinds"] == ["auto_applied"]:
            continue

        n_id = item["id"]
        sig = item["signature"]
        prev = seen.get(str(n_id))
        if not args.all and isinstance(prev, dict) and prev.get("signature") == sig:
            continue

        clean_item = {k: v for k, v in item.items() if k != "signature"}
        items.append(clean_item)
        pending_state_updates[str(n_id)] = {
            "signature": sig,
            "harvestedAt": now_ms,
            "status": item["statusCode"],
            "decidedAt": item["decidedAt"],
            "markedForReviewAt": item["markedForReviewAt"],
        }

    summary = {
        "total": len(items),
        "marked": sum(1 for x in items if x["markedForReview"]),
        "withFeedback": sum(1 for x in items if x["feedback"]),
        "userEdited": sum(1 for x in items if x["userEditedQ"] or x["userEditedA"]),
        "dismissed": sum(1 for x in items if x["statusCode"] == 3),
        "approvedAsIs": sum(1 for x in items if x["signalKinds"] == ["approved_as_is"]),
    }

    print(
        f"Pulled feedback from {source_desc} (DB v{user_version}): "
        f"{summary['total']} new items "
        f"(marked={summary['marked']}, withFeedback={summary['withFeedback']}, "
        f"userEdited={summary['userEdited']}, dismissed={summary['dismissed']}, "
        f"approvedAsIs={summary['approvedAsIs']})."
    )

    if not items and not args.output:
        print("No new marked notes, feedback, or decisions since last harvest.")
        return

    os.makedirs(REVIEWS_DIR, exist_ok=True)
    if args.output:
        out_path = os.path.expanduser(args.output)
        os.makedirs(os.path.dirname(out_path) or ".", exist_ok=True)
    else:
        ts = datetime.now().strftime("%Y%m%d_%H%M%S")
        out_path = os.path.join(REVIEWS_DIR, f"feedback_{ts}.json")

    report = {
        "generatedAt": now_ms,
        "dbVersion": user_version,
        "source": source_desc,
        "summary": summary,
        "items": items,
    }
    with open(out_path, "w") as f:
        json.dump(report, f, indent=2)
    print(f"Wrote feedback report: {out_path}")

    if not args.dry_run and pending_state_updates:
        seen.update(pending_state_updates)
        state["lastHarvestedAt"] = now_ms
        state["seen"] = seen
        save_feedback_state(state)
        print(f"Updated feedback state ({len(seen)} tracked decisions): {FEEDBACK_STATE_FILE}")
    elif args.dry_run:
        print("Dry run: feedback_state.json not modified.")


def fmt_epoch_ms(ts_ms: int) -> str:
    if not ts_ms:
        return "—"
    return datetime.fromtimestamp(ts_ms / 1000.0).strftime("%Y-%m-%d %H:%M")


def _is_inactive_deck(deck_name: str | None) -> bool:
    return "inactive" in (deck_name or "").lower()


def _truncate_one_line(text: str, limit: int = 110) -> str:
    clean = " ".join((text or "").split()).replace("|", "/")
    if len(clean) <= limit:
        return clean
    return clean[: limit - 1].rstrip() + "…"


def _marked_signal_badges(item: dict) -> list[str]:
    badges: list[str] = []
    if item.get("feedbackAudio") or item.get("feedbackAudioTranscript"):
        badges.append("🎙️ VOICE FEEDBACK")
    if item.get("feedback"):
        if "[ambiguous]" in item["feedback"].lower():
            badges.append("❓ AMBIGUOUS")
        else:
            badges.append("💬 'WHY?' NOTE")
    if item.get("userEditedQ") or item.get("userEditedA"):
        badges.append("✏️ USER EDITED")
    if (item.get("dubiousReason") or "").lower().startswith("fact-check:"):
        badges.append("⚠️ FACT-CHECK")
    if not badges:
        badges.append("🔍 NEEDS DISCUSSION")
    return badges


def _marked_priority_key(item: dict) -> tuple:
    has_voice = 1 if (item.get("feedbackAudio") or item.get("feedbackAudioTranscript")) else 0
    has_text_fb = 1 if item.get("feedback") else 0
    has_edit = 1 if (item.get("userEditedQ") or item.get("userEditedA")) else 0
    is_fact_check = 1 if (item.get("dubiousReason") or "").lower().startswith("fact-check:") else 0
    return (
        has_voice,
        has_text_fb,
        has_edit,
        is_fact_check,
        int(item.get("markedForReviewAt") or 0),
        int(item.get("id") or 0),
    )


def _primary_action_summary(item: dict, diag: dict) -> tuple[str, str]:
    if item.get("feedbackAudioTranscript"):
        return ("🎙️ YOUR VOICE NOTE", f"\"{item['feedbackAudioTranscript']}\"")
    if item.get("feedbackAudio"):
        return ("🎙️ YOUR VOICE NOTE", "(pending transcription — run `transcribe-feedback`)")
    if item.get("feedback"):
        return ("💬 YOUR 'WHY?' NOTE", f"\"{item['feedback']}\"")
    if diag.get("diagnosis"):
        return ("🧠 DIAGNOSIS", diag["diagnosis"])
    if item.get("dubiousReason"):
        return ("🤖 AI CHANGE REASON", item["dubiousReason"])
    return ("🔍 ACTION", "Marked for discussion during practice.")


def _partition_report_items(state: dict, marked_items: list[dict]) -> tuple[list[dict], list[dict], list[dict]]:
    active_marked = sorted(
        [x for x in marked_items if not _is_inactive_deck(x.get("deck"))],
        key=_marked_priority_key,
        reverse=True,
    )
    inactive_marked = sorted(
        [x for x in marked_items if _is_inactive_deck(x.get("deck"))],
        key=lambda x: (int(x.get("markedForReviewAt") or 0), int(x.get("id") or 0)),
        reverse=True,
    )
    marked_ids = {str(x["id"]) for x in marked_items}
    feedback_items = sorted(
        [x for x in state.get("feedbackById", {}).values() if str(x.get("id")) not in marked_ids],
        key=lambda x: (
            1 if (x.get("feedback") or x.get("feedbackAudio")) else 0,
            int(x.get("decidedAt") or 0),
            int(x.get("id") or 0),
        ),
        reverse=True,
    )
    return active_marked, inactive_marked, feedback_items


def render_action_markdown(state: dict, marked_items: list[dict]) -> str:
    """Renders a big, bold, scannable action-only report containing ONLY items to discuss or act upon."""
    now_str = datetime.now().strftime("%Y-%m-%d %H:%M")
    diagnoses = state.get("diagnosesById", {})
    rule_proposals = state.get("ruleProposals", [])
    runs = state.get("runs", [])
    flagged_leeches = state.get("flaggedLeeches", {})
    active_marked, inactive_marked, feedback_items = _partition_report_items(state, marked_items)

    inactive_suffix = f" *(+ {len(inactive_marked)} in inactive decks at bottom)*" if inactive_marked else ""
    lines = [
        "# 🚨 MEMORY PRIME — ACTION REPORT (ITEMS TO DISCUSS & FIX)",
        "",
        f"*Last updated: {now_str} — Actionable items only (no run history, no leech archive). Full report: [cumulative_report.md](file://{CUMULATIVE_REPORT_FILE})*",
        "",
        "---",
        "",
        "## ⚡ AT A GLANCE — WHAT NEEDS YOUR INPUT",
        f"- **🔴 ACTIVE MARKED NOTES TO DISCUSS:** **{len(active_marked)}**{inactive_suffix}",
        f"- **📏 PROPOSED RULE UPDATES WAITING FOR OK:** **{len(rule_proposals)}**",
        f"- **✏️ OTHER ON-DEVICE EDITS / 'WHY?' NOTES:** **{len(feedback_items)}**",
        "",
        "---",
        "",
        f"## 🔴 ACTIVE MARKED NOTES TO DISCUSS ({len(active_marked)})",
        "",
    ]

    if not active_marked:
        lines.append("**✅ Zero active marked notes — nothing waiting here!**")
        lines.append("")
    else:
        lines.extend(
            [
                "| # | Note | Signal | Summary / What to Decide |",
                "|---|------|--------|--------------------------|",
            ]
        )
        for idx, item in enumerate(active_marked, 1):
            nid = str(item["id"])
            diag = diagnoses.get(nid, {})
            badges = " · ".join(_marked_signal_badges(item))
            _lbl, summary_txt = _primary_action_summary(item, diag)
            lines.append(
                f"| **{idx}** | **#{item['id']}** | **{badges}** | {_truncate_one_line(summary_txt, 105)} |"
            )
        lines.append("")

        for idx, item in enumerate(active_marked, 1):
            nid = str(item["id"])
            diag = diagnoses.get(nid, {})
            badges = " · ".join(_marked_signal_badges(item))
            action_lbl, action_txt = _primary_action_summary(item, diag)

            lines.append("---")
            lines.append("")
            lines.append(f"### {idx}. 🔴 NOTE #{item['id']} — **{badges}**")
            lines.append(f"> **{action_lbl}:** **{action_txt}**")
            lines.append("")

            cur_q = item.get("finalQ") or item.get("originalTranscriptQ") or "(none)"
            cur_a = item.get("finalA") or item.get("originalTranscriptA") or "(none)"
            orig_q = item.get("originalTranscriptQ") or "(none)"
            orig_a = item.get("originalTranscriptA") or "(none)"

            lines.append(f"- **CURRENT Q:** **{cur_q}**")
            if item.get("questionTtsText"):
                lines.append(f"- **SPOKEN Q (TTS):** {item['questionTtsText']}")
            lines.append(f"- **CURRENT A:** **{cur_a}**")
            if item.get("answerTtsText"):
                lines.append(f"- **SPOKEN A (TTS):** {item['answerTtsText']}")
            if item.get("questionLocale") or item.get("answerLocale"):
                loc_parts = []
                if item.get("questionLocale"):
                    loc_parts.append(f"Q=`{item['questionLocale']}`")
                if item.get("answerLocale"):
                    loc_parts.append(f"A=`{item['answerLocale']}`")
                lines.append(f"- **TTS LOCALE:** {', '.join(loc_parts)}")
            if orig_q != cur_q or orig_a != cur_a:
                lines.append(f"- **ORIGINAL AUDIO Q:** {orig_q}")
                lines.append(f"- **ORIGINAL AUDIO A:** {orig_a}")

            if item.get("userEditedQ") and item.get("aiOriginalSuggestedQ"):
                lines.append(f"- **AI ORIGINAL Q (BEFORE YOUR EDIT):** {item['aiOriginalSuggestedQ']}")
            if item.get("userEditedA") and item.get("aiOriginalSuggestedA"):
                lines.append(f"- **AI ORIGINAL A (BEFORE YOUR EDIT):** {item['aiOriginalSuggestedA']}")

            # Show Diagnosis separately if primary banner was Voice / 'Why?' Feedback
            if diag.get("diagnosis") and action_lbl not in ("🧠 DIAGNOSIS",):
                lines.append(f"- **🧠 DIAGNOSIS:** {diag['diagnosis']}")
            if diag.get("proposedQuestion"):
                lines.append(f"- **✅ PROPOSED FIX Q:** **{diag['proposedQuestion']}**")
            if diag.get("proposedAnswer"):
                lines.append(f"- **✅ PROPOSED FIX A:** **{diag['proposedAnswer']}**")
            if diag.get("proposedRule"):
                lines.append(f"- **📏 POSSIBLE RULE TWEAK:** {diag['proposedRule']}")

            # Tuck secondary metadata & session context into a clean collapsible block
            lines.append("")
            lines.append("<details>")
            lines.append(
                f"<summary>Metadata & context (Deck: {item['deck']} | Marked: {fmt_epoch_ms(item['markedForReviewAt'])} | `{item['status']}` / `{item['ttsMode']}`)</summary>"
            )
            lines.append("")
            if item.get("questionAudio") or item.get("answerAudio"):
                lines.append(f"- **Audio files:** Q=`{item['questionAudio']}`, A=`{item['answerAudio']}`")
            if item.get("dubiousReason"):
                lines.append(f"- **AI Reason:** {item['dubiousReason']}")
            if item.get("sessionContext"):
                lines.append("- **Session / Cluster Context:**")
                for nb in item["sessionContext"]:
                    lines.append(f"  - `#{nb['id']}` ({nb['relation']}): Q: {nb['q']} → A: {nb['a']}")
            lines.append("</details>")
            lines.append("")

    lines.append("---")
    lines.append("")
    lines.append(f"## 📏 PROPOSED `docs/note_rules.md` UPDATES WAITING FOR YOUR OK ({len(rule_proposals)})")
    lines.append("")
    if not rule_proposals:
        lines.append("**✅ No pending rule proposals.**")
        lines.append("")
    else:
        for idx, prop in enumerate(rule_proposals, 1):
            lines.append(f"**{idx}. {prop}**")
            lines.append("")

    lines.append("---")
    lines.append("")
    lines.append(f"## ✏️ OTHER ON-DEVICE EDITS, DISMISSALS & 'WHY?' NOTES ({len(feedback_items)})")
    lines.append("")
    if not feedback_items:
        lines.append("**✅ No other unreviewed on-device edits or dismissals.**")
        lines.append("")
    else:
        for idx, item in enumerate(feedback_items, 1):
            signals_str = ", ".join(item.get("signalKinds", []))
            lines.append(f"### {idx}. NOTE #{item['id']} — **{signals_str}**")
            if item.get("feedback"):
                lines.append(f"> **💬 YOUR 'WHY?' NOTE:** **\"{item['feedback']}\"**")
            if item.get("feedbackAudioTranscript"):
                lines.append(f"> **🎙️ YOUR VOICE NOTE:** **\"{item['feedbackAudioTranscript']}\"**")
            if item.get("aiOriginalSuggestedQ") and item.get("userEditedQ"):
                lines.append(f"- **AI Q:** {item['aiOriginalSuggestedQ']}")
                lines.append(f"- **YOUR EDITED Q:** **{item['finalQ']}**")
            if item.get("aiOriginalSuggestedA") and item.get("userEditedA"):
                lines.append(f"- **AI A:** {item['aiOriginalSuggestedA']}")
                lines.append(f"- **YOUR EDITED A:** **{item['finalA']}**")
            if not item.get("userEditedQ") and not item.get("userEditedA") and item.get("statusCode") != 3:
                if item.get("finalQ") or item.get("originalTranscriptQ"):
                    lines.append(f"- **CURRENT Q:** **{item.get('finalQ') or item.get('originalTranscriptQ')}**")
                if item.get("finalA") or item.get("originalTranscriptA"):
                    lines.append(f"- **CURRENT A:** **{item.get('finalA') or item.get('originalTranscriptA')}**")
            if item.get("statusCode") == 3:
                lines.append(f"- **DISMISSED AI Q:** {item.get('finalQ') or '(none)'}")
                lines.append(f"- **DISMISSED AI A:** {item.get('finalA') or '(none)'}")
            lines.append("")

    if inactive_marked:
        lines.append("---")
        lines.append("")
        lines.append(f"## 🗂️ MARKED NOTES IN INACTIVE DECKS ({len(inactive_marked)} — safe to clear?)")
        lines.append("")
        for item in inactive_marked:
            q_preview = _truncate_one_line(item.get("finalQ") or item.get("originalTranscriptQ") or "(none)", 90)
            a_preview = _truncate_one_line(item.get("finalA") or item.get("originalTranscriptA") or "(none)", 60)
            lines.append(f"- **#{item['id']}** (*{item['deck']}*): {q_preview} → **{a_preview}**")
        lines.append("")

    lines.append("---")
    lines.append(
        f"*Need run history ({len(runs)} runs) or informational leech flags ({len(flagged_leeches)} notes)? "
        f"See [cumulative_report.md](file://{CUMULATIVE_REPORT_FILE}).*"
    )
    lines.append("")
    return "\n".join(lines)


def render_cumulative_markdown(state: dict, marked_items: list[dict]) -> str:
    now_str = datetime.now().strftime("%Y-%m-%d %H:%M")
    runs = state.get("runs", [])
    diagnoses = state.get("diagnosesById", {})
    rule_proposals = state.get("ruleProposals", [])
    proposed_splits = state.get("proposedSplits", [])
    retire_candidates = sorted(
        state.get("retireCandidates", {}).values(),
        key=lambda x: (x.get("lapses", 0), x.get("id", 0)),
        reverse=True,
    )
    flagged_leeches = sorted(
        state.get("flaggedLeeches", {}).values(),
        key=lambda x: (x.get("lapses", 0), x.get("id", 0)),
        reverse=True,
    )
    active_marked, inactive_marked, feedback_items = _partition_report_items(state, marked_items)

    lines = [
        "# Memory Prime Cumulative Antigravity Review Report",
        "",
        f"*Last updated: {now_str} — Stored privately outside Git at `{CUMULATIVE_REPORT_FILE}`*",
        "",
        f"> **🚨 Want just the big, bold items to act on (no run log, no leech archive)?** Open **[action_report.md](file://{ACTION_REPORT_FILE})**",
        "",
        "## Summary",
        f"- **🔴 Active marked notes for discussion:** **{len(active_marked)}**"
        + (f" (+ {len(inactive_marked)} in inactive decks)" if inactive_marked else ""),
        f"- **📏 Proposed `docs/note_rules.md` updates waiting for OK:** **{len(rule_proposals)}**",
        f"- **✏️ Other unreviewed user edits / dismissals / 'Why?' notes:** **{len(feedback_items)}**",
        f"- **Flagged leeches (informational only — never auto-retired):** {len(flagged_leeches)}",
        f"- **Nightly / sync runs since last clear:** {len(runs)}",
        "",
    ]

    lines.append(f"## 🔴 Marked Notes for Discussion — Active Decks ({len(active_marked)})")
    if not active_marked:
        lines.append("_No active-deck notes are currently marked for review._")
        lines.append("")
    else:
        for item in active_marked:
            nid = str(item["id"])
            diag = diagnoses.get(nid, {})
            badges = " · ".join(_marked_signal_badges(item))
            lines.append(f"### Note #{item['id']} — {item['deck']} (**{badges}**)")
            lines.append(
                f"- **Marked:** {fmt_epoch_ms(item['markedForReviewAt'])} | "
                f"**Status:** `{item['status']}` (`{item['ttsMode']}`) | "
                f"**Model:** `{item['reviewModel'] or '—'}`"
            )
            if item["questionAudio"] or item["answerAudio"]:
                lines.append(f"- **Audio files:** Q=`{item['questionAudio']}`, A=`{item['answerAudio']}`")
            lines.append(f"- **Original Transcript Q:** {item['originalTranscriptQ'] or '(none)'}")
            lines.append(f"- **Original Transcript A:** {item['originalTranscriptA'] or '(none)'}")
            if item["finalQ"] or item["finalA"]:
                lines.append(f"- **Current AI Q:** **{item['finalQ'] or '(none)'}**")
                if item.get("questionTtsText"):
                    lines.append(f"- **Spoken Q (TTS):** {item['questionTtsText']}")
                lines.append(f"- **Current AI A:** **{item['finalA'] or '(none)'}**")
                if item.get("answerTtsText"):
                    lines.append(f"- **Spoken A (TTS):** {item['answerTtsText']}")
            if item.get("questionLocale") or item.get("answerLocale"):
                loc_parts = []
                if item.get("questionLocale"):
                    loc_parts.append(f"Q=`{item['questionLocale']}`")
                if item.get("answerLocale"):
                    loc_parts.append(f"A=`{item['answerLocale']}`")
                lines.append(f"- **TTS Locale:** {', '.join(loc_parts)}")
            if item["dubiousReason"]:
                lines.append(f"- **AI Reason:** {item['dubiousReason']}")
            if item["feedback"]:
                lines.append(f"- **💬 Your 'Why?' Feedback:** **{item['feedback']}**")
            if item.get("feedbackAudio"):
                t_txt = item.get("feedbackAudioTranscript") or "(pending transcription — run `transcribe-feedback`)"
                lines.append(f"- **🎙️ Voice Feedback (`{item['feedbackAudio']}`):** **{t_txt}**")
            if diag:
                if diag.get("diagnosis"):
                    lines.append(f"- **Antigravity Diagnosis:** {diag['diagnosis']}")
                if diag.get("proposedQuestion"):
                    lines.append(f"- **Proposed Fix Q:** **{diag['proposedQuestion']}**")
                if diag.get("proposedAnswer"):
                    lines.append(f"- **Proposed Fix A:** **{diag['proposedAnswer']}**")
                if diag.get("proposedRule"):
                    lines.append(f"- **Possible Rule Tweak:** {diag['proposedRule']}")
            if item.get("sessionContext"):
                lines.append("<details><summary>Session / Cluster Context</summary>")
                lines.append("")
                for nb in item["sessionContext"]:
                    lines.append(f"- `#{nb['id']}` ({nb['relation']}): Q: {nb['q']} → A: {nb['a']}")
                lines.append("</details>")
            lines.append("")

    if rule_proposals:
        lines.append(f"## 📏 Proposed `docs/note_rules.md` Updates ({len(rule_proposals)})")
        for idx, prop in enumerate(rule_proposals, 1):
            lines.append(f"{idx}. **{prop}**")
        lines.append("")

    lines.append(f"## ✏️ Other User Edits, Dismissals & 'Why?' Feedback ({len(feedback_items)})")
    if not feedback_items:
        lines.append("_No additional unreviewed on-device edits or dismissals._")
        lines.append("")
    else:
        for item in feedback_items:
            signals_str = ", ".join(item.get("signalKinds", []))
            lines.append(f"### Note #{item['id']} — {item['deck']} ({signals_str})")
            lines.append(
                f"- **Decided:** {fmt_epoch_ms(item.get('decidedAt', 0))} | "
                f"**Status:** `{item.get('status')}` (`{item.get('ttsMode')}`)"
            )
            if item.get("aiOriginalSuggestedQ") and item.get("userEditedQ"):
                lines.append(f"- **AI Original Q:** {item['aiOriginalSuggestedQ']}")
                lines.append(f"- **Your Edited Q:** **{item['finalQ']}**")
            if item.get("aiOriginalSuggestedA") and item.get("userEditedA"):
                lines.append(f"- **AI Original A:** {item['aiOriginalSuggestedA']}")
                lines.append(f"- **Your Edited A:** **{item['finalA']}**")
            if not item.get("userEditedQ") and not item.get("userEditedA") and item.get("statusCode") != 3:
                if item.get("finalQ") or item.get("originalTranscriptQ"):
                    lines.append(f"- **Current Q:** **{item.get('finalQ') or item.get('originalTranscriptQ')}**")
                if item.get("finalA") or item.get("originalTranscriptA"):
                    lines.append(f"- **Current A:** **{item.get('finalA') or item.get('originalTranscriptA')}**")
            if item.get("statusCode") == 3:
                lines.append(f"- **Dismissed AI Q:** {item.get('finalQ') or '(none)'}")
                lines.append(f"- **Dismissed AI A:** {item.get('finalA') or '(none)'}")
            if item.get("feedback"):
                lines.append(f"- **Your 'Why?' Feedback:** **{item['feedback']}**")
            if item.get("feedbackAudioTranscript"):
                lines.append(f"- **🎙️ Voice Feedback:** **{item['feedbackAudioTranscript']}**")
            lines.append("")

    if inactive_marked:
        lines.append(f"## 🗂️ Marked Notes in Inactive Decks ({len(inactive_marked)})")
        for item in inactive_marked:
            q_preview = _truncate_one_line(item.get("finalQ") or item.get("originalTranscriptQ") or "(none)", 100)
            a_preview = _truncate_one_line(item.get("finalA") or item.get("originalTranscriptA") or "(none)", 60)
            lines.append(f"- **#{item['id']}** (*{item['deck']}*, marked {fmt_epoch_ms(item['markedForReviewAt'])}): {q_preview} → {a_preview}")
        lines.append("")

    if runs:
        lines.extend(
            [
                "## Run History (Since Last Review)",
                "| Date | Status / Note | Transcribed | Reviewed | Auto-Applied | Marked | Backup |",
                "|------|---------------|-------------|----------|--------------|--------|--------|",
            ]
        )
        for r in runs[-30:]:
            lines.append(
                f"| {r.get('timestamp', '—')} | {r.get('note', '—')} | "
                f"{r.get('transcribed', 0)} | {r.get('reviewed', 0)} | "
                f"{r.get('autoApplied', 0)} | {r.get('markedCount', 0)} | "
                f"{os.path.basename(r.get('backupPath', '') or '—')} |"
            )
        lines.append("")

    if proposed_splits:
        lines.append(f"## Proposed Split / New Cards ({len(proposed_splits)})")
        for idx, sp in enumerate(proposed_splits, 1):
            src = f"from Note #{sp['sourceNoteId']}" if sp.get("sourceNoteId") else "new card"
            deck_lbl = f" • {sp['deck']}" if sp.get("deck") else ""
            lines.append(f"### Split #{idx} ({src}{deck_lbl})")
            lines.append(f"- **Q:** {sp['question']}")
            lines.append(f"- **A:** {sp['answer']}")
            if sp.get("reason"):
                lines.append(f"- **Why:** {sp['reason']}")
            lines.append("")

    if retire_candidates:
        lines.append(f"## Candidates to Retire / Delete ({len(retire_candidates)})")
        for rc in retire_candidates:
            deck_lbl = f" • {rc['deck']}" if rc.get("deck") else ""
            lines.append(f"### Note #{rc['id']}{deck_lbl} (lapses={rc.get('lapses', 0)})")
            lines.append(f"- **Q:** {rc.get('question') or '(none)'}")
            lines.append(f"- **A:** {rc.get('answer') or '(none)'}")
            lines.append(f"- **Why retire:** {rc.get('reason') or 'Low utility / chronic leech'}")
            lines.append("")

    if flagged_leeches:
        lines.append(f"## Flagged Leeches (For Your Awareness — Never Auto-Retired) ({len(flagged_leeches)})")
        for fl in flagged_leeches:
            deck_lbl = f" • {fl['deck']}" if fl.get("deck") else ""
            lines.append(f"### Note #{fl['id']}{deck_lbl} (lapses={fl.get('lapses', 0)})")
            lines.append(f"- **Q:** {fl.get('question') or '(none)'}")
            lines.append(f"- **A:** {fl.get('answer') or '(none)'}")
            lines.append(f"- **Why flagged:** {fl.get('reason') or 'High lapses (for your review)'}")
            lines.append("")

    return "\n".join(lines)


def cmd_update_report(args):
    state = load_cumulative_state()
    db_path = os.path.expanduser(args.db) if args.db else (LATEST_DEVICE_DB if os.path.exists(LATEST_DEVICE_DB) else LOCAL_DB)

    marked_items: list[dict] = []
    if db_path and os.path.exists(db_path):
        _ver, all_items = extract_decisions_from_db(db_path)
        for item in all_items:
            clean = {k: v for k, v in item.items() if k != "signature"}
            if item["markedForReview"]:
                marked_items.append(clean)
            elif any(s in item["signalKinds"] for s in ("feedback", "edited_q", "edited_a", "dismissed")):
                state["feedbackById"][str(item["id"])] = clean

    if args.diagnosis_json:
        diag_path = os.path.expanduser(args.diagnosis_json)
        with open(diag_path, "r") as f:
            diag_data = json.load(f)
        if isinstance(diag_data, list):
            for entry in diag_data:
                if isinstance(entry, dict) and "id" in entry:
                    state["diagnosesById"][str(entry["id"])] = entry
                    rule_txt = str(entry.get("proposedRule") or "").strip()
                    if rule_txt and rule_txt not in state["ruleProposals"]:
                        state["ruleProposals"].append(rule_txt)

    if args.splits_json:
        splits_path = os.path.expanduser(args.splits_json)
        if os.path.exists(splits_path):
            with open(splits_path, "r") as f:
                splits_data = json.load(f)
            if isinstance(splits_data, list):
                existing_keys = {
                    (x.get("sourceNoteId"), x.get("question"), x.get("answer"))
                    for x in state["proposedSplits"]
                }
                for sp in splits_data:
                    if isinstance(sp, dict) and sp.get("question") and sp.get("answer"):
                        key = (sp.get("sourceNoteId"), sp.get("question"), sp.get("answer"))
                        if key not in existing_keys:
                            state["proposedSplits"].append(sp)
                            existing_keys.add(key)

    if args.retire_json:
        retire_path = os.path.expanduser(args.retire_json)
        if os.path.exists(retire_path):
            with open(retire_path, "r") as f:
                retire_data = json.load(f)
            if isinstance(retire_data, list):
                for rc in retire_data:
                    if isinstance(rc, dict) and "id" in rc:
                        state["retireCandidates"][str(rc["id"])] = rc

    if getattr(args, "leeches_json", None):
        leeches_path = os.path.expanduser(args.leeches_json)
        if os.path.exists(leeches_path):
            with open(leeches_path, "r") as f:
                leeches_data = json.load(f)
            if isinstance(leeches_data, list):
                for fl in leeches_data:
                    if isinstance(fl, dict) and "id" in fl:
                        state["flaggedLeeches"][str(fl["id"])] = fl

    if args.rule_proposal:
        for prop in args.rule_proposal:
            clean_prop = prop.strip()
            if clean_prop and clean_prop not in state["ruleProposals"]:
                state["ruleProposals"].append(clean_prop)

    if args.run_note or args.transcribed or args.reviewed or args.auto_applied or args.backup_path:
        state["runs"].append(
            {
                "timestamp": datetime.now().strftime("%Y-%m-%d %H:%M"),
                "note": args.run_note or "Sync run",
                "transcribed": args.transcribed,
                "reviewed": args.reviewed,
                "autoApplied": args.auto_applied,
                "markedCount": len(marked_items),
                "backupPath": args.backup_path or "",
            }
        )

    # Drop stale diagnoses for notes that are no longer marked.
    active_marked_ids = {str(x["id"]) for x in marked_items}
    state["diagnosesById"] = {k: v for k, v in state["diagnosesById"].items() if k in active_marked_ids}

    save_cumulative_state(state)
    md = render_cumulative_markdown(state, marked_items)
    action_md = render_action_markdown(state, marked_items)
    os.makedirs(REVIEWS_DIR, exist_ok=True)
    with open(CUMULATIVE_REPORT_FILE, "w") as f:
        f.write(md)
    with open(ACTION_REPORT_FILE, "w") as f:
        f.write(action_md)

    active_marked, inactive_marked, dedup_feedback = _partition_report_items(state, marked_items)
    print(
        f"Updated cumulative report: {CUMULATIVE_REPORT_FILE} "
        f"and action report: {ACTION_REPORT_FILE} "
        f"(activeMarked={len(active_marked)}, inactiveMarked={len(inactive_marked)}, "
        f"feedback={len(dedup_feedback)}, proposedSplits={len(state['proposedSplits'])}, "
        f"runs={len(state['runs'])}, ruleProposals={len(state['ruleProposals'])})."
    )


def cmd_clear_report(args):
    if os.path.exists(CUMULATIVE_REPORT_FILE):
        archive_dir = os.path.join(REVIEWS_DIR, "archive")
        os.makedirs(archive_dir, exist_ok=True)
        ts = datetime.now().strftime("%Y%m%d_%H%M%S")
        archive_path = os.path.join(archive_dir, f"report_{ts}.md")
        shutil.copy2(CUMULATIVE_REPORT_FILE, archive_path)
        print(f"Archived previous report to: {archive_path}")

    state = {
        "createdAt": int(time.time() * 1000),
        "runs": [],
        "feedbackById": {},
        "diagnosesById": {},
        "proposedSplits": [],
        "retireCandidates": {},
        "flaggedLeeches": {},
        "ruleProposals": [],
    }
    save_cumulative_state(state)

    db_path = os.path.expanduser(args.db) if args.db else (LATEST_DEVICE_DB if os.path.exists(LATEST_DEVICE_DB) else LOCAL_DB)
    marked_items = []
    if db_path and os.path.exists(db_path):
        _ver, all_items = extract_decisions_from_db(db_path)
        marked_items = [{k: v for k, v in x.items() if k != "signature"} for x in all_items if x["markedForReview"]]

    md = render_cumulative_markdown(state, marked_items)
    action_md = render_action_markdown(state, marked_items)
    os.makedirs(REVIEWS_DIR, exist_ok=True)
    with open(CUMULATIVE_REPORT_FILE, "w") as f:
        f.write(md)
    with open(ACTION_REPORT_FILE, "w") as f:
        f.write(action_md)
    print(
        f"Reset cumulative report (still-marked notes carried forward: {len(marked_items)}): "
        f"{CUMULATIVE_REPORT_FILE} and {ACTION_REPORT_FILE}"
    )


def cmd_approve_splits(args):
    if args.splits_json:
        src_path = os.path.expanduser(args.splits_json)
        with open(src_path, "r") as f:
            splits = json.load(f)
    else:
        state = load_cumulative_state()
        splits = state.get("proposedSplits", [])

    if not isinstance(splits, list) or not splits:
        print("No proposed splits found.")
        return

    selected_indices: set[int] | None = None
    if args.indices:
        selected_indices = {int(x.strip()) for x in args.indices.split(",") if x.strip()}

    now_ms = int(time.time() * 1000)
    payload = []
    for idx, sp in enumerate(splits, 1):
        if selected_indices is not None and idx not in selected_indices:
            continue
        q = str(sp.get("question") or "").strip()
        a = str(sp.get("answer") or "").strip()
        if not q or not a:
            continue
        entry: dict = {
            "createNew": True,
            "aiSuggestedQuestion": q,
            "aiSuggestedAnswer": a,
            "aiDubiousReason": str(sp.get("reason") or "Split card created by Antigravity").strip(),
            "aiReviewedAt": now_ms,
            "aiReviewModel": args.model,
        }
        if sp.get("sourceNoteId"):
            entry["sourceNoteId"] = int(sp["sourceNoteId"])
        if sp.get("category"):
            entry["category"] = int(sp["category"])
        if sp.get("hint"):
            entry["aiHint"] = str(sp["hint"]).strip()
        if sp.get("questionTtsText"):
            q_tts, _ = normalize_tts_text_override(q, sp.get("questionTtsText"))
            if q_tts:
                entry["questionTtsText"] = q_tts
        if sp.get("answerTtsText"):
            a_tts, _ = normalize_tts_text_override(a, sp.get("answerTtsText"))
            if a_tts:
                entry["answerTtsText"] = a_tts
        payload.append(entry)

    if not payload:
        print("No matching split cards selected.")
        return

    os.makedirs(REVIEWS_DIR, exist_ok=True)
    out_path = os.path.expanduser(args.output) if args.output else os.path.join(
        REVIEWS_DIR, f"approved_splits_{datetime.now().strftime('%Y%m%d_%H%M%S')}.json"
    )
    os.makedirs(os.path.dirname(out_path) or ".", exist_ok=True)
    with open(out_path, "w") as f:
        json.dump(payload, f, indent=2)
    print(f"Wrote {len(payload)} createNew TTS split card(s) to: {out_path}")


DEFAULT_RETIRED_DECK_NAME = "Retired (saved) inactive"
PROTECTED_DECK_KEYWORDS = ("inactive", "dad", "family", "personal")


def build_retire_to_deck_payload(
    candidate_ids: list[int],
    db_path: str,
    deck_name: str = DEFAULT_RETIRED_DECK_NAME,
    min_lapses: int | None = None,
    exclude_ids: set[int] | None = None,
) -> tuple[list[dict], list[int]]:
    """Builds a lossless moveToDeckName payload, refusing to move notes from inactive/personal decks."""
    if not os.path.exists(db_path):
        raise FileNotFoundError(f"SQLite DB not found: {db_path}")

    excluded = exclude_ids or set()
    ordered_ids = [int(i) for i in candidate_ids if int(i) not in excluded]
    if not ordered_ids:
        return [], []

    conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    try:
        rows_by_id: dict[int, tuple[int, str, int]] = {}
        for i in range(0, len(ordered_ids), 500):
            chunk = ordered_ids[i : i + 500]
            ph = ",".join("?" for _ in chunk)
            cur = conn.execute(
                f"""
                SELECT n._id, CAST(n.category AS INTEGER) AS cat_id,
                       COALESCE(d.name, '') AS deck_name,
                       COALESCE(n.lapses, 0) AS lapses
                FROM notes n
                LEFT JOIN decks d ON CAST(n.category AS INTEGER) = d._id
                WHERE n._id IN ({ph})
                """,
                chunk,
            )
            for nid, cat_id, dname, lapses in cur.fetchall():
                rows_by_id[int(nid)] = (int(cat_id or 0), str(dname or ""), int(lapses or 0))
    finally:
        conn.close()

    payload: list[dict] = []
    skipped_protected: list[int] = []
    target_lower = deck_name.strip().lower()
    for nid in ordered_ids:
        info = rows_by_id.get(nid)
        if not info:
            continue
        cat_id, dname, lapses = info
        dname_lower = dname.lower()
        if cat_id <= 0 or dname_lower == target_lower or any(k in dname_lower for k in PROTECTED_DECK_KEYWORDS):
            skipped_protected.append(nid)
            continue
        if min_lapses is not None and lapses < min_lapses:
            continue
        payload.append(
            {
                "id": nid,
                "moveToDeckName": deck_name.strip(),
                "onlyFromCategory": cat_id,
            }
        )
    return payload, skipped_protected


def cmd_retire_to_deck(args):
    db_path = os.path.expanduser(args.db) if args.db else (LATEST_DEVICE_DB if os.path.exists(LATEST_DEVICE_DB) else LOCAL_DB)
    exclude_ids = {int(x.strip()) for x in (args.exclude_ids or "").split(",") if x.strip()}

    if args.ids:
        candidate_ids = [int(x.strip()) for x in args.ids.split(",") if x.strip()]
    elif args.retire_json:
        with open(os.path.expanduser(args.retire_json), "r") as f:
            raw = json.load(f)
        candidate_ids = [int(x["id"]) for x in raw if isinstance(x, dict) and "id" in x]
    else:
        state = load_cumulative_state()
        rcs = state.get("retireCandidates", {})
        candidate_ids = [
            int(rc["id"])
            for rc in sorted(rcs.values(), key=lambda x: (int(x.get("lapses", 0)), int(x.get("id", 0))), reverse=True)
            if "id" in rc
        ]

    payload, skipped = build_retire_to_deck_payload(
        candidate_ids=candidate_ids,
        db_path=db_path,
        deck_name=args.deck_name,
        min_lapses=args.min_lapses,
        exclude_ids=exclude_ids,
    )
    if not payload:
        print(f"No eligible active-deck notes matched for retiring (skippedProtected={len(skipped)}).")
        return

    os.makedirs(REVIEWS_DIR, exist_ok=True)
    out_path = os.path.expanduser(args.output) if args.output else os.path.join(
        REVIEWS_DIR, f"retire_to_deck_{datetime.now().strftime('%Y%m%d_%H%M%S')}.json"
    )
    os.makedirs(os.path.dirname(out_path) or ".", exist_ok=True)
    with open(out_path, "w") as f:
        json.dump(payload, f, indent=2)
    print(
        f"Wrote {len(payload)} moveToDeckName payload entry/entries -> '{args.deck_name}' "
        f"(skippedProtected={len(skipped)}): {out_path}"
    )


AUDIT_STOPWORDS = {
    "a", "an", "the", "and", "or", "but", "of", "to", "in", "on", "at", "by", "for",
    "with", "from", "as", "is", "are", "was", "were", "be", "been", "being", "it",
    "its", "that", "this", "these", "those", "into", "over", "under", "up",
    "down", "out", "off", "not", "no", "yes", "do", "does", "did", "has", "have",
    "had", "can", "could", "will", "would", "should", "may", "might", "if", "then",
    "than", "so", "one", "two", "three", "four", "five", "all", "any", "each",
    "more", "most", "less", "very", "just", "only", "about", "after", "before",
    "between", "during", "through", "without", "within", "your", "you", "their",
    "they", "them", "he", "she", "his", "her", "we", "our", "vs", "per", "etc",
    "via", "both", "same", "other", "new", "old", "first", "second", "third",
    "when", "where", "what", "which", "who", "how", "why", "also", "like", "instead",
    "used", "use", "using", "make", "makes", "made", "take", "takes", "get", "gets",
}

NATO_LETTERS = {
    "alpha": "a", "alfa": "a", "bravo": "b", "charlie": "c", "delta": "d",
    "echo": "e", "foxtrot": "f", "golf": "g", "hotel": "h", "india": "i",
    "juliet": "j", "juliett": "j", "kilo": "k", "lima": "l", "mike": "m",
    "november": "n", "oscar": "o", "papa": "p", "quebec": "q", "romeo": "r",
    "sierra": "s", "tango": "t", "uniform": "u", "victor": "v", "whiskey": "w",
    "xray": "x", "x-ray": "x", "yankee": "y", "zulu": "z",
}


def _audit_tokenize(text: str) -> list[str]:
    return re.findall(r"[a-z0-9]+", (text or "").lower())


def _audit_stem(word: str) -> str:
    for suf in (
        "ingly", "edly", "ness", "ment", "tion", "sion", "ing", "ies", "ied",
        "ers", "est", "ed", "es", "s", "ly",
    ):
        if len(word) > len(suf) + 3 and word.endswith(suf):
            return word[: -len(suf)]
    return word


def prepare_wave_chunks(
    batch_id: str,
    wave: int,
    chunk_size: int = 25,
    wave_size: int = 100,
    reviews_dir: str | None = None,
) -> dict:
    """
    Overlays <batch_id>_mlx_w<wave>.json onto <batch_id>_ids/chunk_<wave:03d>.json,
    writes 25-note review chunks under <batch_id>/, updates <batch_id>_mlx_all.json
    and manifest.json, and returns summary metadata.
    """
    rdir = reviews_dir or REVIEWS_DIR
    ids_dir = os.path.join(rdir, f"{batch_id}_ids")
    out_dir = os.path.join(rdir, batch_id)
    all_mlx_path = os.path.join(rdir, f"{batch_id}_mlx_all.json")

    ids_chunk_path = os.path.join(ids_dir, f"chunk_{wave:03d}.json")
    if not os.path.exists(ids_chunk_path):
        raise FileNotFoundError(f"Wave IDs chunk not found: {ids_chunk_path}")

    with open(ids_chunk_path, "r") as f:
        notes = json.load(f)

    mlx_path = os.path.join(rdir, f"{batch_id}_mlx_w{wave}.json")
    mlx_by_id: dict[int, dict] = {}
    if os.path.exists(mlx_path):
        with open(mlx_path, "r") as f:
            for entry in json.load(f):
                mlx_by_id[int(entry["id"])] = entry

    os.makedirs(out_dir, exist_ok=True)
    updated_notes = []
    for n in notes:
        nid = int(n["id"])
        over = mlx_by_id.get(nid, {})
        item = dict(n)
        if over.get("questionTranscript"):
            item["questionTranscript"] = str(over["questionTranscript"]).strip()
        if over.get("answerTranscript"):
            item["answerTranscript"] = str(over["answerTranscript"]).strip()
        if over.get("questionTranscriptModel"):
            item["questionTranscriptModel"] = over["questionTranscriptModel"]
        if over.get("answerTranscriptModel"):
            item["answerTranscriptModel"] = over["answerTranscriptModel"]
        updated_notes.append(item)

    music_flagged = annotate_notes_with_music_detection(updated_notes)

    chunks_per_wave = max(1, (wave_size + chunk_size - 1) // chunk_size)
    start_chunk = (wave - 1) * chunks_per_wave + 1
    chunk_nums: list[int] = []
    chunk_names: list[str] = []
    for offset in range(chunks_per_wave):
        sub = updated_notes[offset * chunk_size : (offset + 1) * chunk_size]
        if not sub:
            continue
        cnum = start_chunk + offset
        cname = f"chunk_{cnum:03d}.json"
        with open(os.path.join(out_dir, cname), "w") as f:
            json.dump(sub, f, indent=2)
        chunk_nums.append(cnum)
        chunk_names.append(cname)

    combined: dict[int, dict] = {}
    for p in sorted(glob.glob(os.path.join(rdir, f"{batch_id}_mlx_w*.json"))):
        with open(p, "r") as f:
            for entry in json.load(f):
                combined[int(entry["id"])] = entry
    if combined:
        with open(all_mlx_path, "w") as f:
            json.dump(list(combined.values()), f, indent=2)

    all_chunks = sorted(
        fname for fname in os.listdir(out_dir) if fname.startswith("chunk_") and fname.endswith(".json")
    )
    total_exported = 0
    for c in all_chunks:
        with open(os.path.join(out_dir, c), "r") as cf:
            total_exported += len(json.load(cf))
    manifest = {
        "batchId": batch_id,
        "createdAt": int(time.time() * 1000),
        "totalExported": total_exported,
        "chunkSize": chunk_size,
        "chunks": all_chunks,
        "transcriptsJson": all_mlx_path if combined else None,
    }
    with open(os.path.join(out_dir, "manifest.json"), "w") as f:
        json.dump(manifest, f, indent=2)

    return {
        "batchId": batch_id,
        "wave": wave,
        "notes": len(updated_notes),
        "chunkNums": chunk_nums,
        "chunkNames": chunk_names,
        "combinedTranscripts": len(combined),
        "musicFlagged": music_flagged,
        "batchDir": out_dir,
        "allMlxPath": all_mlx_path,
    }


def cmd_prepare_wave(args):
    res = prepare_wave_chunks(
        batch_id=args.batch_id,
        wave=args.wave,
        chunk_size=args.chunk_size,
        wave_size=args.wave_size,
    )
    print(
        f"[{res['batchId']}] Wave {res['wave']} prepared: {res['notes']} notes -> "
        f"{', '.join(res['chunkNames'])} (chunkNums={res['chunkNums']}, "
        f"combined_mlx={res['combinedTranscripts']}, music_flagged={res['musicFlagged']})"
    )


def audit_reviewed_batch(
    batch_dir: str,
    chunk_num: int | None = None,
) -> dict:
    """
    Validates reviewed_chunk_*.json against chunk_*.json for schema, exact ID ordering,
    NATO first-letter alignment, TTS symbol hygiene, and missed music clips.
    """
    if chunk_num is not None:
        chunk_nums = [int(chunk_num)]
    else:
        chunk_nums = sorted(
            int(m.group(1))
            for fname in os.listdir(batch_dir)
            if (m := re.fullmatch(r"chunk_(\d+)\.json", fname))
        )
    if not chunk_nums:
        raise FileNotFoundError(f"No chunk_*.json files found in {batch_dir}")

    errors: list[str] = []
    warnings: list[str] = []
    stats: Counter = Counter()
    all_ids: list[int] = []

    for c in chunk_nums:
        in_path = os.path.join(batch_dir, f"chunk_{c:03d}.json")
        out_path = os.path.join(batch_dir, f"reviewed_chunk_{c:03d}.json")
        if not os.path.exists(in_path):
            errors.append(f"Chunk {c:03d}: missing input {in_path}")
            continue
        if not os.path.exists(out_path):
            errors.append(f"Chunk {c:03d}: missing output {out_path}")
            continue

        with open(in_path, "r") as f:
            inp = json.load(f)
        try:
            with open(out_path, "r") as f:
                out = json.load(f)
        except Exception as e:
            errors.append(f"Chunk {c:03d}: invalid JSON ({e})")
            continue

        if not isinstance(out, list):
            errors.append(f"Chunk {c:03d}: root JSON is not a list")
            continue

        in_ids = [int(n["id"]) for n in inp]
        out_ids = [int(n["id"]) for n in out if isinstance(n, dict) and "id" in n]
        if in_ids != out_ids:
            errors.append(f"Chunk {c:03d}: ID order/count mismatch (expected {len(in_ids)}, got {len(out_ids)})")

        in_by_id = {int(n["id"]): n for n in inp}

        for item in out:
            if not isinstance(item, dict):
                errors.append(f"Chunk {c:03d}: non-object item")
                continue
            nid = item.get("id")
            if nid is not None:
                all_ids.append(int(nid))
            for req in ("id", "isDubious", "dubiousReason", "suggestedQuestion", "suggestedAnswer"):
                if req not in item:
                    errors.append(f"Chunk {c:03d} #{nid}: missing key '{req}'")

            sq = str(item.get("suggestedQuestion") or "").strip()
            sa = str(item.get("suggestedAnswer") or "").strip()
            dub = bool(item.get("isDubious"))
            dreason = str(item.get("dubiousReason") or "").strip()

            if not sq or not sa:
                errors.append(f"Chunk {c:03d} #{nid}: empty suggestedQuestion or suggestedAnswer")
            if dub and not dreason:
                errors.append(f"Chunk {c:03d} #{nid}: isDubious=true with empty dubiousReason")

            stats["total"] += 1
            if dub:
                stats["isDubious"] += 1
                if "fact-check" in dreason.lower() or "fact check" in dreason.lower():
                    stats["factChecks"] += 1
            if item.get("suggestRetire"):
                errors.append(
                    f"Chunk {c:03d} #{nid}: suggestRetire is disabled — user owns retiring notes; "
                    f"use informational flagLeech instead"
                )
            if item.get("flagLeech"):
                stats["flaggedLeeches"] += 1

            use_q = item.get("useTtsForQuestion", True)
            use_a = item.get("useTtsForAnswer", True)
            if use_q is False or use_a is False:
                stats["audioKept"] += 1

            # Validate optional single-locale-per-part tags (never mixed languages on one side)
            tagged_locale = False
            for loc_key in ("questionLocale", "answerLocale"):
                if loc_key in item:
                    norm_loc, loc_ok = normalize_note_locale(item.get(loc_key))
                    if not loc_ok:
                        errors.append(
                            f"Chunk {c:03d} #{nid}: invalid {loc_key}={item.get(loc_key)!r} "
                            f"(use one BCP-47 locale tag like 'es', 'ja', 'fr', 'de' or '' for default English; do not mix locales)"
                        )
                    elif norm_loc:
                        tagged_locale = True
            if tagged_locale:
                stats["localeTagged"] += 1

            # Validate optional dual visual + spoken TTS overrides
            q_tts_raw = item.get("questionTtsText")
            a_tts_raw = item.get("answerTtsText")
            q_tts, q_tts_ok = normalize_tts_text_override(sq, q_tts_raw)
            a_tts, a_tts_ok = normalize_tts_text_override(sa, a_tts_raw)
            if not q_tts_ok:
                errors.append(f"Chunk {c:03d} #{nid}: invalid questionTtsText (expected string or null)")
            if not a_tts_ok:
                errors.append(f"Chunk {c:03d} #{nid}: invalid answerTtsText (expected string or null)")
            if isinstance(q_tts_raw, str) and q_tts_raw.strip() and not q_tts:
                warnings.append(f"Chunk {c:03d} #{nid}: questionTtsText is identical to suggestedQuestion (leave empty)")
            if isinstance(a_tts_raw, str) and a_tts_raw.strip() and not a_tts:
                warnings.append(f"Chunk {c:03d} #{nid}: answerTtsText is identical to suggestedAnswer (leave empty)")
            if q_tts or a_tts:
                stats["dualTtsText"] += 1

            effective_tts_q = q_tts or sq
            effective_tts_a = a_tts or sa

            # Raw ALL_CAPS_UNDERSCORE check runs on the effective spoken TTS text
            # (visual side may keep raw constants when a clean spoken override is provided).
            for fn, txt in (("Q", effective_tts_q), ("A", effective_tts_a)):
                m = re.findall(r"\b[A-Z]{2,}_[A-Z0-9_]+\b", txt)
                if m:
                    errors.append(f"Chunk {c:03d} #{nid} ({fn}): raw ALL_CAPS_UNDERSCORE identifier {m}")

            # Explicit spoken TTS overrides must themselves be TTS-friendly (no raw symbol operators).
            for fn, tts_override, tts_enabled in (
                ("Q", q_tts, use_q is not False),
                ("A", a_tts, use_a is not False),
            ):
                if tts_override and tts_enabled:
                    raw_ops = RAW_TTS_OPERATOR_RE.findall(tts_override)
                    if raw_ops:
                        errors.append(
                            f"Chunk {c:03d} #{nid} ({fn}): spoken TTS override still contains raw symbol(s) {raw_ops!r}"
                        )

            if len(sq.split()) > 32:
                warnings.append(f"Chunk {c:03d} #{nid}: long question ({len(sq.split())} words)")

            src = in_by_id.get(int(nid)) if nid is not None else None
            orig_q = str((src or {}).get("questionTranscript") or "")
            if (
                any(tok in orig_q for tok in ("♪", "[Music]", "(Music)"))
                and use_q is not False
                and not item.get("notMusicConfirmed")
            ):
                errors.append(
                    f"Chunk {c:03d} #{nid}: possible music clip missing useTtsForQuestion=false "
                    f"(or notMusicConfirmed=true if incidental background music on a non-music topic)"
                )
            if (
                (src or {}).get("questionMusicConfidence") == "high"
                and use_q is not False
                and not item.get("notMusicConfirmed")
            ):
                errors.append(
                    f"Chunk {c:03d} #{nid}: SoundAnalysis detected high-confidence music in Question audio "
                    f"({(src or {}).get('questionMusicSummary', '')}); set useTtsForQuestion=false "
                    f"(or notMusicConfirmed=true if incidental background music on a non-music topic)"
                )
            if (
                (src or {}).get("answerMusicConfidence") == "high"
                and use_a is not False
                and not item.get("notMusicConfirmed")
            ):
                errors.append(
                    f"Chunk {c:03d} #{nid}: SoundAnalysis detected high-confidence music in Answer audio "
                    f"({(src or {}).get('answerMusicSummary', '')}); set useTtsForAnswer=false "
                    f"(or notMusicConfirmed=true if incidental background music on a non-music topic)"
                )

            # Reject disabled proposedSplits (user owns adding/splitting notes)
            raw_splits = item.get("proposedSplits")
            if isinstance(raw_splits, list) and any(
                isinstance(sp, dict) and (str(sp.get("question") or "").strip() or str(sp.get("answer") or "").strip())
                for sp in raw_splits
            ):
                errors.append(
                    f"Chunk {c:03d} #{nid}: proposedSplits is disabled — user owns splitting/adding notes"
                )

            # NATO first-letter check & unsolicited NATO cue guardrail
            orig_q_tokens = set(re.findall(r"[A-Za-z-]+", orig_q.lower()))
            # Spoken cues count as NATO-style requests: NATO words, "M-word" / "P phrase",
            # or a bare uppercase initials token like "SC".
            spoken_cue_letters = {
                m.group(1).lower()
                for m in re.finditer(r"\b([A-Za-z])[- ](?:word|phrase)s?\b", orig_q)
            }
            spoken_initials = {
                tok.lower() for tok in re.findall(r"\b[A-Z]{2,3}\b", orig_q)
            }
            orig_has_nato = bool(orig_q_tokens & set(NATO_LETTERS.keys())) or bool(spoken_cue_letters)
            feedback_blob = (
                str((src or {}).get("aiFeedback") or "")
                + " "
                + str((src or {}).get("aiFeedbackAudioTranscript") or "")
            ).lower()
            feedback_tokens = set(re.findall(r"[A-Za-z-]+", feedback_blob))
            feedback_requests_hint = (
                "hint" in feedback_tokens
                or "nato" in feedback_tokens
                or bool(feedback_tokens & set(NATO_LETTERS.keys()))
            )
            for m in re.finditer(r"\(Hint:\s*([^)]+)\)", sq, re.IGNORECASE):
                cue = m.group(1)
                nato = [NATO_LETTERS[w] for w in re.findall(r"[A-Za-z-]+", cue.lower()) if w in NATO_LETTERS]
                if nato:
                    hint_initials = "".join(nato)
                    spoken_initials_match = hint_initials in spoken_initials
                    if (
                        orig_q.strip()
                        and not orig_has_nato
                        and not spoken_initials_match
                        and not feedback_requests_hint
                        and (src or {}).get("source") != "antigravity-text-draft"
                    ):
                        errors.append(
                            f"Chunk {c:03d} #{nid}: unsolicited NATO hint '(Hint: {cue})' added "
                            f"(speaker did not say a NATO cue; rely on the on-demand progressive Hint button)"
                        )
                    ans_candidates = [sa]
                    if a_tts and a_tts != sa:
                        ans_candidates.append(a_tts)
                    fl = nato[0]
                    ok = False
                    for cand_ans in ans_candidates:
                        ans_words = re.findall(r"[A-Za-z0-9]+", cand_ans.lower())
                        ans_no_art = ans_words[1:] if ans_words and ans_words[0] in ("a", "an", "the") else ans_words
                        if (
                            (ans_words and ans_words[0].startswith(fl))
                            or (ans_no_art and ans_no_art[0].startswith(fl))
                            or any(w.startswith(fl) for w in ans_words)
                        ):
                            ok = True
                            break
                    if not ok:
                        errors.append(f"Chunk {c:03d} #{nid}: NATO cue '{cue}' does not match answer '{sa}'")

            # Zero answer-word / root-stem leak guardrail (for newly introduced question words)
            orig_a = str((src or {}).get("answerTranscript") or "")
            if orig_q.strip() and use_q is not False and not item.get("allowOverlapConfirmed"):
                sq_combined_no_hint = re.sub(
                    r"\(Hint:\s*[^)]+\)", "", f"{sq} {q_tts}".strip(), flags=re.IGNORECASE
                )
                sq_no_hint = re.sub(r"\(Hint:\s*[^)]+\)", "", sq, flags=re.IGNORECASE)
                # Forced-choice ("A or B") and True/False prompts legitimately contain candidate answers.
                is_forced_choice = bool(re.search(r"\bor\b", sq_combined_no_hint.lower())) or bool(
                    re.match(r"^(yes|no|true|false|both|neither)\b", sa.lower())
                )
                if not is_forced_choice:
                    _leak_stop = {
                        "the", "and", "for", "with", "that", "this", "from", "what", "which", "who",
                        "when", "where", "why", "how", "into", "onto", "over", "under", "about", "above",
                        "below", "between", "through", "during", "before", "after", "does", "did", "are",
                        "was", "were", "has", "have", "had", "not", "but", "its", "his", "her", "their",
                        "our", "your", "one", "two", "three", "four", "five", "six", "seven", "eight",
                        "nine", "ten", "first", "second", "third", "most", "more", "less", "than", "also",
                        "used", "uses", "using", "called", "known", "name", "named", "term", "word",
                        "phrase", "blank", "besides", "unlike", "rather", "instead", "make", "makes",
                        "made", "being", "been", "only", "other", "many", "some", "such", "very", "just",
                        "like", "same", "part", "form", "type", "kind", "group", "high", "long", "large",
                        "small", "great", "good", "best", "main", "major", "new", "old", "world", "time",
                        "year", "years", "life", "people", "person", "thing", "things", "place", "system",
                        "song", "band", "book", "movie", "film", "city", "state", "country", "music",
                        "show", "game", "team", "clip", "track", "rule", "rules", "mode", "class",
                        "method", "function", "file", "code", "data", "list", "value", "number",
                    } | set(NATO_LETTERS.keys())
                    _common_prefixes = {
                        "inter", "under", "over", "trans", "super", "micro", "macro", "multi", "ultra",
                        "counter", "contra", "hyper", "hydro", "neuro", "psych", "photo", "electro",
                        "thermo", "proto", "pseudo", "intro", "retro", "extra", "infra",
                    }
                    # Unicode-aware word tokens so accented words (e.g. "Münster") stay whole.
                    _word3 = r"[^\W\d_]{3,}"
                    _word4 = r"[^\W\d_]{4,}"
                    oq_words = [w for w in re.findall(_word3, orig_q.lower())]
                    oq_set = set(oq_words)
                    sq_words = [
                        w for w in re.findall(_word4, sq_combined_no_hint.lower())
                        if w not in _leak_stop and w not in oq_set
                    ]
                    # Filter out probable Whisper ASR typo repairs (close string match to an original Q token)
                    newly_added_q = [
                        w for w in dict.fromkeys(sq_words)
                        if not any(
                            difflib.SequenceMatcher(None, w, ow).ratio() >= 0.72
                            for ow in oq_words
                        )
                    ]
                    ans_content = [
                        w for w in dict.fromkeys(re.findall(_word4, f"{sa} {a_tts}".lower()))
                        if w not in _leak_stop
                    ]
                    leaks_found: list[str] = []
                    soft_leaks: list[str] = []
                    for qw in newly_added_q:
                        for aw in ans_content:
                            if qw == aw:
                                leaks_found.append(f"'{qw}'=='{aw}'")
                                break
                            if len(aw) >= 4 and len(qw) >= 5 and aw in qw:
                                leaks_found.append(f"'{qw}' contains '{aw}'")
                                break
                            if len(qw) >= 5 and len(aw) >= 5 and qw in aw:
                                leaks_found.append(f"'{qw}' in '{aw}'")
                                break
                            if (
                                len(qw) >= 6
                                and len(aw) >= 6
                                and qw[:5] == aw[:5]
                                and qw[:5] not in _common_prefixes
                            ):
                                # Shared 5-letter prefix only (e.g. sibling API names): warn, don't block.
                                soft_leaks.append(f"'{qw}'~'{aw}'")
                                break
                    if leaks_found:
                        errors.append(
                            f"Chunk {c:03d} #{nid}: answer-word/stem leak introduced into suggestedQuestion "
                            f"({', '.join(leaks_found[:3])}; remove giveaway or set allowOverlapConfirmed=true if unavoidable)"
                        )
                    if soft_leaks:
                        warnings.append(
                            f"Chunk {c:03d} #{nid}: possible answer-prefix overlap in suggestedQuestion "
                            f"({', '.join(soft_leaks[:3])}); confirm it is not a giveaway"
                        )

                # Unmentioned year/date injection & heavy question bloat warnings
                is_fact_check = "fact-check" in dreason.lower() or "fact check" in dreason.lower()
                if not is_fact_check:
                    orig_years = set(re.findall(r"\b(1[0-9]{3}|20[0-2][0-9])\b", orig_q + " " + orig_a))
                    new_years = set(re.findall(r"\b(1[0-9]{3}|20[0-2][0-9])\b", sq_no_hint)) - orig_years
                    if new_years:
                        warnings.append(
                            f"Chunk {c:03d} #{nid}: injected unmentioned year(s) {sorted(new_years)} into question"
                        )
                    oq_wc = len(re.findall(r"[A-Za-z0-9']+", orig_q))
                    sq_wc = len(re.findall(r"[A-Za-z0-9']+", sq_no_hint))
                    if oq_wc >= 4 and sq_wc >= oq_wc + 10 and sq_wc >= oq_wc * 2:
                        warnings.append(
                            f"Chunk {c:03d} #{nid}: heavy question expansion ({oq_wc} -> {sq_wc} words; keep prompts sparse)"
                        )

    if len(all_ids) != len(set(all_ids)):
        errors.append(f"Duplicate note IDs across audited chunks ({len(all_ids)} total, {len(set(all_ids))} unique)")

    return {
        "chunksAudited": len(chunk_nums),
        "total": stats["total"],
        "uniqueIds": len(set(all_ids)),
        "stats": dict(stats),
        "errors": errors,
        "warnings": warnings,
    }


def cmd_audit(args):
    batch_dir = os.path.join(REVIEWS_DIR, args.batch_id)
    res = audit_reviewed_batch(batch_dir=batch_dir, chunk_num=args.chunk)
    print(
        f"AUDIT {'PASS' if not res['errors'] else 'FAIL'} "
        f"batch={args.batch_id} chunks={res['chunksAudited']} total={res['total']} "
        f"stats={res['stats']} errors={len(res['errors'])} warnings={len(res['warnings'])}"
    )
    for w in res["warnings"][:20]:
        print("  WARN:", w)
    for e in res["errors"][:50]:
        print("  ERR:", e)
    if res["errors"]:
        sys.exit(1)


def _resolve_audio_file(fname: str | None, audio_root: str = AUDIO_ROOT) -> str | None:
    if not fname or not str(fname).strip().endswith(".m4a"):
        return None
    base = os.path.basename(str(fname).strip())
    stem = os.path.splitext(base)[0]
    try:
        bucket = f"{abs(int(stem)) % 100:02d}"
    except ValueError:
        return None
    path = os.path.join(audio_root, bucket, base)
    return path if os.path.exists(path) else None


def ensure_music_detector_binary() -> str | None:
    """
    Returns path to the compiled macOS SoundAnalysis binary (~/MemoryPrimePrivate/bin/detect_music),
    compiling scripts/detect_music.swift on demand if missing or outdated.
    Returns None gracefully on non-macOS systems or if swiftc is unavailable.
    """
    if sys.platform != "darwin":
        return None
    if not os.path.exists(MUSIC_DETECTOR_SWIFT):
        return None

    needs_build = not os.path.exists(MUSIC_DETECTOR_BIN)
    if not needs_build:
        try:
            needs_build = os.path.getmtime(MUSIC_DETECTOR_SWIFT) > os.path.getmtime(MUSIC_DETECTOR_BIN)
        except OSError:
            needs_build = True

    if needs_build:
        swiftc = shutil.which("swiftc")
        if not swiftc:
            return None
        os.makedirs(os.path.dirname(MUSIC_DETECTOR_BIN), exist_ok=True)
        tmp_bin = MUSIC_DETECTOR_BIN + ".tmp"
        proc = subprocess.run(
            [
                swiftc,
                "-O",
                "-framework",
                "SoundAnalysis",
                "-framework",
                "CoreMedia",
                MUSIC_DETECTOR_SWIFT,
                "-o",
                tmp_bin,
            ],
            capture_output=True,
            text=True,
        )
        if proc.returncode != 0:
            print(f"Warning: could not compile detect_music.swift: {proc.stderr.strip()}", file=sys.stderr)
            if os.path.exists(tmp_bin):
                os.remove(tmp_bin)
            return None
        os.replace(tmp_bin, MUSIC_DETECTOR_BIN)

    return MUSIC_DETECTOR_BIN if os.path.exists(MUSIC_DETECTOR_BIN) else None


def detect_music_for_paths(paths: list[str], max_workers: int = 8) -> dict[str, dict]:
    """
    Runs macOS SoundAnalysis across the given .m4a paths in parallel.
    Returns {path: result_dict}. Gracefully returns {} if unavailable.
    """
    unique_paths = [p for p in dict.fromkeys(paths) if p and os.path.exists(p)]
    if not unique_paths:
        return {}
    binary = ensure_music_detector_binary()
    if not binary:
        return {}

    workers = max(1, min(max_workers, len(unique_paths)))
    chunks = [unique_paths[i::workers] for i in range(workers)]

    def _run(chunk: list[str]) -> list[dict]:
        if not chunk:
            return []
        proc = subprocess.run(
            [binary],
            input="\n".join(chunk),
            text=True,
            capture_output=True,
        )
        if proc.returncode != 0 or not proc.stdout.strip():
            return []
        try:
            return json.loads(proc.stdout)
        except json.JSONDecodeError:
            return []

    out: dict[str, dict] = {}
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as ex:
        for batch_res in ex.map(_run, chunks):
            for item in batch_res:
                p = item.get("path")
                if p:
                    out[p] = item
    return out


def _format_music_summary(info: dict) -> str:
    top_labels = ",".join(str(t.get("label")) for t in (info.get("topMusic") or [])[:3])
    return (
        f"music={info.get('maxMusic', 0):.2f}, dom={info.get('musicDominantRatio', 0):.2f}, "
        f"speech={info.get('maxSpeech', 0):.2f}, vocal={info.get('maxVocalMusic', 0):.2f}, "
        f"top={top_labels}"
    )


def annotate_notes_with_music_detection(
    notes: list[dict],
    audio_root: str = AUDIO_ROOT,
    db_path: str = LOCAL_DB,
) -> int:
    """
    Scans Question & Answer .m4a files for notes using Apple SoundAnalysis and attaches
    questionMusicDetected/Confidence/Summary (and answerMusic*) whenever music/singing is detected.
    Falls back to looking up question/answer filenames in LOCAL_DB when not present on the note dict.
    Returns total number of clips flagged.
    """
    if not notes:
        return 0

    need_db_ids = [
        int(n["id"])
        for n in notes
        if "id" in n
        and not n.get("questionMusicConfidence")
        and not n.get("questionAudio")
        and not n.get("answerAudio")
    ]
    db_audio_by_id: dict[int, tuple[str | None, str | None]] = {}
    if need_db_ids and os.path.exists(db_path):
        conn = open_db_readonly(db_path)
        try:
            for chunk_start in range(0, len(need_db_ids), 500):
                sub_ids = need_db_ids[chunk_start : chunk_start + 500]
                placeholders = ",".join("?" for _ in sub_ids)
                for r in conn.execute(
                    f"SELECT _id, question, answer FROM notes WHERE _id IN ({placeholders})",
                    sub_ids,
                ).fetchall():
                    db_audio_by_id[int(r["_id"])] = (r["question"], r["answer"])
        finally:
            conn.close()

    paths: list[str] = []
    q_paths: dict[int, str] = {}
    a_paths: dict[int, str] = {}
    for idx, note in enumerate(notes):
        if note.get("questionMusicConfidence"):
            continue
        nid = int(note["id"]) if "id" in note else None
        q_fname = note.get("questionAudio") or (db_audio_by_id.get(nid, (None, None))[0] if nid is not None else None)
        a_fname = note.get("answerAudio") or (db_audio_by_id.get(nid, (None, None))[1] if nid is not None else None)
        qp = _resolve_audio_file(q_fname, audio_root=audio_root)
        if qp:
            q_paths[idx] = qp
            paths.append(qp)
        ap = _resolve_audio_file(a_fname, audio_root=audio_root)
        if ap:
            a_paths[idx] = ap
            paths.append(ap)

    if not paths:
        return 0
    results = detect_music_for_paths(paths)
    flagged = 0
    for idx, note in enumerate(notes):
        q_info = results.get(q_paths.get(idx, ""))
        if q_info and q_info.get("confidence") in ("high", "medium"):
            note["questionMusicDetected"] = True
            note["questionMusicConfidence"] = q_info["confidence"]
            note["questionMusicSummary"] = _format_music_summary(q_info)
            flagged += 1
        a_info = results.get(a_paths.get(idx, ""))
        if a_info and a_info.get("confidence") in ("high", "medium"):
            note["answerMusicDetected"] = True
            note["answerMusicConfidence"] = a_info["confidence"]
            note["answerMusicSummary"] = _format_music_summary(a_info)
            flagged += 1
    return flagged


def cmd_detect_music(args):
    db_path = os.path.expanduser(args.db) if args.db else LOCAL_DB
    conn = open_db_readonly(db_path)
    try:
        if args.ids:
            id_list = [int(x.strip()) for x in args.ids.split(",") if x.strip()]
            placeholders = ",".join("?" for _ in id_list)
            rows = conn.execute(
                f"SELECT _id, question, answer, question_transcript, answer_transcript, "
                f"ai_suggested_answer, use_tts_for_question, use_tts_for_answer "
                f"FROM notes WHERE _id IN ({placeholders}) ORDER BY _id ASC",
                id_list,
            ).fetchall()
        elif args.all_approved:
            rows = conn.execute(
                "SELECT _id, question, answer, question_transcript, answer_transcript, "
                "ai_suggested_answer, use_tts_for_question, use_tts_for_answer "
                "FROM notes WHERE ai_suggestion_status = 2 ORDER BY _id ASC"
            ).fetchall()
        else:
            raise ValueError("Provide --ids <comma-separated IDs> or --all-approved")
    finally:
        conn.close()

    paths = []
    lookup: dict[str, tuple[int, str, dict]] = {}
    for r in rows:
        rd = dict(r)
        qp = _resolve_audio_file(rd.get("question"))
        if qp:
            paths.append(qp)
            lookup[qp] = (int(rd["_id"]), "Q", rd)
        if not args.question_only:
            ap = _resolve_audio_file(rd.get("answer"))
            if ap:
                paths.append(ap)
                lookup[ap] = (int(rd["_id"]), "A", rd)

    results = detect_music_for_paths(paths)
    hits = []
    for p in paths:
        info = results.get(p)
        if not info:
            continue
        nid, side, rd = lookup[p]
        conf = info.get("confidence", "none")
        if args.ids or conf in ("high", "medium"):
            tts_flag = rd["use_tts_for_question"] if side == "Q" else rd["use_tts_for_answer"]
            hits.append((nid, side, conf, tts_flag, _format_music_summary(info), (rd.get("ai_suggested_answer") or rd.get("answer_transcript") or "")[:50]))

    print(f"Analyzed {len(paths)} clip(s) across {len(rows)} note(s); matched={len(hits)}")
    for nid, side, conf, tts_flag, summary, ans in hits:
        print(f"  #{nid} [{side}] conf={conf:6s} tts={tts_flag} ({summary}) | A: {ans}")


def cmd_to_wav(args):
    """Converts one or more notes' Q/A .m4a audio clips to 16kHz WAV under ~/MemoryPrimePrivate/tmp_wav/ for multimodal read_file listening."""
    db_path = os.path.expanduser(args.db) if args.db else LOCAL_DB
    id_list = [int(x.strip()) for x in args.ids.split(",") if x.strip()]
    if not id_list:
        raise ValueError("Provide --ids with one or more comma-separated note IDs")
    out_dir = os.path.join(PRIVATE_DATA_DIR, "tmp_wav")
    os.makedirs(out_dir, exist_ok=True)
    converter = shutil.which("afconvert") or shutil.which("ffmpeg")
    if not converter:
        raise RuntimeError("Neither afconvert nor ffmpeg found on PATH")

    conn = open_db_readonly(db_path)
    try:
        placeholders = ",".join("?" for _ in id_list)
        rows = conn.execute(
            f"SELECT _id, question, answer FROM notes WHERE _id IN ({placeholders}) ORDER BY _id ASC",
            id_list,
        ).fetchall()
    finally:
        conn.close()

    results = []
    for r in rows:
        nid = int(r["_id"])
        entry: dict = {"id": nid}
        for side, col in (("questionWav", "question"), ("answerWav", "answer")):
            if args.side != "both" and (
                (args.side == "q" and col != "question") or (args.side == "a" and col != "answer")
            ):
                continue
            src = _resolve_audio_file(r[col])
            if not src:
                entry[side] = None
                continue
            dst = os.path.join(out_dir, f"{nid}_{col[0]}.wav")
            if not os.path.exists(dst) or os.path.getmtime(src) > os.path.getmtime(dst):
                if os.path.basename(converter) == "afconvert":
                    subprocess.run(
                        [converter, "-f", "WAVE", "-d", "LEI16@16000", src, dst],
                        check=True,
                        capture_output=True,
                    )
                else:
                    subprocess.run(
                        [converter, "-y", "-i", src, "-ar", "16000", "-ac", "1", dst],
                        check=True,
                        capture_output=True,
                    )
            entry[side] = dst
        results.append(entry)
    print(json.dumps(results, indent=2))


def cmd_neighbors(args):
    db_path = os.path.expanduser(args.db) if args.db else LOCAL_DB
    conn = open_db_readonly(db_path)
    try:
        target = conn.execute(
            "SELECT _id, category, question, answer, question_transcript, answer_transcript, "
            "ai_suggested_question, ai_suggested_answer FROM notes WHERE _id = ?",
            (args.id,),
        ).fetchone()
        if not target:
            raise ValueError(f"Note ID {args.id} not found in {db_path}")
        cat = target["category"]
        w = max(1, min(int(args.window), 25))
        rows = conn.execute(
            "SELECT _id, question, answer, question_transcript, answer_transcript, "
            "ai_suggested_question, ai_suggested_answer, lapses "
            "FROM notes WHERE category = ? AND _id BETWEEN ? AND ? ORDER BY _id ASC",
            (cat, args.id - w, args.id + w),
        ).fetchall()
        out = [
            {
                "id": int(r["_id"]),
                "isTarget": int(r["_id"]) == int(args.id),
                "questionAudio": r["question"],
                "answerAudio": r["answer"],
                "questionTranscript": r["question_transcript"],
                "answerTranscript": r["answer_transcript"],
                "aiSuggestedQuestion": r["ai_suggested_question"],
                "aiSuggestedAnswer": r["ai_suggested_answer"],
                "lapses": int(r["lapses"] or 0),
            }
            for r in rows
        ]
        print(json.dumps(out, indent=2))
    finally:
        conn.close()


def main():
    parser = argparse.ArgumentParser(description="Memory Prime AI Review Export, Merge & Cumulative Report CLI")
    subparsers = parser.add_subparsers(dest="subcommand", required=True)

    exp = subparsers.add_parser("export", help="Export unreviewed notes for Antigravity review")
    exp.add_argument("--limit", type=int, default=50, help="Max notes to export (default: 50)")
    exp.add_argument("--chunk-size", type=int, default=25, help="Notes per chunk file (default: 25)")
    exp.add_argument("--order", choices=["newest", "queue"], default="newest", help="Export order: newest (_id DESC) or active review queue order")
    exp.add_argument("--max-id", type=int, default=None, help="Only export notes with _id <= max-id")
    exp.add_argument("--min-id", type=int, default=None, help="Only export notes with _id >= min-id")
    exp.add_argument("--deck", default=None, help="Filter by deck id or substring")
    exp.add_argument("--include-reviewed", action="store_true", help="Include previously reviewed notes")
    exp.add_argument("--allow-untranscribed", action="store_true", help="Include notes even if currently lacking transcripts")
    exp.add_argument("--batch-id", default=None, help="Batch folder name under reviews/")
    exp.add_argument("--transcripts-json", default=None, help="Overlay fresh transcripts JSON (e.g. mlx-whisper output)")
    exp.set_defaults(func=cmd_export)

    mrg = subparsers.add_parser("merge", help="Merge reviewed_chunk_*.json files into push JSON (auto-applies text + TTS by default)")
    mrg.add_argument("--batch-id", required=True, help="Batch folder name under reviews/")
    mrg.add_argument("--output", default=None, help="Additional explicit output JSON path")
    mrg.add_argument(
        "--model",
        default="antigravity-gemini-4-neon",
        help="Model tag stamped in ai_review_model (default: antigravity-gemini-4-neon)",
    )
    mrg.add_argument("--include-transcripts", default=None, help="Overlay fresh transcripts JSON when merging")
    mrg.add_argument(
        "--tts-all",
        action="store_true",
        help="Enable normalized TTS (status=2) on ALL merged notes, even clean ones with no rewrite",
    )
    mrg.add_argument(
        "--stage-pending",
        action="store_true",
        help="Stage revised notes as PENDING (status=1, TTS off) instead of auto-applying text + TTS",
    )
    mrg.add_argument(
        "--clear-marked",
        action="store_true",
        help="Set clearMarkedForReview=true on merged entries (use when pushing fixes for marked notes)",
    )
    mrg.add_argument(
        "--force-update",
        action="store_true",
        help="Set forceUpdate=true on merged entries (used when overwriting prior AI suggestions)",
    )
    mrg.add_argument(
        "--no-default-output",
        action="store_true",
        help="Write only <batch_dir>/push_payload.json without overwriting ~/MemoryPrimePrivate/update_transcripts.json",
    )
    mrg.set_defaults(func=cmd_merge)

    fb = subparsers.add_parser(
        "pull-feedback",
        help="Pull only the DB from Android and harvest marked notes, user edits, dismissals, and 'Why?' feedback",
    )
    fb.add_argument("--adb-serial", default=None, help="ADB device serial (required if multiple devices connected)")
    fb.add_argument(
        "--physical-only",
        action="store_true",
        help="Ignore emulator-* devices when auto-selecting an ADB device",
    )
    fb.add_argument("--db", default=None, help="Read an existing SQLite DB file instead of pulling via ADB")
    fb.add_argument("--all", action="store_true", help="Include previously harvested decisions too")
    fb.add_argument("--dry-run", action="store_true", help="Write report without updating feedback_state.json")
    fb.add_argument("--output", default=None, help="Explicit output path for the feedback JSON report")
    fb.add_argument(
        "--update-local-db",
        action="store_true",
        help="Also copy the pulled DB over ~/MemoryPrimePrivate/device_data/.../memory_droid.db",
    )
    fb.set_defaults(func=cmd_pull_feedback)

    rep = subparsers.add_parser(
        "update-report",
        help="Update cumulative_report.md with nightly stats, marked notes, feedback, and Antigravity diagnoses",
    )
    rep.add_argument("--db", default=None, help="SQLite DB to inspect (default: latest_device.db or device_data DB)")
    rep.add_argument("--run-note", default=None, help="One-line summary of this run")
    rep.add_argument("--transcribed", type=int, default=0, help="Count of notes transcribed in this run")
    rep.add_argument("--reviewed", type=int, default=0, help="Count of notes reviewed in this run")
    rep.add_argument("--auto-applied", type=int, default=0, help="Count of notes auto-applied with TTS in this run")
    rep.add_argument("--backup-path", default=None, help="Backup snapshot path recorded for this run")
    rep.add_argument("--diagnosis-json", default=None, help="JSON list of {id, diagnosis, proposedQuestion, proposedAnswer, proposedRule}")
    rep.add_argument("--splits-json", default=None, help="Deprecated: JSON list of proposed split/new cards")
    rep.add_argument("--retire-json", default=None, help="Deprecated: JSON list of low-ROI / leech retire candidates")
    rep.add_argument("--leeches-json", default=None, help="JSON list of flagged chronic leeches from mp_review.py merge (informational only)")
    rep.add_argument("--rule-proposal", action="append", default=None, help="Generic proposed docs/note_rules.md update (repeatable)")
    rep.set_defaults(func=cmd_update_report)

    clr = subparsers.add_parser(
        "clear-report",
        help="Archive cumulative_report.md and reset run log / acknowledged feedback after discussing with user",
    )
    clr.add_argument("--db", default=None, help="SQLite DB to check for any notes still marked on phone")
    clr.set_defaults(func=cmd_clear_report)

    ap = subparsers.add_parser(
        "approve-splits",
        help="Build a createNew TTS-only push JSON from proposed splits (in cumulative_state.json or --splits-json)",
    )
    ap.add_argument("--splits-json", default=None, help="Source proposed_splits.json (defaults to cumulative_state.json)")
    ap.add_argument("--indices", default=None, help="1-based comma-separated split indices to include (default: all)")
    ap.add_argument("--output", default=None, help="Output push JSON path")
    ap.add_argument("--model", default="antigravity-gemini-4-neon", help="Model tag stamped in ai_review_model")
    ap.set_defaults(func=cmd_approve_splits)

    rt = subparsers.add_parser(
        "retire-to-deck",
        help="Build a lossless moveToDeckName push JSON to move approved retire candidates to an inactive retired deck",
    )
    rt.add_argument(
        "--deck-name",
        default=DEFAULT_RETIRED_DECK_NAME,
        help=f"Target inactive deck name (default: '{DEFAULT_RETIRED_DECK_NAME}')",
    )
    rt.add_argument("--retire-json", default=None, help="Optional retire_candidates.json (defaults to cumulative_state.json)")
    rt.add_argument("--ids", default=None, help="Explicit comma-separated note IDs to move")
    rt.add_argument("--exclude-ids", default=None, help="Comma-separated note IDs to keep untouched")
    rt.add_argument("--min-lapses", type=int, default=None, help="Only include notes with at least N lapses")
    rt.add_argument("--db", default=None, help="SQLite DB path (default: latest_device.db or device_data DB)")
    rt.add_argument("--output", default=None, help="Output push JSON path")
    rt.set_defaults(func=cmd_retire_to_deck)

    st = subparsers.add_parser("status", help="Show DB and Antigravity review coverage")
    st.set_defaults(func=cmd_status)

    pw = subparsers.add_parser(
        "prepare-wave",
        help="Overlay a wave's mlx-whisper JSON onto <batch>_ids/chunk_WWW.json and split into 25-note review chunks",
    )
    pw.add_argument("--batch-id", required=True, help="Target review batch ID (without _ids suffix)")
    pw.add_argument("--wave", type=int, required=True, help="1-based wave index (e.g. 1..5)")
    pw.add_argument("--chunk-size", type=int, default=25, help="Notes per review chunk (default: 25)")
    pw.add_argument("--wave-size", type=int, default=100, help="Notes per wave IDs chunk (default: 100)")
    pw.set_defaults(func=cmd_prepare_wave)

    aud = subparsers.add_parser(
        "audit",
        help="Validate reviewed_chunk_*.json files for schema, ID order, NATO cues, music flags, and TTS hygiene",
    )
    aud.add_argument("--batch-id", required=True, help="Batch folder name under reviews/")
    aud.add_argument("--chunk", type=int, default=None, help="Optional single chunk number to audit")
    aud.set_defaults(func=cmd_audit)

    nb = subparsers.add_parser(
        "neighbors",
        help="Read-only lookup of nearby note IDs in the same deck to decode garbled recordings",
    )
    nb.add_argument("--id", type=int, required=True, help="Target note ID")
    nb.add_argument("--window", type=int, default=5, help="Number of IDs before/after target (default: 5)")
    nb.add_argument("--db", default=None, help="Optional SQLite DB path (defaults to local synced DB)")
    nb.set_defaults(func=cmd_neighbors)

    dm = subparsers.add_parser(
        "detect-music",
        help="Run local Apple SoundAnalysis music/singing detection on note .m4a clips",
    )
    dm.add_argument("--ids", default=None, help="Comma-separated note IDs to analyze (e.g. 8324,8325)")
    dm.add_argument("--all-approved", action="store_true", help="Scan all ai_suggestion_status=2 notes")
    dm.add_argument("--question-only", action="store_true", help="Only scan Question audio clips")
    dm.add_argument("--db", default=None, help="Optional SQLite DB path (defaults to local synced DB)")
    dm.set_defaults(func=cmd_detect_music)

    tw = subparsers.add_parser(
        "to-wav",
        help="Convert note Q/A .m4a clips to 16kHz WAV under ~/MemoryPrimePrivate/tmp_wav/ for audio inspection",
    )
    tw.add_argument("--ids", required=True, help="Comma-separated note IDs (e.g. 12345,12346)")
    tw.add_argument("--side", choices=["both", "q", "a"], default="both", help="Which clip(s) to convert")
    tw.add_argument("--db", default=None, help="Optional SQLite DB path (defaults to local synced DB)")
    tw.set_defaults(func=cmd_to_wav)

    args = parser.parse_args()
    try:
        args.func(args)
    except Exception as e:
        print(f"Error: {e}", file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
