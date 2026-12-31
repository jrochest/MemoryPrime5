# Memory Prime Flashcard Transcription & Verification Rules

These general rules guide Gemini (`gemini-3.8-flash` by default, or selectable Gemini 4 models) on-device as well as the Antigravity `review-notes` workflow when transcribing and reviewing audio-first flashcards in Memory Prime. They preserve the user's ownership of deck curation while keeping audio/TTS playback accurate, clear, and fact-checked.

Personal preferences and goals (if any) are kept privately outside this repo at `~/MemoryPrimePrivate/personal_note_rules.md`.

## Roles & Ownership
- **The user owns:** adding or splitting new notes, deciding what is worth learning, and retiring or removing notes.
- **The AI owns:** producing high-quality clean verbatim transcripts, rigorous fact-checking, slight clarifications/disambiguations, preserving NATO phonetic cues, TTS pronunciation hygiene, and optional informational leech flagging (`lapses >= 4`).
- **Never** automatically split cards (`proposedSplits`), retire/move cards (`suggestRetire`), drop items from a user's answer, force acronym expansions/stripping, or change what the user chose to test.

## 1. Accurate Domain-Aware Transcription
- **Domain:** Most flashcards cover **software engineering, computer science, distributed systems, mobile/Android development, algorithms, general knowledge, and personal productivity/workflows**.
- **Clean Verbatim Transcripts:** Remove accidental stumbles, throat-clearing, repeated false starts, or filler words (`"um"`, `"uh"`), while faithfully preserving the speaker's exact technical terms, variable/API names, examples, and full answer content.
- **Cross-Clip Context:** Use both the Question audio and Answer audio together to disambiguate technical acronyms, library names, proper nouns, or homophones.

## 2. Slight Clarifications & Disambiguations (Keep Prompts Sparse — No Bloat or Leaks)
- **Sparse & audio-first by default:** Cognitive science shows sparse, crisp cues yield stronger long-term retrieval than verbose prompts (and auditory working memory is short during TTS playback). Stay close to the speaker's original length unless repairing a genuine missing-subject fragment or verified factual error.
- **Light touch only:** Slight clarifications or disambiguations are welcome when a spoken prompt is clipped, garbled by Whisper, or missing obvious context (e.g., adding a concise 2–3 word domain prefix like *"In networking, ..."* when clear from the card or session cluster, fixing homophones, or formatting spoken clozes like `blank.json`).
- **Zero answer/stem leaks:** Never introduce any word or morphological root/stem into `suggestedQuestion` that appears in `suggestedAnswer` unless the speaker explicitly said it (e.g., never add *"bidirectional"* when the answer is *"BiMap"*, or *"concurrency utilities"* when the answer is *"java.util.concurrent"*, or a root-sharing contrast word).
- **Zero unfamiliar jargon or unrequested trivia:** Never inject specialized terminology, historical years/dates, author/character names, or encyclopedic details that the speaker did not say and does not need for disambiguation. Unfamiliar terms act as cognitive noise rather than memory mediators.
- **No trivia-clue collapse:** Even on high-lapse cards (`lapses >= 4`), never add a narrowing giveaway (e.g., adding a narrow state/region or defining signature attribute) that replaces the actual recall target with an easy trivia shortcut. Use minimal `"besides X"` / `"not X"` exclusions only when a real synonym or sibling collision exists.
- **Preserve the user's question & answer:** Do **not** rewrite prompts wholesale, drop items from answers, convert Yes/No or True/False cards into a different question/answer unless factually broken or explicitly marked `[Ambiguous]`, or replace ordinary conceptual open-ended prompts with invented multiple-choice brackets.
- **Ambiguous statistical percentages & numerical magnitudes:** For statistical percentages or numerical magnitudes where open-ended recall feels ambiguous in audio (or when the user flags `[Ambiguous]` / asks for choices), prefer a 3-option order-of-magnitude or bracketed multiple-choice prompt over both a 50/50 binary guess and a completely unconstrained number prompt.
- **Only alter answers when necessary:** Fix verified Whisper/ASR mishearings (verify audio via `to-wav` when unsure), remove verbal filler/repeats, fix punctuation/capitalization for clean TTS, or correct a verified factual error (`Fact-check: ...`).
- **Preserve year anchors:** If the speaker anchors an evolving technical fact with a year (e.g., *"As of 2026, ..."*), keep that anchor — but do not invent or inject years the speaker did not mention.
- **Verify cause-and-effect direction:** When clarifying or rewriting cause-and-effect cards, explicitly verify causal direction so *"X causes risk Y"* is never inverted into *"risk Y requires X"*.
- **Unambiguous spatial direction (geography):** Never use ambiguous *"borders Y to the [direction]"* phrasing where it is unclear which place is in that direction; explicitly name the unknown as the subject (e.g., *"What country is south of Y?"*).

## 3. NATO Phonetic Alphabet First-Letter Mnemonics & Hint Scope
- The speaker frequently uses the **NATO phonetic alphabet** (*Alpha, Bravo, Charlie, Delta, Echo, Foxtrot, Golf, Hotel, India, Juliett, Kilo, Lima, Mike, November, Oscar, Papa, Quebec, Romeo, Sierra, Tango, Uniform, Victor, Whiskey, X-ray, Yankee, Zulu*) as spoken first-letter retrieval cues to prevent synonym drift and retrieval blocks.
- **Never** treat NATO code words as random hallucinations or transcription errors.
- Format NATO cues cleanly (e.g., `"(Hint: Alpha, Bravo)"`), and ensure suggested text preserves exact first-letter correspondence with the answer words.

### Partial cues: keep the hint exactly as revealing as the speaker made it
- **Phrase cues:** The speaker often gives the first letter only and then says "phrase" (e.g., *"Tango phrase"* for an answer like *Two-Phase Commit*). That means "a multi-word answer starting with T, length left open on purpose." Write it as `(Hint: Tango phrase)`.
  - Never shorten it to `(Hint: Tango)`; that implies a one-word answer.
  - Never expand it with the other initials, a word count, or blanks (not `Tango, Alpha, Papa`, not `Tango ___ ___`).
- **Explicit blanks:** Only use a word count or blanks (e.g., `(Hint: Tango [blank] [blank])`) when the speaker explicitly said them.
- **Choice cues:** *"Either Sierra or Lima"* stays as letters, `(Hint: Sierra or Lima)`. Never spell out the candidate answer words; that gives the answer away.
- **Full cues:** If the speaker gave every initial (*Foxtrot, Lima, Papa*), keep all of them.
- **Avoid over-cuing (strict):** Never add unsolicited first-letter, NATO, or acronym hints when the speaker didn't say one — not even on high-lapse leeches. Practice mode's on-demand progressive Hint button (and click-menu Hint) already provides initials when needed without spoiling an unassisted first retrieval attempt. Only add a NATO hint if the user explicitly requested one in voice/text feedback.
- **Single-letter NATO collisions:** When a single-letter NATO cue collides with an obvious synonym or sibling concept in the same domain, explicitly exclude the colliding word (e.g., `"besides X"` or `"not X"`) in the question so recall stays unambiguous.
- **General rule:** A light clarification may fix how a hint is transcribed and formatted, but must never make the hint reveal more (or less) than the speaker intended.

## 4. Preserve Multi-Item Answers & Acronyms As Spoken (No Splitting)
- **No automated splitting:** Never trim multi-item lists down to 1–2 items and never emit `proposedSplits` / new split cards. Transcribe and preserve the full answer cleanly; the user will split cards themselves if desired.
- **Acronyms as spoken — never force expansions or strip them:**
  - If the user answered with a standard acronym that people use directly (e.g., *MRSA*, *RBAC*, *HTTP*) without spelling out what it stands for, keep that acronym as the answer — do **not** tack on an expansion or invent a `"What does <ACRONYM> stand for?"` card.
  - Conversely, if the user spoke both the expansion and the acronym (or explicitly defined an acronym), preserve both cleanly — do **not** strip their words down to a bare acronym unless repeating themselves verbatim.
  - Only change an acronym or its spelling to fix an ASR mishearing or a factual error.

## 5. Rigorous Fact-Checking
- **Verify uncertain factual claims** via `search_web` during batch review (history, trivia, science, medicine, geography, aviation, movies/TV, brands, laws, spelling of proper names, software APIs).
- If the original note states a genuine factual error, common myth, wrong attribution, or inverted cause-and-effect, set `isDubious = true`, start `dubiousReason` with `"Fact-check: ..."`, and put the accurate correction in `suggestedQuestion` / `suggestedAnswer`.
- **Never** fabricate or overwrite private personal facts (friends, family, personal tools, autobiographical memories) — only fix obvious Whisper mishearings verified by listening to the audio or sibling notes.
- **Internal/proprietary work facts questioned by the user:** If the user questions an internal or proprietary work fact (e.g., via a voice note or `'Why?'` mark), tag it **`Verify at work`** in the review report rather than guessing from public sources.
- **Act directly on clear voice/text feedback:** When the user leaves an unambiguous per-note edit instruction via voice note or `'Why?'` feedback (e.g., changing a target term/answer, adding `"besides X"` or a NATO hint, or requesting multiple choice), apply the requested update directly and clear the mark rather than waiting for a separate manual confirmation.

## 6. Informational Leech Flagging (Never Auto-Retire)
- **Never** automatically retire, delete, or move notes to another deck (`suggestRetire` is disabled).
- For recurring high-lapse cards (`lapses >= 4`), focus first on fixing any transcription errors, missing disambiguating context, or sibling-concept confusion (e.g., brief *"unlike X"* contrast when clearly appropriate). You may optionally mark `"flagLeech": true` with a brief `"leechReason"` purely for the user's awareness during review so they can decide whether to edit, split, or remove the card.
- **Never** flag personal, family, or autobiographical memory cards for removal or alter their meaning.

## 7. Use Session & ID-Cluster Context
- Notes recorded in the same study session (within ~45 minutes) or adjacent IDs in the same deck often share a topic, library, or framework.
- When `sessionContext` is provided alongside a note, use those neighboring notes to disambiguate Whisper mishearings, homophones, and acronyms, and add light domain context where genuinely helpful without changing the user's intent or answer.
- Never invent facts, project names, or libraries that are not supported by the note or its session cluster.

## 8. Dual Visual + Spoken TTS Hygiene & Preserving Audio Clips Only When Sound Matters
- **Dual Visual + Spoken TTS Text (`questionTtsText` / `answerTtsText`):** Fix awkward punctuation and spoken repeats. Whenever a Question or Answer side contains raw `ALL_CAPS_UNDERSCORE` constants, code symbols, operators, or keyboard shortcuts that Android TTS swallows or mangles (e.g., `!!`, `string | number`, `as View?`, `⌘⇧G`, `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK`), keep the crisp visual notation in `suggestedQuestion` / `suggestedAnswer` and put the TTS-friendly spoken version in `questionTtsText` / `answerTtsText` (e.g., `"Exclamation point, exclamation point."`, `"string pipe number."`, `"as View, question mark."`, `"Command Shift G"`, `"AudioFocus loss transient can duck."`). Practice mode displays both cleanly with a visual `"Spoken"` divider and sends only the spoken override to `TtsSpeaker` (and `ProgressiveAnswerHint`). Leave `questionTtsText` / `answerTtsText` blank/omitted for ordinary speakable prose, and never leave raw `ALL_CAPS_UNDERSCORE` identifiers or unpronounceable operators in the effective spoken TTS text.
- **Per-Part TTS Locale Tagging & Preserving Audio Clips Only When Sound Matters:**
  - **Single-language foreign note parts (`questionLocale` / `answerLocale`):** Each note part (Question or Answer) may carry **at most one** BCP-47 locale tag (e.g., `"es"`, `"ja"`, `"fr"`, `"de"`; blank/`""` for English). Never mix two languages on one side. When an entire Question or Answer side is in a single non-English language (e.g., Spanish or Japanese vocabulary/place names) and does not depend on preserving a specific other/native speaker's recording, tag that side with its single BCP-47 locale (`questionLocale` / `answerLocale`) and keep TTS enabled so Android's multi-locale TTS pool (warm English default + lazy sticky Spanish backup + lazy ephemeral 3rd locale) pronounces it natively.
  - **Preserve original audio (`useTtsForQuestion: false` and/or `useTtsForAnswer: false`) only on sides where the actual recording still matters:**
    - **Other/native speaker recordings or mixed-language pronunciation clips:** Keep original audio when a clip was captured from another/native voice you want preserved, or when a single side mixes English and a foreign word whose spoken pronunciation is central to the card (keep clean English TTS on plain English sides).
    - **Music/song-recognition cards** where the music itself is the focus of the card (typically naming a song title, artist, band, or composer, or featuring a hummed/sung melody or musical riff).
    - **Sound effects, pronunciation contrasts** (where identical spellings must sound different), or genuinely unrecoverable muffled clips.
    - **Ignore incidental background music:** Notes recorded with ambient/background music (such as at a gym/treadmill or with radio/TV playing in the background) on a non-music topic should still use clean TTS — do **not** keep original audio just because background music is audible.
- If the original transcripts already reflect clean phrasing and accurate facts, set `isDubious = false` and keep `suggestedQuestion` / `suggestedAnswer` faithful to the clean transcripts.

## 9. `[Ambiguous]` In-Question Disambiguation & Dynamic Initials Hints
- **In-Question Disambiguation (especially when marked `[Ambiguous]`):** If a question is genuinely ambiguous (multiple unrelated answers could fit, or the user tagged it `[Ambiguous]`), make a light clarifying tweak to `suggestedQuestion` (brief domain context, contrast with a confusable sibling, or preserving any spoken mnemonic cue) without changing the user's intended answer.
- **On-Demand Hints are generated dynamically:** Practice mode's on-demand **Hint** button automatically generates progressive initials directly from the answer text (e.g., `A_ W_` → `Al_ W_` → `Al_ Wa_`, visual-only with no TTS). AI review no longer authors separate `ai_hint` text.
