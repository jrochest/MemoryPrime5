#!/usr/bin/env python3
import argparse
import glob
import json
import os
import platform
import shlex
import shutil
import signal
import sqlite3
import subprocess
import sys
import time
from datetime import datetime
from importlib.util import find_spec

DEFAULT_CLIP_TIMEOUT_SEC = 60


class ClipTimeoutError(TimeoutError):
    """Raised when a single audio clip exceeds the per-clip transcription timeout."""


def run_with_timeout(fn, timeout_sec: int | None):
    """Runs fn() with a POSIX SIGALRM guard when timeout_sec > 0."""
    if not timeout_sec or timeout_sec <= 0 or not hasattr(signal, "SIGALRM"):
        return fn()

    def _on_timeout(_signum, _frame):
        raise ClipTimeoutError(f"Clip transcription timed out after {timeout_sec}s")

    prev_handler = signal.getsignal(signal.SIGALRM)
    signal.signal(signal.SIGALRM, _on_timeout)
    signal.alarm(int(timeout_sec))
    try:
        return fn()
    finally:
        signal.alarm(0)
        signal.signal(signal.SIGALRM, prev_handler)


def _clear_mlx_cache():
    """Releases cached MLX Metal buffers between chunks to avoid long-run GPU stalls."""
    try:
        import mlx.core as mx

        if hasattr(mx, "clear_cache"):
            mx.clear_cache()
        elif hasattr(mx, "metal") and hasattr(mx.metal, "clear_cache"):
            mx.metal.clear_cache()
    except Exception:
        pass


def _write_json_atomic(path: str, payload):
    os.makedirs(os.path.dirname(path) or PRIVATE_DATA_DIR, exist_ok=True)
    tmp_path = f"{path}.tmp"
    with open(tmp_path, "w") as f:
        json.dump(payload, f, indent=2)
    os.replace(tmp_path, path)

APP_PACKAGE = "com.jrochest.mp.debug"
DB_NAME = "memory_droid.db"
DEVICE_DB_REL_PATH = f"files/com.md.MemoryPrime/{DB_NAME}"
PRIVATE_DATA_DIR = os.path.expanduser(os.environ.get("MP_DATA_DIR", "~/MemoryPrimePrivate"))
LOCAL_DIR = os.path.join(PRIVATE_DATA_DIR, "device_data")
AUDIO_DIR = os.path.join(LOCAL_DIR, "files", "com.md.MemoryPrime", "AudioMemo")
LOCAL_DB = os.path.join(LOCAL_DIR, "files", "com.md.MemoryPrime", DB_NAME)
BACKUPS_DIR = os.path.join(PRIVATE_DATA_DIR, "backups")
OUTPUT_JSON_NAME = "update_transcripts.json"
OUTPUT_JSON = os.path.join(PRIVATE_DATA_DIR, OUTPUT_JSON_NAME)

DEFAULT_MLX_MODEL = "mlx-community/whisper-large-v3-turbo"
DEFAULT_WHISPER_MODEL = "base"

INITIAL_PROMPT = (
    "Software engineering, computer science, Android, Kotlin, Jetpack Compose, "
    "distributed systems, algorithms, data structures, databases, SQLite, APIs, "
    "Git, Docker, Kubernetes, Linux, Gemini. Mnemonic cues using the NATO "
    "phonetic alphabet: Alpha, Bravo, Charlie, Delta, Echo, Foxtrot, Golf, "
    "Hotel, India, Juliett, Kilo, Lima, Mike, November, Oscar, Papa, Quebec, "
    "Romeo, Sierra, Tango, Uniform, Victor, Whiskey, X-ray, Yankee, Zulu."
)


def adb_prefix(adb_serial: str | None) -> str:
    if adb_serial:
        return f"adb -s {shlex.quote(adb_serial)}"
    return "adb"


def run_cmd(cmd: str):
    print(f"Running: {cmd}")
    subprocess.run(cmd, shell=True, check=True)


def list_adb_devices(physical_only: bool = False) -> list[tuple[str, str]]:
    proc = subprocess.run(["adb", "devices", "-l"], capture_output=True, text=True, check=True)
    devices = []
    for line in proc.stdout.splitlines()[1:]:
        line = line.strip()
        if not line:
            continue
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            serial = parts[0]
            if physical_only and serial.startswith("emulator-"):
                continue
            devices.append((serial, line))
    return devices


AUTHORITATIVE_DEVICE_PATH = os.path.join(PRIVATE_DATA_DIR, "authoritative_device.json")


class NonAuthoritativeDeviceError(RuntimeError):
    """Raised when a pull into private data is attempted from a non-authoritative phone."""


def load_authoritative_serial() -> str | None:
    """
    Returns the single phone serial allowed to be the source of truth for private note data,
    from $MP_AUTHORITATIVE_SERIAL or ~/MemoryPrimePrivate/authoritative_device.json (kept out of Git).
    Returns None when unconfigured (legacy single-device behavior).
    """
    env = os.environ.get("MP_AUTHORITATIVE_SERIAL", "").strip()
    if env:
        return env
    try:
        with open(AUTHORITATIVE_DEVICE_PATH, "r", encoding="utf-8") as f:
            return (json.load(f).get("serial") or "").strip() or None
    except FileNotFoundError:
        return None


def resolve_device_serial(
    adb_serial: str | None,
    physical_only: bool = False,
    require_authoritative: bool = False,
) -> str | None:
    """
    Resolves which ADB device to talk to.
    - Auto-resolve (no adb_serial) with an authoritative serial configured: returns it only if it
      is connected, ignoring every other device (test phones are never auto-selected).
    - Explicit adb_serial: returns it only if connected. With require_authoritative=True (any pull
      into private data), a non-authoritative serial raises NonAuthoritativeDeviceError.
    Returns None when the target device is not connected.
    """
    authoritative = load_authoritative_serial()
    devices = list_adb_devices(physical_only=physical_only and not adb_serial)
    connected = [s for s, _ in devices]

    if adb_serial:
        if require_authoritative and authoritative and adb_serial != authoritative:
            raise NonAuthoritativeDeviceError(
                f"NON_AUTHORITATIVE_DEVICE: refusing to pull private note data from {adb_serial}; "
                f"only the authoritative phone configured in {AUTHORITATIVE_DEVICE_PATH} may be a source."
            )
        return adb_serial if adb_serial in connected else None

    if authoritative:
        return authoritative if authoritative in connected else None

    if not devices:
        return None
    if len(devices) > 1:
        listing = "\n  ".join(desc for _, desc in devices)
        raise RuntimeError(f"Multiple ADB devices connected; pass --adb-serial <serial>:\n  {listing}")
    return devices[0][0]


def audio_rel_path(file_name: str) -> str | None:
    if not file_name or not file_name.strip():
        return None
    clean = file_name.strip()
    basename = clean.replace(".m4a", "")
    if basename.startswith("-"):
        basename = basename[1:]
    try:
        file_number = abs(int(basename))
    except ValueError:
        return None
    which_dir = file_number % 100
    return f"files/com.md.MemoryPrime/AudioMemo/{which_dir:02d}/{clean}"


def _db_history_snapshot(db_path: str) -> dict:
    """Reads lightweight review-history invariants from a SQLite Memory Prime DB."""
    conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    try:
        tables = {
            r[0]
            for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()
        }
        note_count, max_id, sum_reps = conn.execute(
            "SELECT COUNT(*), COALESCE(MAX(_id), 0), "
            "COALESCE(SUM(COALESCE(acq_reps, 0) + COALESCE(ret_reps, 0)), 0) FROM notes"
        ).fetchone()
        reps_count = (
            conn.execute("SELECT COUNT(*) FROM reps").fetchone()[0]
            if "reps" in tables
            else None
        )
        per_note = {
            int(r[0]): (
                int(r[1] or 0),
                int(r[2] or 0),
                int(r[3] or 0),
                int(r[4] or 0),
            )
            for r in conn.execute(
                "SELECT _id, acq_reps, ret_reps, lapses, last_rep FROM notes"
            ).fetchall()
        }
        return {
            "notes": int(note_count),
            "max_id": int(max_id),
            "sum_reps": int(sum_reps),
            "reps": int(reps_count) if reps_count is not None else None,
            "per_note": per_note,
        }
    finally:
        conn.close()


def verify_monotonic_history(new_db_path: str, ref_db_path: str) -> dict:
    """
    Compares a freshly pulled DB against a previous trusted snapshot to catch any
    accidental review-history regression, DB rollback, or catastrophic wipe.

    Returns a dict with counts, deltas, soft warnings, and hard errors.
    """
    ref = _db_history_snapshot(ref_db_path)
    new = _db_history_snapshot(new_db_path)

    regressed_ids = []
    for nid, (r_acq, r_ret, r_lap, r_last) in ref["per_note"].items():
        cur = new["per_note"].get(nid)
        if cur is None:
            continue
        n_acq, n_ret, n_lap, n_last = cur
        if n_acq < r_acq or n_ret < r_ret or n_lap < r_lap or n_last < r_last:
            regressed_ids.append(nid)

    errors: list[str] = []
    warnings: list[str] = []

    reps_delta = None
    if ref["reps"] is not None and new["reps"] is not None:
        reps_delta = new["reps"] - ref["reps"]
        if reps_delta < 0:
            errors.append(
                f"reps table shrank from {ref['reps']} to {new['reps']} ({reps_delta})"
            )

    if len(regressed_ids) > 2:
        sample = ", ".join(str(x) for x in regressed_ids[:5])
        errors.append(
            f"{len(regressed_ids)} surviving notes regressed in acq_reps/ret_reps/lapses/last_rep "
            f"(sample IDs: {sample})"
        )
    elif regressed_ids:
        warnings.append(
            f"{len(regressed_ids)} note(s) stepped back (likely Practice Undo; IDs: {regressed_ids})"
        )

    notes_drop = ref["notes"] - new["notes"]
    max_normal_drop = max(50, int(ref["notes"] * 0.02))
    if notes_drop > max_normal_drop:
        errors.append(
            f"notes table shrank sharply from {ref['notes']} to {new['notes']} (-{notes_drop})"
        )
    elif notes_drop > 0:
        warnings.append(f"notes count decreased by {notes_drop} (manual deletions)")

    return {
        "ref_notes": ref["notes"],
        "new_notes": new["notes"],
        "ref_reps": ref["reps"],
        "new_reps": new["reps"],
        "reps_delta": reps_delta,
        "sum_reps_delta": new["sum_reps"] - ref["sum_reps"],
        "regressed_ids": regressed_ids,
        "warnings": warnings,
        "errors": errors,
    }


def save_daily_snapshot(db_path: str, backups_dir: str, day_tag: str | None = None) -> tuple[str, bool]:
    """
    Copies db_path to backups_dir/pixel_memory_droid_<YYYYMMDD>.db unless today's snapshot
    already exists. Keeping the first snapshot of the day preserves the pre-push state when
    sync-backup is re-run to verify a push (the latest state always lives in LOCAL_DB).
    Returns (snapshot_path, created).
    """
    day_tag = day_tag or datetime.now().strftime("%Y%m%d")
    snapshot_path = os.path.join(backups_dir, f"pixel_memory_droid_{day_tag}.db")
    if os.path.exists(snapshot_path) and os.path.getsize(snapshot_path) > 0:
        return snapshot_path, False
    tmp_snap = snapshot_path + ".tmp"
    shutil.copy2(db_path, tmp_snap)
    os.replace(tmp_snap, snapshot_path)
    return snapshot_path, True


def _find_reference_backup_db() -> str | None:
    if os.path.exists(LOCAL_DB) and os.path.getsize(LOCAL_DB) > 0:
        return LOCAL_DB
    snaps = sorted(glob.glob(os.path.join(BACKUPS_DIR, "pixel_memory_droid_*.db")))
    return snaps[-1] if snaps else None


def sync_backup_from_device(
    adb_serial: str | None = None,
    keep_snapshots: int = 30,
    allow_history_drop: bool = False,
) -> int:
    """
    Fast incremental nightly sync & local backup:
    1. Pulls memory_droid.db and verifies PRAGMA integrity_check.
    2. Verifies monotonic review-history invariants against the prior local DB/snapshot.
    3. Saves a dated snapshot in ~/MemoryPrimePrivate/backups/ (pruning older ones).
    4. Pulls ONLY .m4a files referenced in the DB that are missing locally.
    Returns 0 on success, 2 if no physical device is connected.
    """
    try:
        serial = resolve_device_serial(adb_serial, physical_only=True, require_authoritative=True)
    except NonAuthoritativeDeviceError as e:
        print(str(e))
        return 3
    if not serial:
        target = adb_serial or load_authoritative_serial() or "a physical Android device"
        print(f"DEVICE_NOT_CONNECTED: {target} is not connected over ADB.")
        return 2

    os.makedirs(os.path.dirname(LOCAL_DB), exist_ok=True)
    os.makedirs(AUDIO_DIR, exist_ok=True)
    os.makedirs(BACKUPS_DIR, exist_ok=True)

    tmp_db = LOCAL_DB + ".sync.tmp"
    cmd = ["adb", "-s", serial, "exec-out", "run-as", APP_PACKAGE, "cat", DEVICE_DB_REL_PATH]
    with open(tmp_db, "wb") as out_f:
        proc = subprocess.run(cmd, stdout=out_f, stderr=subprocess.PIPE)
    if proc.returncode != 0 or not os.path.exists(tmp_db) or os.path.getsize(tmp_db) == 0:
        err = proc.stderr.decode("utf-8", errors="replace").strip()
        if os.path.exists(tmp_db):
            os.remove(tmp_db)
        raise RuntimeError(f"Failed to pull DB from {serial}: {err or f'exit {proc.returncode}'}")

    conn = sqlite3.connect(f"file:{tmp_db}?mode=ro", uri=True)
    try:
        integrity = conn.execute("PRAGMA integrity_check").fetchone()[0]
        if integrity != "ok":
            raise RuntimeError(f"Pulled DB failed integrity_check: {integrity}")
        note_count, max_id = conn.execute("SELECT COUNT(*), COALESCE(MAX(_id), 0) FROM notes").fetchone()
        tables = {
            r[0]
            for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()
        }
        reps_count = (
            conn.execute("SELECT COUNT(*) FROM reps").fetchone()[0]
            if "reps" in tables
            else None
        )
        cols = {r[1] for r in conn.execute("PRAGMA table_info(notes)").fetchall()}
        if "ai_feedback_audio" in cols:
            rows = conn.execute("SELECT question, answer, ai_feedback_audio FROM notes").fetchall()
        else:
            rows = [(q, a, None) for q, a in conn.execute("SELECT question, answer FROM notes").fetchall()]
    finally:
        conn.close()

    history_report = None
    ref_db = _find_reference_backup_db()
    if ref_db:
        history_report = verify_monotonic_history(tmp_db, ref_db)
        for warn in history_report["warnings"]:
            print(f"HISTORY_WARNING: {warn}", file=sys.stderr)
        if history_report["errors"] and not allow_history_drop:
            suspect_path = LOCAL_DB + ".suspect"
            os.replace(tmp_db, suspect_path)
            details = "; ".join(history_report["errors"])
            raise RuntimeError(
                f"HISTORY_REGRESSION_DETECTED compared to {ref_db}: {details}. "
                f"Preserved existing local DB/backups and quarantined pulled DB at {suspect_path}. "
                f"Pass --allow-history-drop only if you intentionally restored an older backup."
            )

    os.replace(tmp_db, LOCAL_DB)

    snapshot_path, _ = save_daily_snapshot(LOCAL_DB, BACKUPS_DIR)

    # Also mirror private personal note rules into backups/ if present for easy portability.
    personal_rules = os.path.join(PRIVATE_DATA_DIR, "personal_note_rules.md")
    if os.path.exists(personal_rules):
        shutil.copy2(personal_rules, os.path.join(BACKUPS_DIR, "personal_note_rules.md"))

    # Prune old daily snapshots beyond keep_snapshots.
    snapshots = sorted(glob.glob(os.path.join(BACKUPS_DIR, "pixel_memory_droid_????????.db")))
    if keep_snapshots > 0 and len(snapshots) > keep_snapshots:
        for old_snap in snapshots[: len(snapshots) - keep_snapshots]:
            try:
                os.remove(old_snap)
            except OSError:
                pass

    # Find missing local .m4a files referenced in the DB (Q, A, and voice feedback memos).
    missing_rel_paths = []
    seen_rel = set()
    for q_file, a_file, fb_file in rows:
        for fname in (q_file, a_file, fb_file):
            rel = audio_rel_path(fname)
            if not rel or rel in seen_rel:
                continue
            seen_rel.add(rel)
            local_path = os.path.join(LOCAL_DIR, rel)
            if not os.path.exists(local_path) or os.path.getsize(local_path) == 0:
                missing_rel_paths.append(rel)

    pulled_audio = 0
    still_missing = 0
    if missing_rel_paths:
        # List all audio files once on device (single fast find, avoids shell quoting pitfalls).
        find_proc = subprocess.run(
            [
                "adb",
                "-s",
                serial,
                "exec-out",
                "run-as",
                APP_PACKAGE,
                "find",
                "files/com.md.MemoryPrime/AudioMemo",
                "-type",
                "f",
            ],
            capture_output=True,
            text=True,
            check=True,
        )
        device_files = {line.strip().lstrip("./") for line in find_proc.stdout.splitlines() if line.strip()}
        existing_missing = [p for p in missing_rel_paths if p in device_files]
        still_missing = len(missing_rel_paths) - len(existing_missing)

        batch_size = 200
        for i in range(0, len(existing_missing), batch_size):
            batch = existing_missing[i : i + batch_size]
            tar_src = subprocess.Popen(
                ["adb", "-s", serial, "exec-out", "run-as", APP_PACKAGE, "tar", "cf", "-"] + batch,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )
            tar_dst = subprocess.Popen(
                ["tar", "xf", "-"],
                cwd=LOCAL_DIR,
                stdin=tar_src.stdout,
                stderr=subprocess.PIPE,
            )
            assert tar_src.stdout is not None
            tar_src.stdout.close()
            _, dst_err = tar_dst.communicate()
            _, src_err = tar_src.communicate()
            if tar_src.returncode != 0:
                raise RuntimeError(f"adb tar failed: {src_err.decode('utf-8', errors='replace').strip()}")
            if tar_dst.returncode != 0:
                raise RuntimeError(f"local tar extract failed: {dst_err.decode('utf-8', errors='replace').strip()}")
            pulled_audio += len(batch)

    reps_summary = ""
    if reps_count is not None:
        if history_report and history_report["reps_delta"] is not None:
            delta = history_report["reps_delta"]
            sign = "+" if delta >= 0 else ""
            reps_summary = f" reps={reps_count}({sign}{delta}) regressed={len(history_report['regressed_ids'])}"
        else:
            reps_summary = f" reps={reps_count}"

    print(
        f"SYNC_OK serial={serial} notes={note_count} max_id={max_id}{reps_summary} "
        f"pulled_audio={pulled_audio} missing_on_device={still_missing} snapshot={snapshot_path}"
    )
    return 0


def pull_data_from_device(adb_serial: str | None = None):
    serial = resolve_device_serial(adb_serial, physical_only=True, require_authoritative=True)
    if not serial:
        target = adb_serial or load_authoritative_serial() or "a physical Android device"
        raise RuntimeError(f"DEVICE_NOT_CONNECTED: {target} is not connected over ADB.")
    print(f"Pulling DB and audio files from {serial} into {LOCAL_DIR}...")
    os.makedirs(LOCAL_DIR, exist_ok=True)
    adb = adb_prefix(serial)
    pull_cmd = (
        f"cd {shlex.quote(LOCAL_DIR)} && "
        f"{adb} shell run-as {APP_PACKAGE} tar cf - files/com.md.MemoryPrime | tar xf -"
    )
    run_cmd(pull_cmd)
    if not os.path.exists(LOCAL_DB):
        raise FileNotFoundError(f"Failed to extract DB: {LOCAL_DB}")


def sanitize_audio_path(file_name: str) -> str:
    basename = file_name.replace(".m4a", "")
    if basename.startswith("-"):
        basename = basename[1:]
    file_number = abs(int(basename))
    which_dir = file_number % 100
    dir_str = f"{which_dir:02d}/"
    return os.path.join(AUDIO_DIR, dir_str, file_name)


def resolve_engine(requested_engine: str) -> str:
    if requested_engine == "auto":
        if platform.machine() == "arm64" and find_spec("mlx_whisper") is not None:
            return "mlx"
        if find_spec("whisper") is not None:
            return "whisper"
        raise RuntimeError(
            "Neither mlx-whisper nor openai-whisper is installed. "
            "Install with: pip install mlx-whisper (Apple Silicon) or pip install openai-whisper"
        )
    if requested_engine == "mlx":
        if find_spec("mlx_whisper") is None:
            raise RuntimeError("mlx-whisper is not installed. Run: pip install mlx-whisper")
        return "mlx"
    if requested_engine == "whisper":
        if find_spec("whisper") is None:
            raise RuntimeError("openai-whisper is not installed. Run: pip install openai-whisper")
        return "whisper"
    raise ValueError(f"Unsupported engine: {requested_engine}")


def analyze_with_gemma(client, transcript: str) -> str:
    print("Sending to Gemma 4 (26B MoE) for analysis...")
    response = client.chat.completions.create(
        model="gemma-4-26b-moe",
        messages=[
            {
                "role": "system",
                "content": (
                    "You are a helpful assistant analyzing a recorded flashcard Q&A session. "
                    "Return a polished, grammatically correct version of the transcript, "
                    "fixing any obvious verbal stumbles or hallucinated artifact words. "
                    "Preserve any NATO phonetic cues (Alpha, Bravo, etc.). "
                    "Only reply with the polished transcript."
                ),
            },
            {
                "role": "user",
                "content": f"The following is a raw audio transcript. Please refine it:\n\n{transcript}",
            },
        ],
        temperature=0.3,
    )
    return response.choices[0].message.content.strip()


def is_legacy_model(model_name: str | None) -> bool:
    m = (model_name or "").strip().lower()
    if not m:
        return True
    if "mac" in m:
        return False
    if m.startswith("gemini"):
        return False
    if "large-v3-turbo" in m:
        return False
    return True


def load_ids_file(path: str) -> list[int]:
    expanded = os.path.expanduser(path)
    with open(expanded, "r") as f:
        data = json.load(f)
    ids: list[int] = []
    if isinstance(data, list):
        for item in data:
            if isinstance(item, int):
                ids.append(item)
            elif isinstance(item, dict) and "id" in item:
                ids.append(int(item["id"]))
    return ids


def process_transcriptions(
    use_gemma: bool = False,
    update_legacy: bool = False,
    engine: str = "auto",
    model: str | None = None,
    limit: int | None = None,
    retranscribe_recent: int | None = None,
    include_gemini: bool = False,
    ids_file: str | None = None,
    output_path: str | None = None,
    write_local_db: bool = False,
    clip_timeout: int = DEFAULT_CLIP_TIMEOUT_SEC,
) -> bool:
    if not os.path.exists(LOCAL_DB):
        raise FileNotFoundError(f"Local DB not found: {LOCAL_DB}")

    resolved_engine = resolve_engine(engine)
    if resolved_engine == "mlx":
        import mlx_whisper

        resolved_model = model or DEFAULT_MLX_MODEL
        if resolved_model == DEFAULT_MLX_MODEL:
            model_tag = "mlx-whisper-large-v3-turbo-mac"
        else:
            model_tag = f"mlx-{os.path.basename(resolved_model)}-mac"
        audio_model = None
        print(f"Using mlx-whisper ({resolved_model}) with domain + NATO prompt...")
    else:
        import whisper

        resolved_model = model or DEFAULT_WHISPER_MODEL
        model_tag = f"whisper-{resolved_model}-mac"
        print(f"Loading openai-whisper model '{resolved_model}'...")
        audio_model = whisper.load_model(resolved_model)

    if use_gemma:
        if find_spec("openai") is None:
            raise RuntimeError("openai package not installed. Run: pip install openai")
        from openai import OpenAI

        client = OpenAI(base_url="http://localhost:1234/v1", api_key="lm-studio")
    else:
        client = None

    if write_local_db:
        conn = sqlite3.connect(LOCAL_DB)
    else:
        conn = sqlite3.connect(f"file:{LOCAL_DB}?mode=ro", uri=True)
    conn.row_factory = sqlite3.Row
    cursor = conn.cursor()

    note_cols = {r[1] for r in cursor.execute("PRAGMA table_info(notes)").fetchall()}
    has_audio_updated_cols = (
        "question_audio_updated_at" in note_cols
        and "answer_audio_updated_at" in note_cols
    )
    has_transcript_gen_cols = (
        "question_transcript_generated_at" in note_cols
        and "answer_transcript_generated_at" in note_cols
    )
    extra_select = ""
    if has_audio_updated_cols:
        extra_select += ", question_audio_updated_at, answer_audio_updated_at"
    if has_transcript_gen_cols:
        extra_select += ", question_transcript_generated_at, answer_transcript_generated_at"

    target_ids_list: list[int] | None = None
    if ids_file is not None:
        target_ids_list = load_ids_file(ids_file)
        if limit is not None:
            target_ids_list = target_ids_list[:limit]
        if not target_ids_list:
            print("No IDs in ids_file.")
            return False
        placeholders = ",".join("?" for _ in target_ids_list)
        cursor.execute(
            f"""
            SELECT _id, question, answer, question_transcript, answer_transcript,
                   question_transcript_model, answer_transcript_model{extra_select}
            FROM notes
            WHERE _id IN ({placeholders})
            """,
            target_ids_list,
        )
        by_id = {int(r["_id"]): r for r in cursor.fetchall()}
        notes = [by_id[i] for i in target_ids_list if i in by_id]
    elif retranscribe_recent is not None:
        effective_limit = retranscribe_recent if limit is None else min(limit, retranscribe_recent)
        cursor.execute(
            f"""
            SELECT _id, question, answer, question_transcript, answer_transcript,
                   question_transcript_model, answer_transcript_model{extra_select}
            FROM notes
            WHERE (question IS NOT NULL AND question != '')
               OR (answer IS NOT NULL AND answer != '')
            ORDER BY _id DESC
            LIMIT ?
            """,
            (effective_limit,),
        )
        notes = cursor.fetchall()
    elif update_legacy:
        effective_limit = limit if limit is not None else 15000
        cursor.execute(
            f"""
            SELECT _id, question, answer, question_transcript, answer_transcript,
                   question_transcript_model, answer_transcript_model{extra_select}
            FROM notes
            WHERE (
                question IS NOT NULL AND question != '' AND question_transcript IS NOT NULL
                AND (question_transcript_model IS NULL
                     OR (LOWER(question_transcript_model) NOT LIKE '%mac%'
                         AND LOWER(question_transcript_model) NOT LIKE 'gemini%'
                         AND LOWER(question_transcript_model) NOT LIKE '%large-v3-turbo%'))
            )
            OR (
                answer IS NOT NULL AND answer != '' AND answer_transcript IS NOT NULL
                AND (answer_transcript_model IS NULL
                     OR (LOWER(answer_transcript_model) NOT LIKE '%mac%'
                         AND LOWER(answer_transcript_model) NOT LIKE 'gemini%'
                         AND LOWER(answer_transcript_model) NOT LIKE '%large-v3-turbo%'))
            )
            ORDER BY _id DESC
            LIMIT ?
            """,
            (effective_limit,),
        )
        notes = cursor.fetchall()
    else:
        rerec_clause = ""
        if has_audio_updated_cols and has_transcript_gen_cols:
            rerec_clause = """
               OR (question IS NOT NULL AND question != '' AND COALESCE(question_audio_updated_at, 0) > COALESCE(question_transcript_generated_at, 0))
               OR (answer IS NOT NULL AND answer != '' AND COALESCE(answer_audio_updated_at, 0) > COALESCE(answer_transcript_generated_at, 0))
            """
        sql = f"""
            SELECT _id, question, answer, question_transcript, answer_transcript,
                   question_transcript_model, answer_transcript_model{extra_select}
            FROM notes
            WHERE (question IS NOT NULL AND question != '' AND (question_transcript IS NULL OR question_transcript = ''))
               OR (answer IS NOT NULL AND answer != '' AND (answer_transcript IS NULL OR answer_transcript = ''))
               {rerec_clause}
            ORDER BY _id DESC
        """
        if limit is not None:
            cursor.execute(sql + " LIMIT ?", (limit,))
        else:
            cursor.execute(sql)
        notes = cursor.fetchall()

    total_notes = len(notes)
    print(f"Found {total_notes} notes to process.")

    def transcribe_file(audio_path: str) -> str:
        def _run():
            if resolved_engine == "mlx":
                return mlx_whisper.transcribe(
                    audio_path,
                    path_or_hf_repo=resolved_model,
                    initial_prompt=INITIAL_PROMPT,
                    condition_on_previous_text=False,
                )
            return audio_model.transcribe(
                audio_path,
                initial_prompt=INITIAL_PROMPT,
                condition_on_previous_text=False,
            )

        result = run_with_timeout(_run, clip_timeout)
        return (result.get("text") or "").strip()

    final_output = os.path.expanduser(output_path) if output_path else OUTPUT_JSON
    partial_output = f"{final_output}.partial" if output_path else None
    updates = []
    resumed_ids: set[int] = set()
    if partial_output and os.path.exists(partial_output):
        try:
            with open(partial_output, "r") as f:
                loaded = json.load(f)
            if isinstance(loaded, list):
                updates = loaded
                resumed_ids = {int(u["id"]) for u in updates if isinstance(u, dict) and "id" in u}
                if resumed_ids:
                    print(
                        f"Resuming from checkpoint {partial_output}: skipping {len(resumed_ids)} already-transcribed note(s).",
                        flush=True,
                    )
        except Exception as e:
            print(f"Warning: Ignoring unreadable checkpoint {partial_output}: {e}", flush=True)

    start_time = time.time()
    interrupted = False
    newly_processed = 0

    for idx, note in enumerate(notes, 1):
        n_id = note["_id"]
        if n_id in resumed_ids:
            continue
        question = note["question"]
        answer = note["answer"]
        q_model = (note["question_transcript_model"] or "").strip()
        a_model = (note["answer_transcript_model"] or "").strip()

        update_obj = {"id": n_id}
        has_update = False
        now_ms = int(time.time() * 1000)
        percent_done = (idx / total_notes) * 100 if total_notes else 100.0
        progress_str = f"[{idx}/{total_notes} | {percent_done:.1f}%]"

        q_upd = int(note["question_audio_updated_at"] or 0) if has_audio_updated_cols else 0
        a_upd = int(note["answer_audio_updated_at"] or 0) if has_audio_updated_cols else 0
        q_gen = int(note["question_transcript_generated_at"] or 0) if has_transcript_gen_cols else 0
        a_gen = int(note["answer_transcript_generated_at"] or 0) if has_transcript_gen_cols else 0
        q_rerecorded = q_upd > 0 and q_upd > q_gen
        a_rerecorded = a_upd > 0 and a_upd > a_gen

        question_needs_update = False
        if question:
            if q_rerecorded:
                question_needs_update = True
            elif target_ids_list is not None:
                already_hq = "large-v3-turbo" in q_model.lower() or (
                    not include_gemini and q_model.lower().startswith("gemini")
                )
                question_needs_update = not note["question_transcript"] or not already_hq
            elif retranscribe_recent is not None:
                question_needs_update = include_gemini or not q_model.lower().startswith("gemini")
            elif not note["question_transcript"]:
                question_needs_update = True
            elif update_legacy and is_legacy_model(q_model):
                question_needs_update = True

        answer_needs_update = False
        if answer:
            if a_rerecorded:
                answer_needs_update = True
            elif target_ids_list is not None:
                already_hq = "large-v3-turbo" in a_model.lower() or (
                    not include_gemini and a_model.lower().startswith("gemini")
                )
                answer_needs_update = not note["answer_transcript"] or not already_hq
            elif retranscribe_recent is not None:
                answer_needs_update = include_gemini or not a_model.lower().startswith("gemini")
            elif not note["answer_transcript"]:
                answer_needs_update = True
            elif update_legacy and is_legacy_model(a_model):
                answer_needs_update = True

        try:
            if question_needs_update:
                audio_path = sanitize_audio_path(question)
                if not audio_path.endswith(".m4a"):
                    audio_path += ".m4a"
                if os.path.exists(audio_path):
                    print(f"{progress_str} Transcribing Question for Note ID {n_id}", flush=True)
                    try:
                        raw_text = transcribe_file(audio_path)
                    except ClipTimeoutError as e:
                        print(f"  [TIMEOUT Q #{n_id}]: {e} — skipping clip", flush=True)
                        raw_text = ""
                    if raw_text:
                        print(f"  [STT Q]: {raw_text}", flush=True)
                        if use_gemma:
                            final_q = analyze_with_gemma(client, raw_text)
                            final_q_model = "gemma-4-26b-moe-mac"
                            print(f"  [Gemma Q]: {final_q}", flush=True)
                        else:
                            final_q = raw_text
                            final_q_model = model_tag
                        update_obj["questionTranscript"] = final_q
                        update_obj["questionTranscriptConfidence"] = 1.0
                        update_obj["questionTranscriptModel"] = final_q_model
                        update_obj["questionTranscriptGeneratedAt"] = now_ms
                        has_update = True
                else:
                    print(f"Warning: Audio file not found: {audio_path}", flush=True)

            if answer_needs_update:
                audio_path = sanitize_audio_path(answer)
                if not audio_path.endswith(".m4a"):
                    audio_path += ".m4a"
                if os.path.exists(audio_path):
                    print(f"{progress_str} Transcribing Answer for Note ID {n_id}", flush=True)
                    try:
                        raw_text = transcribe_file(audio_path)
                    except ClipTimeoutError as e:
                        print(f"  [TIMEOUT A #{n_id}]: {e} — skipping clip", flush=True)
                        raw_text = ""
                    if raw_text:
                        print(f"  [STT A]: {raw_text}", flush=True)
                        if use_gemma:
                            final_a = analyze_with_gemma(client, raw_text)
                            final_a_model = "gemma-4-26b-moe-mac"
                            print(f"  [Gemma A]: {final_a}", flush=True)
                        else:
                            final_a = raw_text
                            final_a_model = model_tag
                        update_obj["answerTranscript"] = final_a
                        update_obj["answerTranscriptConfidence"] = 1.0
                        update_obj["answerTranscriptModel"] = final_a_model
                        update_obj["answerTranscriptGeneratedAt"] = now_ms
                        has_update = True
                else:
                    print(f"Warning: Audio file not found: {audio_path}", flush=True)
        except KeyboardInterrupt:
            print("\nReceived stop signal! Saving progress so far...", flush=True)
            interrupted = True
            if has_update:
                updates.append(update_obj)
            if partial_output and updates:
                _write_json_atomic(partial_output, updates)
            break

        if has_update:
            updates.append(update_obj)
            newly_processed += 1
            if write_local_db:
                if "questionTranscript" in update_obj:
                    conn.execute(
                        """
                        UPDATE notes
                        SET question_transcript = ?,
                            question_transcript_confidence = ?,
                            question_transcript_model = ?,
                            question_transcript_generated_at = ?
                        WHERE _id = ?
                        """,
                        (
                            update_obj["questionTranscript"],
                            update_obj["questionTranscriptConfidence"],
                            update_obj["questionTranscriptModel"],
                            update_obj["questionTranscriptGeneratedAt"],
                            n_id,
                        ),
                    )
                if "answerTranscript" in update_obj:
                    conn.execute(
                        """
                        UPDATE notes
                        SET answer_transcript = ?,
                            answer_transcript_confidence = ?,
                            answer_transcript_model = ?,
                            answer_transcript_generated_at = ?
                        WHERE _id = ?
                        """,
                        (
                            update_obj["answerTranscript"],
                            update_obj["answerTranscriptConfidence"],
                            update_obj["answerTranscriptModel"],
                            update_obj["answerTranscriptGeneratedAt"],
                            n_id,
                        ),
                    )
            if newly_processed % 20 == 0:
                if resolved_engine == "mlx":
                    _clear_mlx_cache()
                if partial_output:
                    _write_json_atomic(partial_output, updates)

    if write_local_db and updates:
        conn.commit()
    conn.close()

    elapsed = time.time() - start_time
    if interrupted:
        print(f"Interrupted after saving {len(updates)} update(s) to checkpoint {partial_output or final_output} in {elapsed:.1f}s.", flush=True)
        return False

    if updates:
        _write_json_atomic(final_output, updates)
        if partial_output and os.path.exists(partial_output):
            os.remove(partial_output)
        print(f"Saved {len(updates)} updates to {final_output} in {elapsed:.1f}s.", flush=True)
        return True

    print(f"No transcripts generated (elapsed {elapsed:.1f}s).", flush=True)
    return False


IMPORT_LOG_TAG = "TranscriptImport"
IMPORT_OK_MARKER = "Successfully updated"
IMPORT_FAIL_MARKERS = ("Error parsing or importing", "File does not exist", "No filePath provided")


def classify_import_log(lines: list[str]) -> tuple[str, str]:
    """Returns ("ok" | "failed" | "pending", matching_line) from TranscriptImportReceiver logcat lines."""
    for line in reversed(lines):
        text = line.strip()
        if IMPORT_OK_MARKER in text:
            return "ok", text
        if any(marker in text for marker in IMPORT_FAIL_MARKERS):
            return "failed", text
    return "pending", ""


def _device_epoch_seconds(serial: str | None) -> int | None:
    cmd = ["adb"] + (["-s", serial] if serial else []) + ["shell", "date", "+%s"]
    proc = subprocess.run(cmd, capture_output=True, text=True)
    try:
        return int(proc.stdout.strip())
    except ValueError:
        return None


def await_import_result(serial: str | None, since_epoch: int | None, timeout_sec: float = 30.0) -> str:
    """
    The import broadcast returns before the receiver's background coroutine finishes, so poll
    logcat for its final result line. Raises on a logged failure; returns "ok" or "unconfirmed".
    """
    if since_epoch is None:
        print("IMPORT_UNCONFIRMED: could not read device clock to scope logcat.", file=sys.stderr)
        return "unconfirmed"
    cmd = ["adb"] + (["-s", serial] if serial else []) + [
        "logcat", "-d", "-v", "raw", "-T", f"{since_epoch}.000", "-s", IMPORT_LOG_TAG,
    ]
    deadline = time.time() + timeout_sec
    while True:
        proc = subprocess.run(cmd, capture_output=True, text=True)
        status, line = classify_import_log(proc.stdout.splitlines())
        if status == "ok":
            print(f"IMPORT_OK: {line}")
            return "ok"
        if status == "failed":
            raise RuntimeError(f"IMPORT_FAILED on device: {line}")
        if time.time() >= deadline:
            print(
                f"IMPORT_UNCONFIRMED: no {IMPORT_LOG_TAG} result in logcat after {timeout_sec:.0f}s.",
                file=sys.stderr,
            )
            return "unconfirmed"
        time.sleep(0.5)


def push_and_trigger(
    json_path: str | None = None,
    adb_serial: str | None = None,
    physical_only: bool = False,
):
    source_json = os.path.expanduser(json_path) if json_path else OUTPUT_JSON
    if not os.path.exists(source_json):
        raise FileNotFoundError(f"Transcript JSON not found: {source_json}")

    resolved_serial = resolve_device_serial(adb_serial, physical_only=physical_only)
    if not resolved_serial:
        target = adb_serial or load_authoritative_serial() or "an Android device"
        raise RuntimeError(f"DEVICE_NOT_CONNECTED: {target} is not connected over ADB.")
    adb = adb_prefix(resolved_serial)
    print(f"Pushing {source_json} directly to app's secure internal storage...")
    tmp_path = f"/data/local/tmp/{OUTPUT_JSON_NAME}"
    internal_dir = f"/data/user/0/{APP_PACKAGE}/files"
    internal_path = f"{internal_dir}/{OUTPUT_JSON_NAME}"

    run_cmd(f"{adb} push {shlex.quote(source_json)} {tmp_path}")
    run_cmd(f"{adb} shell run-as {APP_PACKAGE} mkdir -p {internal_dir}")
    run_cmd(f"{adb} shell \"cat {tmp_path} | run-as {APP_PACKAGE} sh -c 'cat > {internal_path}'\"")
    run_cmd(f"{adb} shell rm {tmp_path}")

    print("Triggering Android intent to ingest transcripts/AI reviews...")
    # Back off 1s so device/host clock granularity can't hide the receiver's log line.
    since_epoch = _device_epoch_seconds(resolved_serial)
    if since_epoch is not None:
        since_epoch -= 1
    intent_cmd = (
        f'{adb} shell am broadcast -p {APP_PACKAGE} '
        f'-a com.md.IMPORT_TRANSCRIPTS --es filePath "{internal_path}"'
    )
    run_cmd(intent_cmd)
    await_import_result(resolved_serial, since_epoch)
    print("Done!")


def transcribe_feedback_audio(
    engine: str = "auto",
    model: str | None = None,
    output_path: str | None = None,
):
    """
    Transcribes any recorded user voice-feedback .m4a memos (notes.ai_feedback_audio)
    that don't yet have a transcript, caches them in ~/MemoryPrimePrivate/reviews/feedback_audio_transcripts.json,
    and optionally writes an ADB push payload JSON containing aiFeedbackAudioTranscript updates.
    """
    if not os.path.exists(LOCAL_DB):
        raise FileNotFoundError(f"Local DB not found: {LOCAL_DB}")

    conn = sqlite3.connect(f"file:{LOCAL_DB}?mode=ro", uri=True)
    conn.row_factory = sqlite3.Row
    cols = {r[1] for r in conn.execute("PRAGMA table_info(notes)").fetchall()}
    if "ai_feedback_audio" not in cols:
        conn.close()
        print("DB has no ai_feedback_audio column yet (pre-v34); nothing to transcribe.")
        return False

    has_trans_col = "ai_feedback_audio_transcript" in cols
    select_sql = (
        "SELECT _id, ai_feedback_audio, ai_feedback_audio_transcript FROM notes "
        if has_trans_col
        else "SELECT _id, ai_feedback_audio, '' AS ai_feedback_audio_transcript FROM notes "
    ) + "WHERE ai_feedback_audio IS NOT NULL AND TRIM(ai_feedback_audio) != '' ORDER BY _id DESC"
    rows = conn.execute(select_sql).fetchall()
    conn.close()

    cache_path = os.path.join(PRIVATE_DATA_DIR, "reviews", "feedback_audio_transcripts.json")
    os.makedirs(os.path.dirname(cache_path), exist_ok=True)
    cache: dict[str, str] = {}
    if os.path.exists(cache_path):
        try:
            with open(cache_path, "r") as f:
                loaded = json.load(f)
            if isinstance(loaded, dict):
                cache = loaded
        except Exception:
            cache = {}

    todo = []
    for r in rows:
        fname = (r["ai_feedback_audio"] or "").strip()
        existing = (r["ai_feedback_audio_transcript"] or "").strip()
        if not fname:
            continue
        if existing:
            cache[fname] = existing
            continue
        if fname in cache and cache[fname].strip():
            todo.append((int(r["_id"]), fname, cache[fname].strip(), False))
        else:
            try:
                path = sanitize_audio_path(fname)
            except Exception:
                path = None
            if path and os.path.exists(path):
                todo.append((int(r["_id"]), fname, path, True))
            else:
                print(f"Skipping note #{r['_id']} feedback audio '{fname}': file not synced yet.")

    need_whisper = [x for x in todo if x[3]]
    if need_whisper:
        resolved_engine = resolve_engine(engine)
        if resolved_engine == "mlx":
            import mlx_whisper
            resolved_model = model or DEFAULT_MLX_MODEL
            print(f"Transcribing {len(need_whisper)} voice feedback memo(s) via mlx-whisper ({resolved_model})...")
            audio_model = None
        else:
            import whisper
            resolved_model = model or DEFAULT_WHISPER_MODEL
            print(f"Transcribing {len(need_whisper)} voice feedback memo(s) via whisper ({resolved_model})...")
            audio_model = whisper.load_model(resolved_model)

        for nid, fname, path, _ in need_whisper:
            if resolved_engine == "mlx":
                res = mlx_whisper.transcribe(
                    path,
                    path_or_hf_repo=resolved_model,
                    initial_prompt=INITIAL_PROMPT,
                    condition_on_previous_text=False,
                )
            else:
                res = audio_model.transcribe(
                    path,
                    initial_prompt=INITIAL_PROMPT,
                    condition_on_previous_text=False,
                )
            text = (res.get("text") or "").strip()
            print(f"  [Feedback #{nid} | {fname}]: {text}")
            if text:
                cache[fname] = text

    with open(cache_path, "w") as f:
        json.dump(cache, f, indent=2, sort_keys=True)

    push_updates = []
    for r in rows:
        fname = (r["ai_feedback_audio"] or "").strip()
        existing = (r["ai_feedback_audio_transcript"] or "").strip()
        transcript = cache.get(fname, "").strip()
        if transcript and transcript != existing:
            push_updates.append({"id": int(r["_id"]), "aiFeedbackAudioTranscript": transcript})

    if output_path and push_updates:
        out_p = os.path.expanduser(output_path)
        os.makedirs(os.path.dirname(out_p) or ".", exist_ok=True)
        with open(out_p, "w") as f:
            json.dump(push_updates, f, indent=2)
        print(f"Wrote {len(push_updates)} feedback transcript update(s) to {out_p}")
    elif output_path:
        print(f"No new feedback transcripts to push ({len(cache)} cached); left {output_path} untouched.")
    else:
        print(f"Feedback audio cache updated ({len(cache)} total cached) at {cache_path}")
    return bool(push_updates)


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Memory Prime Mac Transcription & Sync CLI")
    parser.add_argument(
        "command",
        nargs="?",
        choices=["pull", "sync-backup", "transcribe", "transcribe-feedback", "update-legacy", "push", "all"],
        help="Pipeline command (default: pull then transcribe)",
    )
    parser.add_argument(
        "--keep-snapshots",
        type=int,
        default=30,
        help="Daily DB snapshots to retain during sync-backup (default: 30)",
    )
    parser.add_argument(
        "--allow-history-drop",
        action="store_true",
        help="Allow sync-backup even if monotonic review-history invariants detect a drop",
    )
    parser.add_argument("--gemma", action="store_true", help="Refine transcripts via LM Studio gemma-4-26b-moe")
    parser.add_argument(
        "--engine",
        choices=["auto", "mlx", "whisper"],
        default="auto",
        help="Transcription engine (default: auto -> mlx-whisper on Apple Silicon)",
    )
    parser.add_argument("--model", default=None, help="Override whisper/mlx model name")
    parser.add_argument("--limit", type=int, default=None, help="Maximum number of notes to transcribe")
    parser.add_argument(
        "--newest-first",
        action="store_true",
        help="Process newest notes first (enabled by default)",
    )
    parser.add_argument(
        "--retranscribe-recent",
        type=int,
        default=None,
        help="Re-transcribe the N newest notes that have audio",
    )
    parser.add_argument(
        "--include-gemini",
        action="store_true",
        help="Allow --retranscribe-recent or --ids-file to overwrite gemini-* transcripts",
    )
    parser.add_argument(
        "--ids-file",
        default=None,
        help="JSON file of note IDs (or chunk objects) to transcribe/upgrade to mlx-whisper large-v3-turbo",
    )
    parser.add_argument("--adb-serial", default=None, help="Specific ADB device serial (e.g. emulator-5554)")
    parser.add_argument(
        "--physical-only",
        action="store_true",
        help="Ignore emulator-* devices when auto-selecting an ADB device",
    )
    parser.add_argument("--json", default=None, help="Custom JSON file path for push")
    parser.add_argument("--output", default=None, help="Custom JSON output path for transcribe")
    parser.add_argument(
        "--write-local-db",
        action="store_true",
        help="Write generated transcripts back into local memory_droid.db as well",
    )
    parser.add_argument(
        "--clip-timeout",
        type=int,
        default=DEFAULT_CLIP_TIMEOUT_SEC,
        help=f"Max seconds per audio clip before skipping (default: {DEFAULT_CLIP_TIMEOUT_SEC}; 0 disables)",
    )
    return parser


def main():
    parser = build_arg_parser()
    args = parser.parse_args()
    cmd = args.command

    try:
        if cmd == "pull":
            pull_data_from_device(args.adb_serial)
        elif cmd == "sync-backup":
            rc = sync_backup_from_device(
                adb_serial=args.adb_serial,
                keep_snapshots=args.keep_snapshots,
                allow_history_drop=args.allow_history_drop,
            )
            sys.exit(rc)
        elif cmd == "transcribe":
            process_transcriptions(
                use_gemma=args.gemma,
                update_legacy=False,
                engine=args.engine,
                model=args.model,
                limit=args.limit,
                retranscribe_recent=args.retranscribe_recent,
                include_gemini=args.include_gemini,
                ids_file=args.ids_file,
                output_path=args.output,
                write_local_db=args.write_local_db,
                clip_timeout=args.clip_timeout,
            )
        elif cmd == "transcribe-feedback":
            transcribe_feedback_audio(
                engine=args.engine,
                model=args.model,
                output_path=args.output,
            )
        elif cmd == "update-legacy":
            pull_data_from_device(args.adb_serial)
            if process_transcriptions(
                use_gemma=args.gemma,
                update_legacy=True,
                engine=args.engine,
                model=args.model,
                limit=args.limit,
                output_path=args.output,
                write_local_db=args.write_local_db,
                clip_timeout=args.clip_timeout,
            ):
                push_and_trigger(json_path=args.output, adb_serial=args.adb_serial)
        elif cmd == "push":
            push_and_trigger(
                json_path=args.json,
                adb_serial=args.adb_serial,
                physical_only=args.physical_only,
            )
        elif cmd == "all":
            pull_data_from_device(args.adb_serial)
            if process_transcriptions(
                use_gemma=args.gemma,
                update_legacy=False,
                engine=args.engine,
                model=args.model,
                limit=args.limit,
                retranscribe_recent=args.retranscribe_recent,
                include_gemini=args.include_gemini,
                output_path=args.output,
                write_local_db=args.write_local_db,
                clip_timeout=args.clip_timeout,
            ):
                push_and_trigger(json_path=args.output, adb_serial=args.adb_serial)
        else:
            pull_data_from_device(args.adb_serial)
            process_transcriptions(
                use_gemma=args.gemma,
                update_legacy=False,
                engine=args.engine,
                model=args.model,
                limit=args.limit,
                retranscribe_recent=args.retranscribe_recent,
                include_gemini=args.include_gemini,
                output_path=args.output,
                write_local_db=args.write_local_db,
                clip_timeout=args.clip_timeout,
            )
            print("\nTranscription complete! Reconnect your device and run `python3 scripts/mac_transcriber.py push` to sync.")
    except Exception as e:
        print(f"Pipeline failed: {e}", file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
