"""
Antigravity run_workflow script: parallel single-pass flashcard transcription cleanup,
fact-checking, audio verification, light disambiguation, TTS normalization, and informational
leech flagging for one 100-note wave (up to 4 x 25-note chunks).

Expected Args:
  - batch_id: str (e.g. "nightly_20261128")
  - batch_dir: str (e.g. "/Users/<user>/MemoryPrimePrivate/reviews/nightly_20261128")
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
        "leechesFlagged": {"type": "integer"},
        "audioKeptIds": {"type": "array", "items": {"type": "integer"}},
        "highlights": {"type": "array", "items": {"type": "string"}},
    },
    "required": [
        "chunk",
        "reviewed",
        "factChecks",
        "leechesFlagged",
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

    return f"""Review, fact-check, lightly clarify, and TTS-polish EVERY flashcard in `{in_path}`, writing the validated JSON array to `{out_path}`.

MANDATORY SETUP & PRIVACY:
1. Read `{rules_path}` and (if present) `{personal_rules_path}` first.
2. Read `{in_path}` in full.
3. STRICT PRIVACY: Never write any personal note text, transcripts, or real note IDs inside `{repo_dir}`. Write ONLY `{out_path}`.
4. PERMISSION HYGIENE: For shell commands, run ONLY `python3 {mp_review_py} ...` (do NOT run arbitrary `python3 -c` or `sqlite3` commands).

OWNERSHIP BOUNDARY (CRITICAL):
- The **user** owns adding/splitting new notes and retiring/removing notes.
- NEVER emit `"proposedSplits"`, NEVER emit `"suggestRetire": true`, and NEVER drop items from multi-item answers.
- Focus on: (1) high-quality clean verbatim transcripts, (2) rigorous fact-checking, (3) slight clarifications/disambiguations where genuinely needed, (4) TTS pronunciation hygiene, and (5) optional informational `"flagLeech": true` on high-lapse non-personal cards (`lapses >= 4`).

SINGLE-PASS REVIEW, FACT-CHECK & TTS POLISH RULES:
- **Fact-check rigorously with `search_web`:** Verify every uncertain claim (history, trivia, science, medicine, geography, aviation, movies/TV, brands, laws, spelling of proper names, software APIs). Verify cause-and-effect direction so "X causes risk Y" is never inverted into "risk Y requires X". If the original card has a factual error, myth, or wrong attribution, set `"isDubious": true`, start `"dubiousReason"` with `"Fact-check: ..."`, and put the accurate correction in `suggestedQuestion` / `suggestedAnswer`. Do NOT fabricate or overwrite private personal facts (friends/family/personal doctors/internal tools) — only fix obvious Whisper mishearings verified by audio or sibling notes.
- **Decode Whisper mishearings & inspect audio when garbled:** Check `sessionContext` first. If a clip's transcript looks garbled, clipped, has an unfamiliar proper name, or has `questionMusicConfidence == "medium"`, batch-convert just those suspect note IDs to WAV via `python3 {mp_review_py} to-wav --ids <id1,id2,...>` (writes 16kHz `.wav` files under `{data_dir}/tmp_wav/`) and listen to those `.wav` files via `read_file` (do NOT call `read_file` directly on `.m4a` — convert to `.wav` via `to-wav` first). If you need extra DB neighbors, run `python3 {mp_review_py} neighbors --id <note_id> --window 5`.
- **Music / sound clips, pronunciation contrasts & unrecoverable audio (Apple SoundAnalysis pre-screened!):**
  - Each input note is pre-screened locally by Apple `SoundAnalysis` (`questionMusicConfidence` / `answerMusicConfidence`: `"high"` or `"medium"`).
  - **Only keep original audio for music when the music itself is the focus of the card** — typically cards identifying a song title, artist, band, or composer, or featuring a hummed/sung melody or musical riff. For those, set `"useTtsForQuestion": false` (and/or `"useTtsForAnswer": false` if the answer itself is sung/musical) and clean the Answer text (e.g. `"Song Title by Artist."`).
  - **Do NOT keep original audio for incidental background music** (e.g., spoken notes recorded at the gym/treadmill or with radio/TV playing in the background on a non-music topic). If `SoundAnalysis` flags `"high"` or `"medium"` music on a non-music topic (no song/artist/melody focus), verify via WAV if unsure, keep clean TTS enabled, and set `"notMusicConfirmed": true` so `audit` and `merge` know the music was incidental background audio.
  - **Foreign-language pronunciation, per-part TTS locales & other/native voices (CRITICAL):** Each note part (Question or Answer) supports **at most one** BCP-47 locale tag (`"questionLocale"` / `"answerLocale"`, e.g. `"es"`, `"ja"`, `"fr"`, `"de"`, or omitted/`""` for English — **never mix two languages in one locale tag**). The Android app keeps English warm, lazily keeps a sticky Spanish (`es`) backup TTS engine, and lazily loads/releases a 3rd locale engine on demand.
    - When an **entire** Question or Answer side is in a single non-English language (e.g. a Spanish vocabulary phrase like `"Buenos días."`, or a Japanese phrase like `"Arigatou."`) and does **not** rely on preserving a specific native/other speaker's recording, tag that side with `"questionLocale": "es"` / `"answerLocale": "es"` (or `"ja"`, `"fr"`, `"de"`, etc.) and **keep TTS enabled** on that side so native Google TTS pronounces it cleanly!
    - Keep `"useTtsForQuestion": false` and/or `"useTtsForAnswer": false` when preserving the original recording itself still matters: clips spoken by another/native voice worth preserving, mixed-language clips where a single English sentence embeds a foreign word whose native pronunciation is the point of the card, or languages not supported cleanly by TTS — while **keeping clean English TTS enabled on plain English sides**. Inspect via `to-wav` + `read_file` if unsure.
  - Also set `"useTtsForQuestion": false` and/or `"useTtsForAnswer": false` for sound effects, pronunciation contrasts (where identical spellings must sound different), or unrecoverable speech, and explain briefly in `dubiousReason` when flagging or when clarifying why original audio is kept.
- **Preserve the User's Questions, Answers & Acronyms As Spoken (Sparse Clarifications — Zero Leaks or Bloat):**
  - Produce clean verbatim transcripts: remove spoken stumbles, repeated false starts, and filler words (`"um"`, `"uh"`), fix capitalization and punctuation, and keep TTS natural and **sparse** (stay close to the user's spoken length unless repairing a genuine missing-subject fragment or verified factual error).
  - Slight clarifications/disambiguations are welcome when a prompt is ambiguous or clipped (e.g., brief 2–3 word domain prefix like `"In Kotlin, ..."` supported by the note or `sessionContext`), without changing what the card tests or rewriting it wholesale.
  - **ZERO answer/stem leaks:** Never introduce any word or morphological root/stem into `suggestedQuestion` that appears in `suggestedAnswer` unless the speaker explicitly said it.
  - **ZERO unfamiliar jargon, unrequested trivia, or trivia-clue collapse:** Never inject specialized terminology, unmentioned years/dates, author/character names, or narrowing giveaway clues that collapse the recall target (even on high-lapse leeches). Use minimal `"besides X"` / `"not X"` exclusions only for real synonym/sibling collisions, and for geography name the unknown explicitly as subject (`"What country is south of Y?"`).
  - **Never** trim multi-item answers, rewrite Yes/No answers into different questions/answers, or inject unrequested multiple-choice brackets on ordinary conceptual cards. However, for **statistical percentages or numerical magnitudes** where open-ended recall feels ambiguous in audio, prefer a 3-option order-of-magnitude or bracketed multiple-choice prompt over both a 50/50 binary guess and a completely unconstrained number prompt.
  - **Acronyms as spoken:** Keep standard acronyms (e.g., *MRSA*, *RBAC*, *HTTP*) as the user spoke them — do NOT force acronym-only answers, do NOT tack on expansions the speaker did not say, and do NOT change a concept card into `"What does <ACRONYM> stand for?"`.
  - **CRITICAL dual visual + spoken TTS rules (`questionTtsText` / `answerTtsText`):** When a Question or Answer side relies on code symbols, operators, shortcuts, or `ALL_CAPS_UNDERSCORE` identifiers that Android TTS would swallow or mangle (e.g., `"!!"`, `"string | number"`, `"as View?"`, `"AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK"`, `"{ a: b }"`), keep the crisp visual notation in `suggestedQuestion`/`suggestedAnswer` and supply the TTS-friendly spoken version in `"questionTtsText"`/`"answerTtsText"` (e.g., `"Exclamation point, exclamation point."`, `"string pipe number."`, `"as View, question mark."`, `"AudioFocus loss transient can duck."`). Practice mode displays visual + divider + spoken and sends only the spoken override to TTS. Leave `"questionTtsText"`/`"answerTtsText"` omitted (or `""`) for ordinary speakable prose, and never leave raw `ALL_CAPS_UNDERSCORE` identifiers or swallowed operators in the effective spoken TTS text.
  - **NATO phonetic hints & exact scope:** Format cleanly as `(Hint: ...)` at the end of `suggestedQuestion`. Verify exact first-letter correspondence with `suggestedAnswer`, and strictly preserve hint scope (`"Tango phrase"` -> `(Hint: Tango phrase)`, never add extra initials/blanks or shrink to `(Hint: Tango)`). When a single-letter NATO cue collides with an obvious synonym or sibling concept in the same domain, explicitly exclude the colliding word (`"besides X"` / `"not X"`) in the question. **NEVER add unsolicited letter/NATO cues** when the user didn't speak one (even on high-lapse leeches — rely on the app's on-demand progressive Hint button).
- **Optional Informational Leech Flagging:**
  - For chronic high-lapse non-personal cards (`lapses >= 4`), after checking for ASR errors or missing disambiguating context, you may set `"flagLeech": true` and `"leechReason": "..."` purely for the user's awareness (no retiring/moving; NEVER flag personal/family cards).

OUTPUT SCHEMA (`{out_path}`):
Valid JSON array with EVERY note ID from `{in_path}` in exact order (no skips/duplicates). Required keys per object:
- `"id"` (int)
- `"isDubious"` (bool)
- `"dubiousReason"` (string; `""` if `isDubious` is `false`)
- `"suggestedQuestion"` (string)
- `"suggestedAnswer"` (string)
- Optional: `"useTtsForQuestion": false`, `"useTtsForAnswer": false`, `"questionLocale": "es"`, `"answerLocale": "es"` (single BCP-47 tag per non-English note part; omit or `""` for English/mixed), `"questionTtsText": "..."`, `"answerTtsText": "..."` (optional TTS-friendly spoken form ONLY when visual text has symbols/operators/shortcuts/`ALL_CAPS_UNDERSCORE`; omit for normal prose), `"notMusicConfirmed": true`, `"flagLeech": true`, `"leechReason": "..."`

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
        role=f"Chunk {n:03d} Review",
        type_name="self",
        model="inherit",
    ),
)

for r in results:
    log(
        f"Chunk {r['chunk']:03d}: reviewed={r['reviewed']}, factChecks={r['factChecks']}, "
        f"leechesFlagged={r['leechesFlagged']}, "
        f"audioKept={r['audioKeptIds']}"
    )

print(json.dumps(results, indent=2))
