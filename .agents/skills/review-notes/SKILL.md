---
name: review-notes
description: Review Memory Prime flashcards in ~/MemoryPrimePrivate against docs/note_rules.md, run local incremental backups and mlx-whisper transcription, auto-apply revised transcripts + TTS to Android via ADB, and maintain a cumulative report of marked notes and user feedback. Use when the user asks to "review the next N notes", "review my marked notes", "show the cumulative report", or during the nightly Memory Prime sync automation.
---

# Memory Prime Note Review Workflow (`review-notes`)

Use this skill for both:
- **Nightly unattended sync** (when the user plugs their Pixel into this Mac overnight): local incremental backup → `mlx-whisper` transcription → auto-apply clean transcripts, fact-checks, light clarifications, and TTS → accumulate marked notes, feedback, and optional informational leech flags into `~/MemoryPrimePrivate/reviews/cumulative_report.md`.
- **Interactive review & rule iteration** (when the user sits down every few days to discuss marked notes, edits, and `docs/note_rules.md` tweaks).

## Critical Privacy Rule
- **NEVER** copy personal transcripts, flashcard text, real note IDs, or `~/MemoryPrimePrivate/` files into the `MemoryPrime5` git repository.
- All exported chunks, `reviewed_chunk_*.json` files, transcripts, backups, `push_payload.json`, and `cumulative_report.md` must remain strictly under `~/MemoryPrimePrivate/` (or `$MP_DATA_DIR`).
- When updating `docs/note_rules.md`, `GeminiConfigStore.kt`, or this skill based on user feedback, **always reword examples generically**.

## Authoritative Phone Guard
- Only ONE phone is the source of truth for private note data, configured privately in `~/MemoryPrimePrivate/authoritative_device.json` (never commit the serial to Git).
- `sync-backup`, `pull`, and `mp_review.py pull-feedback` refuse to pull from any other device (exit `3` / `NON_AUTHORITATIVE_DEVICE`), and auto-resolved commands (no `--adb-serial`, including `--physical-only` pushes) silently ignore test phones and report `DEVICE_NOT_CONNECTED` instead.
- Test phones may only receive explicit `push --adb-serial <test-serial>` payloads; they are never pulled from.

## Mode A: Nightly Unattended Sync & Auto-Apply

1. **Incremental Sync & Local Backup (Physical Phone Only)**
   ```bash
   python3 scripts/mac_transcriber.py sync-backup
   ```
   - Pulls `memory_droid.db` (verified with `PRAGMA integrity_check` and monotonic review-history invariants: `reps` table never shrinks and surviving note history cannot regress), saves a daily snapshot to `~/MemoryPrimePrivate/backups/pixel_memory_droid_YYYYMMDD.db` (keeping 30 days), and incrementally pulls only new `.m4a` clips (Q, A, and `ai_feedback_audio`).
   - If the phone is **not** plugged in tonight, `sync-backup` prints `DEVICE_NOT_CONNECTED` and exits with code `2`. Record a skipped run and stop cleanly:
     ```bash
     python3 scripts/mp_review.py update-report --run-note "Phone not plugged in tonight — skipped."
     ```

2. **Load Encoding Rules (Public + Private)**
   Read **both** `docs/note_rules.md` (general audio-first transcription & fact-check rules) **and**, if present, `~/MemoryPrimePrivate/personal_note_rules.md` (personal preferences) before evaluating any notes:
   - **Ownership boundary (critical):** The **user** owns adding/splitting new notes and retiring/removing notes. **Never** emit `proposedSplits` or `suggestRetire`, and **never** move notes between decks or strip items out of the user's answers.
   - **High-Quality Clean Verbatim Transcripts + Sparse Clarifications Only (Zero Leaks/Bloat):** Fix Whisper mishearings (cross-check audio via `mp_review.py to-wav` + `read_file` when garbled), remove verbal stumbles/filler/repeats, fix punctuation/capitalization, and add slight clarifications or concise 2–3 word domain prefixes (from session/cluster context) only when genuinely helpful. Stay close to the speaker's original length. **Zero answer/stem leaks** (never introduce a word or root from `suggestedAnswer` into `suggestedQuestion` unless spoken), **zero unfamiliar jargon or unrequested years/trivia**, and **no trivia-clue collapse** (even on high-lapse leeches). Do **not** rewrite cards wholesale, alter Yes/No answers into different questions/answers, invent multiple-choice brackets on ordinary conceptual cards, or change the user's answer. However, for **statistical percentages or numerical magnitudes** where open-ended recall feels ambiguous in audio, prefer a 3-option order-of-magnitude or bracketed multiple-choice prompt over both a 50/50 binary guess and a completely unconstrained number prompt.
   - **Acronyms & Multi-Item Answers As Spoken:** Preserve acronyms, expansions, and multi-item answers faithfully as the user spoke them. Do not force acronym-only answers, do not add unrequested acronym expansions (e.g., *MRSA* stays *MRSA*), and do not drop items from lists.
   - **Rigorous Fact-Checking:** Verify uncertain factual claims via `search_web` (prefixing `"Fact-check: ..."` in `dubiousReason` when correcting errors, myths, wrong attributions, or inverted cause-and-effect so *"X caused risk Y"* is never inverted into *"risk Y required X"*). Never fabricate or overwrite private personal facts. If the user questions an internal/proprietary work fact, tag it **`Verify at work`** in the report rather than guessing from public sources.
   - **NATO Phonetic Mnemonics & Hint Scope:** Preserve spoken NATO first-letter cues (`(Hint: Alpha, Bravo)`) and exact hint scope (`"Tango phrase"` → `(Hint: Tango phrase)`, `"Either Sierra or Lima"` → `(Hint: Sierra or Lima)`, blanks only if explicitly spoken). When a single-letter NATO cue collides with an obvious synonym or sibling concept in the same domain, explicitly exclude the colliding word (`"besides X"` / `"not X"`) in the question. **Never add unsolicited letter/NATO hints** (not even on high-lapse leeches — rely on the app's on-demand progressive Hint button).
   - **Session & ID-Cluster Context:** Inspect each note's `"sessionContext"` (same-session ±45m and ±5 ID neighbors in the same deck) to disambiguate Whisper mishearings and infer topic/library context without inventing unsupported facts.
   - **Informational Leech Flagging (Optional Awareness Only):** For high-lapse non-personal cards (`lapses >= 4`), focus first on fixing any transcription errors or missing disambiguating context; you may optionally set `"flagLeech": true` + `"leechReason": "..."` so the user sees it in the cumulative report and can decide what to do. **Never** flag personal/family cards or move/retire anything automatically.
   - **`[Ambiguous]` Feedback:** When a marked note carries `[Ambiguous]`, add brief clarifying context or contrast without changing the user's target answer. (Practice mode's on-demand Hint button generates progressive initials dynamically from the answer text, so do not author separate `ai_hint` text.)
   - **Automatic Music Detection, Per-Part TTS Locales & Dual Visual + Spoken TTS Hygiene:** `mp_review.py prepare-wave` / `export` automatically run Apple's local `SoundAnalysis` music detector (`scripts/detect_music.swift`) on every `.m4a` clip and stamp `"questionMusicDetected"` / `"questionMusicConfidence"` (`"high"` / `"medium"`) into each chunk. **Only preserve original audio for music when music/song/melody recognition is the actual focus of the card** (typically naming a song and/or artist, or a sung/hummed melody) by setting `"useTtsForQuestion": false` (or `"useTtsForAnswer": false`). **Do NOT keep original audio for incidental background music** (e.g., gym/treadmill or background radio/TV on a non-music topic) — verify if unsure, keep clean TTS enabled, and set `"notMusicConfirmed": true` so `mp_review.py audit` and `merge` do not force original audio back on. **Foreign-language sides & per-part TTS locales (`questionLocale` / `answerLocale`):** Each note part (Question or Answer) supports **at most one** BCP-47 locale tag (e.g., `"es"`, `"ja"`, `"fr"`, `"de"`; blank/`""` for English — never mix two languages on one side). When an entire Question or Answer side is in a single non-English language and doesn't rely on preserving a specific native/other voice recording, tag it with `"questionLocale"` / `"answerLocale"` and keep TTS enabled so Android's 3-slot lazy TTS pool (English + sticky lazy Spanish + ephemeral lazy 3rd locale) pronounces it natively. Still keep original audio (`"useTtsForQuestion": false` / `"useTtsForAnswer": false`) for other/native voice recordings worth preserving, mixed-language pronunciation clips, sound effects, pronunciation contrasts, or unrecoverable audio. **Dual visual + spoken TTS (`questionTtsText` / `answerTtsText`):** When a side contains code symbols, operators, shortcuts, or raw `ALL_CAPS_UNDERSCORE` identifiers that TTS swallows/mangles (e.g., `!!`, `string | number`, `as View?`, `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK`), keep the crisp visual notation in `suggestedQuestion`/`suggestedAnswer` and put the TTS-friendly spoken form in `questionTtsText`/`answerTtsText` (e.g., `"Exclamation point, exclamation point."`, `"string pipe number."`, `"as View, question mark."`, `"AudioFocus loss transient can duck."`); omit for ordinary speakable prose, and never leave raw `ALL_CAPS_UNDERSCORE` or swallowed operators in the effective spoken TTS text.

3. **Transcribe Voice Feedback Memos (`mlx-whisper large-v3-turbo`) & Auto-Act on Clear Feedback**
   ```bash
   /Users/jacobrochester/StudioProjects/MemoryPrime5/.venv/bin/python3 /Users/jacobrochester/StudioProjects/MemoryPrime5/scripts/mac_transcriber.py transcribe-feedback --engine mlx --output ~/MemoryPrimePrivate/reviews/feedback_audio_push.json
   ```
   - `transcribe-feedback` transcribes any voice feedback `.m4a` clips recorded via **Mark → Voice note** (stored in `notes.ai_feedback_audio`, synced automatically by `sync-backup`), caches transcripts locally, and writes `aiFeedbackAudioTranscript` updates to `feedback_audio_push.json`. If `feedback_audio_push.json` was written/updated, push it right away so voice-memo transcripts appear in AI Notes on the phone:
     ```bash
     python3 /Users/jacobrochester/StudioProjects/MemoryPrime5/scripts/mac_transcriber.py push --physical-only --json ~/MemoryPrimePrivate/reviews/feedback_audio_push.json
     ```
   - **Push any staged interactive fix payload** (if e.g. `~/MemoryPrimePrivate/reviews/pixel_fix_pending.json` exists from an unplugged interactive review, push it via `mac_transcriber.py push --physical-only`, verify via `sync-backup`, and archive/rename it so it isn't re-pushed).
   - **Act directly on clear voice/text feedback on active marked notes:** After harvesting marked notes (`mp_review.py pull-feedback`), inspect any active marked note carrying a voice feedback transcript (`ai_feedback_audio_transcript`) or `'Why?'` text note (`ai_feedback`). Whenever the user's request is clear and unambiguous (e.g., changing a target term/answer, adding `"besides X"` or a NATO hint, switching a statistical card to multiple choice, or toggling TTS/original audio), **apply the fix immediately** via a targeted JSON payload (`"forceUpdate": true, "clearMarkedForReview": true`), push it to the physical phone, verify with `sync-backup`, and log what was auto-applied. Only leave a marked note open in `action_report.md` when the feedback is ambiguous, asks to **`Verify at work`** (internal/proprietary fact), or proposes a general rule change.

4. **Pipelined 500-Note Queue Export, `mlx-whisper` Transcription & Parallel `run_workflow` Review (5 Waves × 100 Notes)**
   - Export up to **500** unreviewed notes in **active review-queue order** (`--order queue` puts brand-new `grade < 2` acquisition cards first, followed by overdue cards in practice order across active decks) into 100-note wave files:
     ```bash
     python3 /Users/jacobrochester/StudioProjects/MemoryPrime5/scripts/mp_review.py export \
       --order queue --limit 500 --chunk-size 100 --allow-untranscribed \
       --batch-id nightly_<YYYYMMDD>_ids
     ```
     - If 0 notes are exported, skip directly to Step 5.
   - Let `num_waves` be the number of `chunk_00W.json` files produced under `~/MemoryPrimePrivate/reviews/nightly_<YYYYMMDD>_ids/` (typically 5 for 500 notes).
   - **Start Wave 1 `mlx-whisper` transcription** (local Apple Silicon, 0 LLM quota):
     ```bash
     /Users/jacobrochester/StudioProjects/MemoryPrime5/.venv/bin/python3 /Users/jacobrochester/StudioProjects/MemoryPrime5/scripts/mac_transcriber.py transcribe \
       --engine mlx \
       --ids-file ~/MemoryPrimePrivate/reviews/nightly_<YYYYMMDD>_ids/chunk_001.json \
       --output ~/MemoryPrimePrivate/reviews/nightly_<YYYYMMDD>_mlx_w1.json
     ```
   - **Pipeline waves `w = 1..num_waves`:** As soon as Wave `w`'s `mlx-whisper` transcription completes:
     1. Overlay fresh transcripts and split Wave `w` into 25-note review chunks (also updating `nightly_<YYYYMMDD>_mlx_all.json` and `manifest.json`):
        ```bash
        python3 /Users/jacobrochester/StudioProjects/MemoryPrime5/scripts/mp_review.py prepare-wave --batch-id nightly_<YYYYMMDD> --wave <w>
        ```
     2. If `w < num_waves`, immediately launch Wave `w+1` `mlx-whisper` transcription in the background (`chunk_{w+1:03d}.json` → `nightly_<YYYYMMDD>_mlx_w{w+1}.json`).
     3. Simultaneously launch Wave `w`'s parallel 4-agent review workflow via `run_workflow`:
        - `ScriptPath`: `/Users/jacobrochester/StudioProjects/MemoryPrime5/scripts/review_wave_workflow.py`
        - `Args`: `{"batch_id": "nightly_<YYYYMMDD>", "batch_dir": "/Users/jacobrochester/MemoryPrimePrivate/reviews/nightly_<YYYYMMDD>", "wave": <w>, "chunk_nums": <chunkNums from prepare-wave>}`
     - Wait reactively for background tasks/workflows to finish (never poll in a loop). Each worker agent reads `docs/note_rules.md` + `~/MemoryPrimePrivate/personal_note_rules.md`, fact-checks with `search_web`, inspects garbled/music `.m4a` clips via `to-wav` + `read_file` (or sibling notes via `mp_review.py neighbors`), writes `reviewed_chunk_XXX.json`, and validates its chunk with `mp_review.py audit --batch-id nightly_<YYYYMMDD> --chunk <N>` before finishing.
   - **Full-batch audit, merge (`--tts-all`), and push:**
     1. Once all wave workflows finish, run the full batch audit:
        ```bash
        python3 /Users/jacobrochester/StudioProjects/MemoryPrime5/scripts/mp_review.py audit --batch-id nightly_<YYYYMMDD>
        ```
        Fix any reported error in the corresponding `reviewed_chunk_XXX.json` and re-run until `AUDIT PASS`.
     2. Merge with `--tts-all` (normalizes TTS across all reviewed notes while honoring explicit `useTtsForQuestion/Answer: false` overrides, preserving original `.m4a` files and transcripts, collecting optional `flagged_leeches.json`, and never overwriting manually locked notes unless re-marked):
        ```bash
        python3 /Users/jacobrochester/StudioProjects/MemoryPrime5/scripts/mp_review.py merge \
          --batch-id nightly_<YYYYMMDD> --tts-all \
          --include-transcripts ~/MemoryPrimePrivate/reviews/nightly_<YYYYMMDD>_mlx_all.json \
          --no-default-output
        ```
     3. Push to the plugged-in physical phone:
        ```bash
        python3 /Users/jacobrochester/StudioProjects/MemoryPrime5/scripts/mac_transcriber.py push \
          --physical-only --json ~/MemoryPrimePrivate/reviews/nightly_<YYYYMMDD>/push_payload.json
        ```

5. **Harvest Marked Notes & Feedback → Update Cumulative Report**
   - Harvest any notes the user marked via option 5 (`Mark`) during practice, plus any edits, dismissals, or `"Why?"` feedback:
     ```bash
     python3 scripts/mp_review.py pull-feedback --db ~/MemoryPrimePrivate/device_data/files/com.md.MemoryPrime/memory_droid.db
     ```
   - Inspect any newly marked notes / feedback. Write a diagnosis JSON (strictly under `~/MemoryPrimePrivate/reviews/`, e.g. `nightly_<YYYYMMDD>_diagnoses.json`) with proposed fixes and generic rule-tweak ideas — **do NOT edit `docs/note_rules.md` unattended; wait for the user's OK during interactive review.**
   - Update the cumulative Markdown report (passing `--leeches-json` if `flagged_leeches.json` was generated by `merge`):
     ```bash
     python3 scripts/mp_review.py update-report \
       --db ~/MemoryPrimePrivate/device_data/files/com.md.MemoryPrime/memory_droid.db \
       --run-note "Nightly sync & auto-apply" \
       --transcribed <N> --reviewed <N> --auto-applied <N> \
       --backup-path ~/MemoryPrimePrivate/backups/pixel_memory_droid_<YYYYMMDD>.db \
       [--diagnosis-json ~/MemoryPrimePrivate/reviews/nightly_<YYYYMMDD>_diagnoses.json] \
       [--leeches-json ~/MemoryPrimePrivate/reviews/nightly_<YYYYMMDD>/flagged_leeches.json]
     ```

## Mode B: Interactive Review & Rule Iteration (With the User)

When the user asks to review their marked notes or cumulative report:
1. If the phone is connected (`adb devices -l`), refresh the DB first (`python3 scripts/mp_review.py pull-feedback --physical-only --update-local-db` and `python3 scripts/mp_review.py update-report`).
2. Read `~/MemoryPrimePrivate/reviews/action_report.md` (the big, bold, action-only view — generated automatically alongside `cumulative_report.md`) and walk through:
   - Every **Marked** note (showing original transcript, current AI Q/A, `"Why?"` note, session context, and proposed fix — and listen/re-transcribe with `mlx-whisper` if the raw transcript looks wrong).
   - Any **Flagged Leeches** (strictly informational — let the user decide if they want to edit, split, or remove any themselves).
   - Any on-device edits or dismissals that reveal a rule gap.
3. **Wait for the user's OK before editing rules.** Present a short numbered list of proposed rule updates with generic examples. Once approved, update:
   - `docs/note_rules.md` (general audio-first rules — keep generic)
   - `~/MemoryPrimePrivate/personal_note_rules.md` (personal preferences — kept strictly outside Git)
   - `app/src/main/java/com/md/workers/GeminiConfigStore.kt` (`DEFAULT_RULES`)
   - `.agents/skills/review-notes/SKILL.md` (if checklist-level)
4. Push any agreed per-note fixes with `mp_review.py merge --clear-marked` (setting `"useTtsForQuestion": false, "useTtsForAnswer": false` for any note the user wants back on original voice, and `--force-update` if needed) + `mac_transcriber.py push`.
5. Once the user is done reviewing the report, archive and reset it:
   ```bash
   python3 scripts/mp_review.py clear-report
   ```
