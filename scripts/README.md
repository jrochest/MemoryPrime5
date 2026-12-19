# Mac Audio Transcriber & Antigravity Review Pipeline

These scripts run local backups, transcription, AI note review, and cumulative reporting on your Mac while keeping all personal data **outside this Git repository** at `~/MemoryPrimePrivate/` (override with `MP_DATA_DIR`).

## Private Data Directory

* `~/MemoryPrimePrivate/device_data/` — Pulled `memory_droid.db` and `AudioMemo/` `.m4a` files
* `~/MemoryPrimePrivate/backups/` — Dated daily SQLite DB snapshots (`pixel_memory_droid_YYYYMMDD.db`)
* `~/MemoryPrimePrivate/update_transcripts.json` — Default JSON payload pushed back to Android
* `~/MemoryPrimePrivate/reviews/` — Exported chunks, `reviewed_ids.json`, `feedback_state.json`, `cumulative_report.md`, and merged payloads from Antigravity note reviews

## Prerequisites

1. Activate the Python virtual environment from the `MemoryPrime5` root directory:
   ```bash
   source .venv/bin/activate
   ```
   `mlx-whisper` (`mlx-community/whisper-large-v3-turbo`) is used automatically on Apple Silicon (`--engine auto`), primed with software engineering terminology and the NATO phonetic alphabet (*Alpha, Bravo, ...*).
2. Optionally, if using `--gemma`, start LM Studio with `gemma-4-26b-moe` on `http://localhost:1234/v1`.

## Transcription & Sync CLI (`scripts/mac_transcriber.py`)

* **Fast incremental nightly backup & sync (physical phone only, pulls DB + only new `.m4a` clips, saves dated DB snapshot):**
  ```bash
  python3 scripts/mac_transcriber.py sync-backup [--keep-snapshots 30]
  ```
  *(Exits with code `2` and prints `DEVICE_NOT_CONNECTED` if no physical phone is plugged in.)*
* **Full pull & transcribe missing notes (newest first):**
  ```bash
  python3 scripts/mac_transcriber.py
  ```
* **Transcribe only (no ADB pull) with `mlx-whisper large-v3-turbo`:**
  ```bash
  python3 scripts/mac_transcriber.py transcribe --engine mlx --limit 50
  ```
* **Re-transcribe the 50 newest notes (protects `gemini-*` transcripts):**
  ```bash
  python3 scripts/mac_transcriber.py transcribe --engine mlx --retranscribe-recent 50
  ```
* **Push to device:**
  ```bash
  python3 scripts/mac_transcriber.py push [--physical-only] [--adb-serial <serial>] [--json <path>]
  ```

## Antigravity Note Review & Cumulative Report CLI (`scripts/mp_review.py`)

Used by `.agents/skills/review-notes/SKILL.md` (both interactively and via the nightly automation):

* **Check status:**
  ```bash
  python3 scripts/mp_review.py status
  ```
* **Harvest marked notes, user edits, dismissals, and "Why?" feedback (DB-only pull, skips audio):**
  ```bash
  python3 scripts/mp_review.py pull-feedback [--physical-only] [--adb-serial <serial>] [--db <path>] [--all] [--dry-run]
  ```
* **Export newest unreviewed notes in 25-note chunks:**
  ```bash
  python3 scripts/mp_review.py export --limit 50 --chunk-size 25 --batch-id my_batch
  ```
* **Merge reviewed chunks into a push payload (auto-applies revised text + TTS by default; keeps original `.m4a` audio):**
  ```bash
  python3 scripts/mp_review.py merge --batch-id my_batch [--tts-all] [--force-update] [--clear-marked] [--stage-pending]
  ```
* **Update the cumulative Markdown report (`~/MemoryPrimePrivate/reviews/cumulative_report.md`):**
  ```bash
  python3 scripts/mp_review.py update-report --run-note "Nightly sync" --transcribed 10 --reviewed 25 --auto-applied 18 [--leeches-json <path>]
  ```
* **Informational leech flagging & user ownership:** Automated splitting (`proposedSplits`) and retiring (`suggestRetire`) are disabled; optional `flagLeech` entries are logged in `cumulative_report.md` for user review.
* **Archive and reset the cumulative report after reviewing with Antigravity:**
  ```bash
  python3 scripts/mp_review.py clear-report
  ```
