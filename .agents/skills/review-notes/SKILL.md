---
name: review-notes
description: Review Memory Prime flashcards in ~/MemoryPrimePrivate against docs/note_rules.md, run local incremental backups and mlx-whisper transcription, auto-apply revised transcripts + TTS to Android via ADB, and maintain a cumulative report of marked notes and user feedback. Use when the user asks to "review the next N notes", "review my marked notes", "show the cumulative report", or during the nightly Memory Prime sync automation.
---

# Memory Prime Note Review Workflow (`review-notes`)

Use this skill for both:
- **Nightly unattended sync** (when the user plugs their Pixel into this Mac overnight): local incremental backup → `mlx-whisper` transcription → auto-apply revised transcripts + TTS → accumulate marked notes & diagnoses into `~/MemoryPrimePrivate/reviews/cumulative_report.md`.
- **Interactive review & rule iteration** (when the user sits down every few days to discuss marked notes, edits, and `docs/note_rules.md` tweaks).

## Critical Privacy Rule
- **NEVER** copy personal transcripts, flashcard text, real note IDs, or `~/MemoryPrimePrivate/` files into the `MemoryPrime5` git repository.
- All exported chunks, `reviewed_chunk_*.json` files, transcripts, backups, `push_payload.json`, and `cumulative_report.md` must remain strictly under `~/MemoryPrimePrivate/` (or `$MP_DATA_DIR`).
- When updating `docs/note_rules.md`, `GeminiConfigStore.kt`, or this skill based on user feedback, **always reword examples generically**.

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
   Read **both** `docs/note_rules.md` (general audio-first flashcard rules) **and**, if present, `~/MemoryPrimePrivate/personal_note_rules.md` (personal learning goals, utility/cultural-literacy calibration, and leech retirement filter) before evaluating any notes:
   - **Audio-First Clarity:** Front-load the domain/library in the first few words, keep questions crisp (≤ ~18 spoken words), preserve year anchors (`As of 2026, ...`), and keep spoken clozes (`blank`) clean.
   - **Atomic Active Recall:** 1 specific question target; 1 specific answer or at most 2 tightly paired items (flag 3–5+ item lists). Prefer direct active-recall or contrastive prompts over weak Yes/No or True/False cards; explicitly contrast confusable technical siblings.
   - **NATO Phonetic Mnemonics:** Words like *Alpha, Bravo, Charlie, Delta...* are intentional first-letter hints. Never remove or break first-letter correspondence with the answer words, and don't over-cue unambiguous questions with unnecessary new letter hints.
   - **Hint scope (check every suggestion):** Never make a hint reveal more or less than the speaker said.
     - *"Tango phrase"* → `(Hint: Tango phrase)`: multi-word, length unspecified. Never `(Hint: Tango)`, never extra initials or blanks.
     - Blanks or a word count (`Tango [blank] [blank]`) only when explicitly spoken.
     - *"Either Sierra or Lima"* → `(Hint: Sierra or Lima)`. Never spell out the candidate answer words.
   - **Acronyms & Splits:** For commonly used acronyms, answer with **just the acronym** (not full expansion + acronym) and disambiguate the question (domain context and/or a clarifying hint like `(Hint: 4-letter Alpha acronym)` when multiple acronyms could match). **Only** emit a separate `"What does <ACRONYM> stand for?"` card in `"proposedSplits"` when the original note explicitly asks to understand/spell out the acronym or memorizing the expansion is genuinely essential — do **not** auto-generate expansion splits for routine/internal acronyms where simply saying the acronym is enough.
   - **Session & ID-Cluster Context:** Inspect each note's `"sessionContext"` (same-session ±45m and ±5 ID neighbors in the same deck) to infer topic/library context and disambiguate vague prompts without inventing unsupported facts.
   - **Leech & Esoterica Triage:** For high-lapse non-personal cards (`lapses >= 4`) or low-ROI esoterica/duplicates relative to `~/MemoryPrimePrivate/personal_note_rules.md`, either rewrite with sharper contrast/cue OR emit `"suggestRetire": true` + `"retireReason": "..."` so approved cards can be moved losslessly via `mp_review.py retire-to-deck` into an inactive retired deck (`Retired (saved) inactive`, never auto-deleted). **Never flag or move personal, family, or autobiographical memory cards** — always leave them untouched in their original deck.
   - **On-Demand Subtle Hints & `[Ambiguous]` Feedback:** Always populate `"hint"` (a subtle, zero-spoiler 4–12 word retrieval nudge shown only if the user taps **Hint**; never contain any non-stopword or stem from `suggestedAnswer`, and complement rather than repeat any in-question NATO cue). Leave `"hint": ""` only for strict 50/50 binary choices or private numeric IDs. When a marked note carries `[Ambiguous]`, tighten its question directly with clarifying context, contrast, 3-option multiple choice (for open-ended numeric stats), or a concise phonetic/initialism/mnemonic cue so only one answer fits.
   - **Fact-Checking, Automatic Music Detection & TTS Hygiene:** Verify uncertain factual claims via `search_web` (prefixing `"Fact-check: ..."` in `dubiousReason` when correcting errors, myths, or causal inversions). `mp_review.py prepare-wave` / `export` automatically run Apple's local `SoundAnalysis` music detector (`scripts/detect_music.swift`) on every `.m4a` clip and stamp `"questionMusicDetected"` / `"questionMusicConfidence"` (`"high"` / `"medium"`) into each chunk. **Only preserve original audio for music when music/song/melody recognition is the actual focus of the card** (typically naming a song and/or artist, or a sung/hummed melody) by setting `"useTtsForQuestion": false` (or `"useTtsForAnswer": false`). **Do NOT keep original audio for incidental background music** (e.g., notes recorded at the gym/treadmill or with radio/TV in the background on a non-music topic) — verify if unsure, keep clean TTS enabled, and set `"notMusicConfirmed": true` so `mp_review.py audit` and `merge` do not force original audio back on. Also inspect garbled/clipped `.m4a` files via `to-wav` + `read_file`, keep original audio for sound effects / native foreign-language clips / pronunciation contrasts / unrecoverable audio, and never leave raw `ALL_CAPS_UNDERSCORE` identifiers or swallowed code symbols in TTS text (spell out e.g. `"string pipe number."`, `"as View, question mark."`).

3. **Transcribe & Push Any Voice Feedback Memos (`mlx-whisper large-v3-turbo`)**
   ```bash
   /Users/jacobrochester/StudioProjects/MemoryPrime5/.venv/bin/python3 /Users/jacobrochester/StudioProjects/MemoryPrime5/scripts/mac_transcriber.py transcribe-feedback --engine mlx --output ~/MemoryPrimePrivate/reviews/feedback_audio_push.json
   ```
   - `transcribe-feedback` transcribes any voice feedback `.m4a` clips recorded via **Mark → Voice note** (stored in `notes.ai_feedback_audio`, synced automatically by `sync-backup`), caches transcripts locally, and writes `aiFeedbackAudioTranscript` updates to `feedback_audio_push.json`. If `feedback_audio_push.json` was written/updated, push it right away so voice-memo transcripts appear in AI Notes on the phone:
     ```bash
     python3 /Users/jacobrochester/StudioProjects/MemoryPrime5/scripts/mac_transcriber.py push --physical-only --json ~/MemoryPrimePrivate/reviews/feedback_audio_push.json
     ```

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
     - Wait reactively for background tasks/workflows to finish (never poll in a loop). Each worker agent reads `docs/note_rules.md` + `~/MemoryPrimePrivate/personal_note_rules.md`, fact-checks with `search_web`, inspects garbled/music `.m4a` clips via `read_file` (or sibling notes via `mp_review.py neighbors`), writes `reviewed_chunk_XXX.json` with required `"hint"` cues, and validates its chunk with `mp_review.py audit --batch-id nightly_<YYYYMMDD> --chunk <N>` before finishing.
   - **Full-batch audit, merge (`--tts-all`), and push:**
     1. Once all wave workflows finish, run the full batch audit:
        ```bash
        python3 /Users/jacobrochester/StudioProjects/MemoryPrime5/scripts/mp_review.py audit --batch-id nightly_<YYYYMMDD>
        ```
        Fix any reported error in the corresponding `reviewed_chunk_XXX.json` and re-run until `AUDIT PASS`.
     2. Merge with `--tts-all` (normalizes TTS + subtle hints across all reviewed notes while honoring explicit `useTtsForQuestion/Answer: false` overrides, preserving original `.m4a` files and transcripts, collecting `proposedSplits` / `retireCandidates`, and never overwriting manually locked notes unless re-marked):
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
   - Update the cumulative Markdown report (passing `--splits-json` / `--retire-json` if generated by `merge`):
     ```bash
     python3 scripts/mp_review.py update-report \
       --db ~/MemoryPrimePrivate/device_data/files/com.md.MemoryPrime/memory_droid.db \
       --run-note "Nightly sync & auto-apply" \
       --transcribed <N> --reviewed <N> --auto-applied <N> \
       --backup-path ~/MemoryPrimePrivate/backups/pixel_memory_droid_<YYYYMMDD>.db \
       [--diagnosis-json ~/MemoryPrimePrivate/reviews/nightly_<YYYYMMDD>_diagnoses.json] \
       [--splits-json ~/MemoryPrimePrivate/reviews/nightly_<YYYYMMDD>/proposed_splits.json] \
       [--retire-json ~/MemoryPrimePrivate/reviews/nightly_<YYYYMMDD>/retire_candidates.json]
     ```

## Mode B: Interactive Review & Rule Iteration (With the User)

When the user asks to review their marked notes or cumulative report:
1. If the phone is connected (`adb devices -l`), refresh the DB first (`python3 scripts/mp_review.py pull-feedback --physical-only --update-local-db` and `python3 scripts/mp_review.py update-report`).
2. Read `~/MemoryPrimePrivate/reviews/cumulative_report.md` and walk through:
   - Every **Marked** note (showing original transcript, current AI Q/A, `"Why?"` note, session context, and proposed fix — and listen/re-transcribe with `mlx-whisper` if the raw transcript looks wrong).
   - Any **Proposed Split / New Cards** and **Candidates to Retire / Delete**.
   - Any on-device edits or dismissals that reveal a rule gap.
3. **Wait for the user's OK before editing rules.** Present a short numbered list of proposed rule updates with generic examples. Once approved, update:
   - `docs/note_rules.md` (general audio-first rules — keep generic)
   - `~/MemoryPrimePrivate/personal_note_rules.md` (personal goals, domain calibration, leech criteria — kept strictly outside Git)
   - `app/src/main/java/com/md/workers/GeminiConfigStore.kt` (`DEFAULT_RULES`)
   - `.agents/skills/review-notes/SKILL.md` (if checklist-level)
4. Push any agreed per-note fixes with `mp_review.py merge --clear-marked` (setting `"useTtsForQuestion": false, "useTtsForAnswer": false` for any note the user wants back on original voice, and `"forceUpdate": true` if needed) + `mac_transcriber.py push`. For any approved **Proposed Split / New Cards**, build a TTS-only insert payload via `python3 scripts/mp_review.py approve-splits [--indices 1,2]` and push it via `mac_transcriber.py push` (`TranscriptImportReceiver` inserts them directly as TTS-only cards in the source deck and deduplicates automatically).
5. Once the user is done reviewing the report, archive and reset it:
   ```bash
   python3 scripts/mp_review.py clear-report
   ```
