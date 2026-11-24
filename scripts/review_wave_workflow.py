"""
Antigravity run_workflow script: parallel single-pass flashcard review, fact-checking,
audio verification, TTS normalization, leech triage, and subtle on-demand hint authoring
for one 100-note wave (up to 4 x 25-note chunks).

Expected Args:
  - batch_id: str (e.g. "nightly_20261124")
  - batch_dir: str (e.g. "/Users/<user>/MemoryPrimePrivate/reviews/nightly_20261124")
  - wave: int (1..5)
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
        "reviewed": {"type": "integer"},
        "factChecks": {"type": "integer"},
        "hintsPopulated": {"type": "integer"},
        "splits": {"type": "integer"},
        "retireCandidates": {"type": "integer"},
        "audioKeptIds": {"type": "array", "items": {"type": "integer"}},
        "highlights": {"type": "array", "items": {"type": "string"}},
    },
    "required": [
        "chunk",
        "reviewed",
        "factChecks",
        "hintsPopulated",
        "splits",
        "retireCandidates",
        "audioKeptIds",
        "highlights",
    ],
}


def build_prompt(chunk_num: int) -> str:
    in_path = f"{batch_dir}/chunk_{chunk_num:03d}.json"
    out_path = f"{batch_dir}/reviewed_chunk_{chunk_num:03d}.json"
    mp_review_py = f"{repo_dir}/scripts/mp_review.py"
    rules_path = f"{repo_dir}/docs/note_rules.md"
    personal_rules_path = f"{data_dir}/personal_note_rules.md"
    audio_root = f"{data_dir}/device_data/files/com.md.MemoryPrime/AudioMemo"

    return f"""Review, fact-check, TTS-polish, and author subtle on-demand hints for EVERY flashcard in `{in_path}`, writing the validated JSON array to `{out_path}`.

MANDATORY SETUP & PRIVACY:
1. Read `{rules_path}` and (if present) `{personal_rules_path}` first.
2. Read `{in_path}` in full.
3. STRICT PRIVACY: Never write any personal note text, transcripts, or real note IDs inside `{repo_dir}`. Write ONLY `{out_path}`.
4. PERMISSION HYGIENE: For shell commands, run ONLY `python3 {mp_review_py} ...` (do NOT run arbitrary `python3 -c` or `sqlite3` commands).

SINGLE-PASS REVIEW, FACT-CHECK, TTS POLISH & SUBTLE HINT RULES:
- **Fact-check rigorously with `search_web`:** Verify every uncertain claim (history, trivia, science, medicine, geography, aviation, movies/TV, brands, laws, spelling of proper names, software APIs). Verify cause-and-effect direction so "X causes risk Y" is never inverted into "risk Y requires X". If the original card has a factual error, myth, or wrong attribution, set `"isDubious": true`, start `"dubiousReason"` with `"Fact-check: ..."`, and put the accurate version in `suggestedQuestion` / `suggestedAnswer`. Do NOT fabricate or overwrite private personal facts (friends/family/personal doctors/internal tools) — only fix obvious Whisper mishearings verified by audio or sibling notes.
- **Decode Whisper mishearings & inspect audio when garbled:** Check `sessionContext` first. If a clip's transcript looks garbled, clipped, has an unfamiliar proper name, or has `questionMusicConfidence == "medium"`, batch-convert just those suspect note IDs to WAV via `python3 {mp_review_py} to-wav --ids <id1,id2,...>` (writes 16kHz `.wav` files under `{data_dir}/tmp_wav/`) and listen to those `.wav` files via `read_file` (do NOT call `read_file` directly on `.m4a` — convert to `.wav` via `to-wav` first). If you need extra DB neighbors, run `python3 {mp_review_py} neighbors --id <note_id> --window 5`.
- **Music / sound clips, pronunciation contrasts & unrecoverable audio (Apple SoundAnalysis pre-screened!):**
  - Each input note is pre-screened locally by Apple `SoundAnalysis` (`questionMusicConfidence` / `answerMusicConfidence`: `"high"` or `"medium"`).
  - **Only keep original audio for music when the music itself is the focus of the card** — typically cards identifying a song title, artist, band, or composer, or featuring a hummed/sung melody or musical riff. For those, set `"useTtsForQuestion": false` (and/or `"useTtsForAnswer": false` if the answer itself is sung/musical), clean the Answer text (e.g. `"Song Title by Artist."`), and author a subtle `"hint"`.
  - **Do NOT keep original audio for incidental background music** (e.g., spoken notes recorded at the gym/treadmill or with radio/TV playing in the background on a non-music topic). If `SoundAnalysis` flags `"high"` or `"medium"` music on a non-music topic (no song/artist/melody focus), verify via WAV if unsure, keep clean TTS enabled, and set `"notMusicConfirmed": true` so `audit` and `merge` know the music was incidental background audio.
  - Also set `"useTtsForQuestion": false` and/or `"useTtsForAnswer": false` for sound effects, native foreign-language clips, pronunciation contrasts (where identical spellings must sound different), or unintelligible speech, and explain in `dubiousReason`.
- **TTS-First Fluency & Pronunciation:**
  - Front-load the domain/topic in the first few words where helpful. Keep spoken questions crisp (<= ~18 spoken words) and answers punchy (1–6 words / 1–2 items max). Remove spoken stumbles, repeated words, and filler.
  - For statistical percentages or numerical magnitudes where open-ended recall feels ambiguous in audio, prefer a 3-option order-of-magnitude multiple-choice prompt over both a 50/50 binary guess and an unconstrained number prompt.
  - **CRITICAL TTS pronunciation rules:** Never leave raw `ALL_CAPS_UNDERSCORE` identifiers when TTS mangles them (write speakable phrasing like `"AudioFocus loss transient can duck."`). Spell out spoken code symbols when TTS would swallow them (e.g. `"as View, question mark."`, `"10 dot seconds."`, `"string pipe number."`).
  - **Avoid creating duplicates of `sessionContext` siblings.** Before reframing a Yes/No card into a `"what is..."` prompt, check `sessionContext` so you don't turn it into a duplicate of an adjacent card.
  - **NATO phonetic hints & exact scope:** Format cleanly as `(Hint: ...)` at the end of `suggestedQuestion`. Verify exact first-letter correspondence with `suggestedAnswer`, and strictly preserve hint scope (`"Tango phrase"` -> `(Hint: Tango phrase)`, never add extra initials/blanks or shrink to `(Hint: Tango)`).
  - **Acronyms & multi-item lists:** Answer with just the acronym for well-known acronyms and disambiguate the question clearly. Do **NOT** auto-emit a `"What does <ACRONYM> stand for?"` split card in `"proposedSplits"` unless the original note explicitly asks to understand/spell out the acronym OR the expansion itself is genuinely worth memorizing on its own (skip routine/internal acronyms where just saying the acronym is enough; never duplicate `sessionContext`). Split 3+ item lists cleanly.
  - **Leech & esoterica triage (`personal_note_rules.md`):** For chronic leeches (`lapses >= 4`) or ultra-esoteric non-personal trivia below the user's utility/cultural-literacy bar, either rescue with sharper contrast/context OR set `"suggestRetire": true` + `"retireReason": "..."` (never delete; still provide clean Q/A and hint). **NEVER set `"suggestRetire": true` on personal, family, friend, travel, or autobiographical memory cards** — always keep personal memories untouched in their original deck.
- **Subtle On-Demand `"hint"` Field (for the Practice UI `Hint` button):**
  - Hidden by default; revealed & spoken as `"Hint: <hint>"` ONLY when the learner taps Hint.
  - **Subtle, NEVER a spoiler:** 4–12 natural spoken words that jog tip-of-the-tongue memory WITHOUT containing any non-stopword or stem from `suggestedAnswer`.
  - **Complement — never repeat — in-question NATO cues:** If `suggestedQuestion` already has `(Hint: ...)`, provide a semantic, associative, contextual, or etymological nudge instead of repeating letters.
  - Set `"hint": ""` ONLY for private numeric IDs or strict 50/50 binary choices where no non-spoiler conceptual clue makes sense. (You may also include `"hint"` inside `proposedSplits` items.)

OUTPUT SCHEMA (`{out_path}`):
Valid JSON array with EVERY note ID from `{in_path}` in exact order (no skips/duplicates). Required keys per object:
- `"id"` (int)
- `"isDubious"` (bool)
- `"dubiousReason"` (string; `""` if `isDubious` is `false`)
- `"suggestedQuestion"` (string)
- `"suggestedAnswer"` (string)
- `"hint"` (string — subtle on-demand hint, or `""` if intentionally blank)
- Optional: `"useTtsForQuestion": false`, `"useTtsForAnswer": false`, `"proposedSplits": [{{"question": "...", "answer": "...", "hint": "...", "reason": "..."}}]`, `"suggestRetire": true`, `"retireReason": "..."`

MANDATORY VALIDATION BEFORE FINISH:
Run:
`python3 {mp_review_py} audit --batch-id {batch_id} --chunk {chunk_num}`
Fix every reported error in `{out_path}` and re-run until it prints `AUDIT PASS`. Then call `finish` with the summary object."""


phase(f"Wave {wave}: Review Chunks {chunk_nums[0]:03d}-{chunk_nums[-1]:03d}")
results = await parallel(
    chunk_nums,
    lambda n: agent(
        build_prompt(n),
        schema=SUMMARY_SCHEMA,
        role=f"Chunk {n:03d} Review+Hints",
        type_name="self",
        model="inherit",
    ),
)

for r in results:
    log(
        f"Chunk {r['chunk']:03d}: reviewed={r['reviewed']}, factChecks={r['factChecks']}, "
        f"hints={r['hintsPopulated']}, splits={r['splits']}, retire={r['retireCandidates']}, "
        f"audioKept={r['audioKeptIds']}"
    )

print(json.dumps(results, indent=2))
