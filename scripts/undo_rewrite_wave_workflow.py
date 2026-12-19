"""
Antigravity run_workflow script: diligent restoration of previously split, list-trimmed,
acronym-rewritten, or answer-altered flashcards back to faithful verbatim transcripts
with verified Whisper fixes, verified Fact-check corrections, light disambiguations,
and non-leaking subtle hints.

Expected Args:
  - batch_id: str (e.g. "undo_tier1_splits_acronyms_20261127")
  - batch_dir: str (e.g. "/Users/<user>/MemoryPrimePrivate/reviews/undo_tier1_splits_acronyms_20261127")
  - wave: int (1-based wave index)
  - chunk_nums: list[int] (e.g. [1, 2, 3, 4])
  - repo_dir: str (optional, defaults to current workspace)
  - data_dir: str (optional, defaults to parent of batch_dir's reviews folder)
"""

import json
import os

batch_id = args["batch_id"]
batch_dir = args["batch_dir"]
wave = int(args["wave"])
chunk_nums = [int(c) for c in args["chunk_nums"]]
repo_dir = args.get("repo_dir") or "/Users/jacobrochester/StudioProjects/MemoryPrime5"
data_dir = args.get("data_dir") or os.path.dirname(os.path.dirname(batch_dir))

SUMMARY_SCHEMA = {
    "type": "object",
    "properties": {
        "chunk": {"type": "integer"},
        "restoredCount": {"type": "integer"},
        "keptFactChecks": {"type": "integer"},
        "keptWhisperFixes": {"type": "integer"},
        "audioCheckedIds": {"type": "array", "items": {"type": "integer"}},
        "leechesFlagged": {"type": "integer"},
        "highlights": {"type": "array", "items": {"type": "string"}},
    },
    "required": [
        "chunk",
        "restoredCount",
        "keptFactChecks",
        "keptWhisperFixes",
        "audioCheckedIds",
        "leechesFlagged",
        "highlights",
    ],
}


def build_prompt(chunk_num: int) -> str:
    in_path = f"{batch_dir}/chunk_{chunk_num:03d}.json"
    out_path = f"{batch_dir}/reviewed_chunk_{chunk_num:03d}.json"
    mp_review_py = f"{repo_dir}/scripts/mp_review.py"
    rules_path = f"{repo_dir}/docs/note_rules.md"
    personal_rules_path = f"{data_dir}/personal_note_rules.md"

    return f"""Carefully audit and restore EVERY flashcard in `{in_path}`, writing the validated JSON array to `{out_path}`.

MANDATORY SETUP & PRIVACY:
1. Read `{rules_path}` and (if present) `{personal_rules_path}` first.
2. Read `{in_path}` in full.
3. STRICT PRIVACY: Never write any personal note text, transcripts, or real note IDs inside `{repo_dir}`. Write ONLY `{out_path}`.
4. PERMISSION HYGIENE: For shell commands, run ONLY `python3 {mp_review_py} ...` (do NOT run arbitrary `python3 -c` or `sqlite3` commands).

CONTEXT:
Earlier review runs aggressively split multi-item answers, trimmed answers down, forced acronym-only or expanded-acronym forms, reframed Yes/No prompts into different questions/answers, or injected 3-option multiple choice brackets. Those split cards have now been removed. Your job is to carefully restore each source card so it faithfully reflects what the speaker actually recorded — WITHOUT losing genuine Whisper/audio transcription fixes, genuine `Fact-check:` corrections, valid music/audio flags, or properly scoped NATO cues.

FOR EACH NOTE IN `{in_path}` (inspect `questionTranscript`, `answerTranscript`, `currentAiQuestion`, `currentAiAnswer`, `currentAiReason`, `splitCardsRemoved`, `undoReasons`, `sessionContext`):
1. **Restore split-off lists & dual questions:**
   - If `splitCardsRemoved` is non-empty or `currentAiReason` mentions splitting/trimming/narrowing a multi-item list (3+ items or 2+ parts), restore ALL original items and parts faithfully into `suggestedQuestion` and `suggestedAnswer` (cleaning only verbal filler/stumbles/Whisper errors).
2. **Undo acronym-forcing & unwanted acronym expansion/stripping:**
   - If the old review stripped an expansion down to just an acronym, added an unrequested expansion (e.g., expanding *MRSA*), rewrote the prompt into `"What does <ACRONYM> stand for?"` when the speaker asked something else, or injected an artificial `(Hint: ... acronym)` cue that the speaker did not say, restore the speaker's actual wording cleanly.
   - Keep an acronym correction ONLY when fixing an actual Whisper mishearing or factual error.
3. **Undo Yes/No→different-answer reframings, unwanted 3-option MC brackets & answer trimming:**
   - If the old review turned a Yes/No or True/False note into a different question with a non-Yes/No answer, injected an invented `"roughly X, Y, or Z?"` 3-option bracket, or cut words/clauses from the user's complete answer (like trimming an informative clause or turning a whole answer into one word unnecessarily), restore the speaker's original question type and full, faithful answer (removing only verbal stumbles/repeats/filler like `"um"`, `"that would be"` and fixing punctuation).
4. **Preserve & verify genuine Whisper/ASR fixes and `Fact-check:` corrections:**
   - If `currentAiAnswer` or `currentAiQuestion` differs significantly from `questionTranscript`/`answerTranscript` and you are unsure whether the previous review fixed a genuine Whisper mishearing or hallucinated/rewrote the answer, batch-convert those note IDs via `python3 {mp_review_py} to-wav --ids <id1,id2,...>` and listen via `read_file`! Do NOT discard a real audio-verified Whisper fix or a real `Fact-check:` correction (and re-verify doubtful `Fact-check:` claims with `search_web`!).
   - Also keep `useTtsForQuestion: false` / `useTtsForAnswer: false` whenever original audio is needed (real music/song/melody recognition, sound effects, foreign pronunciation contrasts, unintelligible audio), OR set `"notMusicConfirmed": true` when `SoundAnalysis` flagged high/medium music that is verified incidental background music (note `currentUseTtsQ` / `currentUseTtsA`!).
5. **Light clarifications, NATO cues & subtle non-leaking hints:**
   - Slight clarifications (e.g., concise domain prefix like `"In networking, ..."` or clear sibling disambiguation when compatible with the user's question/answer) are welcome — just never rewrite wholesale or change the answer.
   - Format spoken NATO cues accurately (`(Hint: Tango phrase)` etc.), preserving exact speaker scope.
   - Always refresh `"hint"` (4–12 word zero-spoiler nudge, or `""` for strict 50/50 Yes/No or private numeric IDs) so it NEVER leaks any word or stem from the newly restored `suggestedAnswer`!
6. **Hard Bans & Optional Leech Flag:**
   - NEVER emit `"proposedSplits"` or `"suggestRetire"`.
   - If `lapses >= 4` on a non-personal card, you may optionally set `"flagLeech": true` and `"leechReason": "..."`.
   - Set `"dubiousReason"` accurately: if a `Fact-check:` or Whisper fix applies, describe it concisely; if the restored card now matches the clean transcript, set `"isDubious": false` and `"dubiousReason": ""` (or `isDubious: true` with a concise reason if a light clarification or Whisper/fact-check fix remains applied).

OUTPUT SCHEMA (`{out_path}`):
Valid JSON array with EVERY note ID from `{in_path}` in exact order (no skips/duplicates). Required keys per object:
- `"id"` (int)
- `"isDubious"` (bool)
- `"dubiousReason"` (string; `""` if `isDubious` is `false`)
- `"suggestedQuestion"` (string)
- `"suggestedAnswer"` (string)
- `"hint"` (string — subtle on-demand hint, or `""` if intentionally blank)
- Optional: `"useTtsForQuestion": false`, `"useTtsForAnswer": false`, `"notMusicConfirmed": true`, `"flagLeech": true`, `"leechReason": "..."`

MANDATORY VALIDATION BEFORE FINISH:
Run:
`python3 {mp_review_py} audit --batch-id {batch_id} --chunk {chunk_num}`
Fix every reported error in `{out_path}` and re-run until it prints `AUDIT PASS`. Then call `finish` with the summary object."""


phase(f"Undo Wave {wave}: Chunks {chunk_nums[0]:03d}-{chunk_nums[-1]:03d}")
results = await parallel(
    chunk_nums,
    lambda n: agent(
        build_prompt(n),
        schema=SUMMARY_SCHEMA,
        role=f"Undo Chunk {n:03d}",
        type_name="self",
        model="inherit",
    ),
)

for r in results:
    log(
        f"Chunk {r['chunk']:03d}: restored={r['restoredCount']}, keptFactChecks={r['keptFactChecks']}, "
        f"keptWhisper={r['keptWhisperFixes']}, audioChecked={r['audioCheckedIds']}, leechesFlagged={r['leechesFlagged']}"
    )

print(json.dumps(results, indent=2))
