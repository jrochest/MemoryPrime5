# MemoryPrime Backlog

Planned features and enhancements to build and push in future MemoryPrime versions.

---

## Dual Visual + Spoken (TTS) Text & Phonetic Overrides

**Status:** Phase 1 implemented (2026-12-31); Phase 2 still Backlog  
**Added:** 2026-12-30

### Motivation
Right now each side of a note uses a single string (`effectiveQuestionText` / `effectiveAnswerText`) for both the Practice screen (`PracticeModeComposable.kt`) and Android TTS playback (`PracticeModeStateHandler.kt` → `TtsSpeaker`). Because Android TTS swallows or mangles raw symbols, code operators, and constants (e.g. `!!`, `string | number`, `as View?`, `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK`), note text currently has to be written out as pure spoken prose (e.g., `"Exclamation point, exclamation point."`). That sounds great over headphones, but looks clunky and loses visual symbol recognition when glancing at the screen.

### Phase 1: Visual + Spoken Representation (with UI Divider) — Implemented
- **Data / formatting model:** Dedicated optional DB columns (`question_tts_text` / `answer_tts_text` on `AbstractNote` / `Note`, DB v35 → v36 migration) paired with `NoteTtsText` / `NoteSideText` normalization & resolution. Avoids delimiter collisions with code operators (`|`, `||`, `::`, `=>`, `---`), keeps ordinary notes untouched, and sets up Phase 2 cleanly.
- **Practice UI (`PracticeModeComposable.kt`):** `DualNoteTextDisplay` renders the visual symbol/code form on top (monospace headline for short visual expressions like `!!` or `string | number`; medium body text for longer sentences), a clean `──── Spoken ────` divider, and the TTS-friendly spoken text underneath whenever a distinct spoken override exists.
- **TTS playback (`PracticeModeStateHandler.kt`, `AiNotesComposeManager.kt`, `RecentlyPostponedComposeManager.kt`):** Speaks only `effectiveQuestionTtsText` / `effectiveAnswerTtsText` (never reading the visual symbol form or divider aloud).
- **Progressive hints (`ProgressiveAnswerHint.kt`):** Uses `NoteTtsText.forAnswer(note).textForProgressiveHint` (preferring spoken text when distinct so symbol-only answers like `!!` or `string | number` produce clean initials, spoken NATO hints, and consistent FSRS grade caps), plus a spoken symbol-name fallback for legacy symbol-only notes without an override.
- **Authoring & sync alignment:** Updated `TranscriptImportReceiver.kt`, `GeminiNoteWorker.kt`, `GeminiConfigStore.kt` (`DEFAULT_RULES`), `docs/note_rules.md`, `GEMINI.md`, `scripts/mp_review.py`, `scripts/review_wave_workflow.py`, `.agents/skills/review-notes/SKILL.md`, `memoryprime-draft-note` (`SKILL.md` + `usb_sync.py`), and `SearchModeComposeManager.kt`.

### Phase 2 (Follow-Up): Phonetic / Pronunciation-Only TTS Overrides
- Support **TTS-only phonetic/pronunciation overrides** (phonetic respellings or pronunciation hints sent strictly to TTS and *not* shown in the main card body, or tucked behind an optional info/edit view) for tricky proper nouns, acronyms, loanwords, or homographs where the visual card should stay clean while TTS gets exact pronunciation guidance.
- Investigate Android `TextToSpeech` SSML (`<phoneme>`, `<say-as>`, `<break>`) support vs. plain phonetic respellings on Pixel devices so behavior is reliable across voices/locales.
