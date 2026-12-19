# Memory Prime Workspace Rules

## 1. Flashcard Curation & Editing Boundaries
- **User owns deck curation:** Never automatically split flashcards (`proposedSplits`), retire or move flashcards between decks (`suggestRetire`), or delete notes.
- **AI owns transcription, fact-checking & light polish:**
  - Produce clean verbatim transcripts (removing filler/stumbles/repeats and fixing Whisper mishearings via audio or session context).
  - Rigorously fact-check uncertain claims (`Fact-check: ...`), verify causal direction so *"X caused risk Y"* is never inverted into *"risk Y required X"*, and tag user-questioned internal/proprietary work facts as **`Verify at work`** in reports rather than guessing publicly.
  - Apply at most slight clarifications or domain disambiguations without rewriting prompts wholesale, dropping items from multi-item lists, rewriting Yes/No cards into different questions/answers, or forcing acronym expansions/stripping (e.g., keep *MRSA* as *MRSA* unless asked). For ambiguous statistical percentages or numerical magnitudes in audio, prefer 3-option order-of-magnitude/bracketed choices over a 50/50 guess or unconstrained number.
  - Preserve spoken NATO phonetic cues (`(Hint: Tango phrase)`, `(Hint: Sierra or Lima)`) with exact speaker scope, exclude obvious colliding synonyms (`"besides X"` / `"not X"`) when a single-letter NATO cue collides in the same domain, populate subtle zero-spoiler on-demand `hint` cues, clean TTS-unfriendly `ALL_CAPS_UNDERSCORE` symbols, tag single-language non-English note parts with one BCP-47 locale (`questionLocale` / `answerLocale`, never mixing two languages on one side) for native TTS, and preserve original audio only on sides where the recording itself matters (song/melody recognition, other/native voices worth preserving, mixed-language pronunciation clips, sound effects, pronunciation contrasts; never incidental gym/background music).
  - Act directly on clear, unambiguous per-note voice or `'Why?'` feedback instructions (push with `forceUpdate: true` and `clearMarkedForReview: true`) rather than waiting for another round of confirmation.
  - Optionally flag high-lapse non-personal cards (`lapses >= 4`) with `flagLeech: true` for user awareness only.

## 2. Strict Privacy Boundary
- Never commit or write personal flashcard text, transcripts, audio filenames, or real note IDs anywhere inside `MemoryPrime5`.
- Store all private DB copies, audio files, exported chunks, review outputs, push payloads, `cumulative_report.md`, backups, and `personal_note_rules.md` strictly under `~/MemoryPrimePrivate/`.
- Always use generic examples in `docs/`, code comments, unit tests, skills, and rules.

## 3. Sync, Database & Prompt Alignment Invariants
- Never delete rows from `notes` or `reps` directly; verify every ADB push with `python3 scripts/mac_transcriber.py sync-backup` (`SYNC_OK`, `regressed=0`), and exclude user-decided notes (`ai_decided_at > 0`) from batch overwrites.
- Keep `docs/note_rules.md`, `app/src/main/java/com/md/workers/GeminiConfigStore.kt` (`DEFAULT_RULES`), `app/src/main/java/com/md/workers/GeminiNoteWorker.kt`, `.agents/skills/review-notes/SKILL.md`, `scripts/review_wave_workflow.py`, and the `Memory Prime Nightly Sync` automation aligned whenever flashcard rules change.
