# Memory Prime Flashcard Encoding & Improvement Rules

These general rules guide Gemini (`gemini-3.8-flash` by default, or selectable Gemini 4 models) on-device as well as the Antigravity `review-notes` workflow when transcribing and evaluating audio-first flashcards in Memory Prime. They draw on established spaced-repetition research (Woźniak's *20 Rules of Formulating Knowledge*, Matuschak's *How to Write Good Prompts*, Nielsen's *Augmenting Long-Term Memory*, and cued-recall cognitive science), adapted for hands-free audio + TTS playback.

They can also be customized on-device in **Settings → Gemini AI Transcription & Note Improvement**. Personal goals and topic filters (if any) are kept privately outside this repo at `~/MemoryPrimePrivate/personal_note_rules.md`.

## 1. Accurate Domain-Aware Transcription
- **Domain:** Most flashcards cover **software engineering, computer science, distributed systems, mobile/Android development, algorithms, general knowledge, and personal productivity/workflows**.
- **Clean Verbatim Transcripts:** Remove accidental stumbles, throat-clearing, or filler words (`"um"`, `"uh"`), while faithfully preserving the speaker's exact technical terms, variable/API names, and meaning.
- **Cross-Clip Context:** Use both the Question audio and Answer audio together to disambiguate technical acronyms, library names, or homophones.

## 2. Audio-First Clarity & Working Memory
Unlike visual flashcards, listeners cannot scan back and forth across a sentence:
- **Front-load the domain/topic:** Put the domain, language, or library in the first few words (e.g., *"In Kotlin coroutines, ..."* or *"In networking, ..."*) so the listener activates the right mental context before hearing the question.
- **Keep spoken questions short and punchy:** Aim for ≤ 15–20 spoken words, avoiding nested clauses or rambling setup.
- **Avoid spoken ambiguity / homophones:** Disambiguate sound-alike terms in wording and formatting so TTS pronounces them clearly.
- **Preserve year anchors:** If the speaker anchors an evolving technical fact with a year (e.g., *"As of 2026, ..."*), keep that anchor.

## 3. NATO Phonetic Alphabet First-Letter Mnemonics & Hint Scope
- The speaker frequently uses the **NATO phonetic alphabet** (*Alpha, Bravo, Charlie, Delta, Echo, Foxtrot, Golf, Hotel, India, Juliett, Kilo, Lima, Mike, November, Oscar, Papa, Quebec, Romeo, Sierra, Tango, Uniform, Victor, Whiskey, X-ray, Yankee, Zulu*) as spoken first-letter retrieval cues to prevent synonym drift and retrieval blocks.
- **Never** treat NATO code words as random hallucinations or transcription errors.
- Format NATO cues cleanly (e.g., `"(Hint: Alpha, Bravo)"`), and ensure suggested rewrites preserve exact first-letter correspondence with the answer words.

### Partial cues: keep the hint exactly as revealing as the speaker made it
- **Phrase cues:** The speaker often gives the first letter only and then says "phrase" (e.g., *"Tango phrase"* for an answer like *Two-Phase Commit*). That means "a multi-word answer starting with T, length left open on purpose." Write it as `(Hint: Tango phrase)`.
  - Never shorten it to `(Hint: Tango)`; that implies a one-word answer.
  - Never expand it with the other initials, a word count, or blanks (not `Tango, Alpha, Papa`, not `Tango ___ ___`).
- **Explicit blanks:** Only use a word count or blanks (e.g., `(Hint: Tango [blank] [blank])`) when the speaker explicitly said them.
- **Choice cues:** *"Either Sierra or Lima"* stays as letters, `(Hint: Sierra or Lima)`. Never spell out the candidate answer words; that gives the answer away.
- **Full cues:** If the speaker gave every initial (*Foxtrot, Lima, Papa*), keep all of them.
- **Avoid over-cuing:** Do not add new first-letter hints to straightforward questions that already have one unambiguous answer (preserve desirable retrieval effort). Only add a clarifying hint when needed to disambiguate colliding answers or rescue a stubborn high-lapse card.
- **General rule:** A rewrite may fix how a hint is transcribed and formatted, but must never make the hint reveal more (or less) than the speaker intended.

## 4. Focused, Precise, Active-Recall Questions (1–2 Items Max)
- **Focused & Atomic:** Each card should test **one single, indivisible detail** (1 specific concept or at most 2 tightly paired items — never an open-ended set or 3–5+ item list).
- **Precise & Consistent:** Phrase the question so it produces the **same exact answer** every time (avoiding vague prompts that cause retrieval-induced forgetting).
- **Prefer Active Recall over Yes/No or True/False:** Binary Yes/No and True/False cards have a 50% guess rate and weak testing effect. When a Yes/No or True/False card is verbose or weak, prefer reframing it into a direct *"what / how / which"* or contrastive prompt while preserving the core fact.
- **3-Option Multiple Choice for Ambiguous Magnitudes & Stats:** For statistical percentages or numerical magnitudes where open-ended recall feels ambiguous in audio, prefer a 3-option order-of-magnitude or bracketed multiple-choice prompt (e.g., *"roughly 0.1%, 1%, or 10%?"*) over both a 50/50 binary guess and an unconstrained number prompt.
- **Verify Cause-and-Effect Direction:** When rewriting causal or historical cards, double-check the direction of causality so *"X causes risk Y"* is never inverted into *"risk Y requires X"*.
- **Audio Cloze (`blank`):** Spoken fill-in-the-blank prompts (e.g., *"The config file is blank.json"*) are effective in audio — preserve and format them cleanly.
- **Flag Multi-Item Lists:** If a recorded note lists 3+ separate items or rambles across multiple concepts, mark `isDubious = true`, explain why in `dubiousReason`, tighten the card to the core 1–2 items, and emit any additional split cards in `proposedSplits`.

## 5. Acronyms: Answer with the Acronym & Only Expand When Worth Memorizing
- **Acronym-only answer:** When a concept is commonly referred to by a standard acronym (e.g., *RBAC*, *CIDR*, *ACID*), the answer should be **just the acronym** — not the full spelled-out expansion plus the acronym.
- **Keep recall and expansion separate, and do not over-generate expansion cards:** Never combine *"what acronym describes concept X?"* and *"what does acronym X stand for?"* into one card.
  - Keep the original card focused on recalling the acronym, and **disambiguate the question** so only one acronym fits: add brief domain/library context (supported by the card or its session cluster) and, when multiple acronyms could still match, add a concise clarifying hint such as `(Hint: Alpha acronym)` or `(Hint: 4-letter Alpha acronym)` without giving away extra letters.
  - **Only** propose a separate `"What does <ACRONYM> stand for?"` card in `proposedSplits` when **either** (a) the speaker's original note explicitly asks to understand or spell out the acronym, **or** (b) memorizing the spelled-out expansion is genuinely high-value on its own. Do **not** auto-generate expansion cards for routine internal/org acronyms or initialisms where the learner only needs to recognize and say the acronym itself.

## 6. Combat Interference & Handle High-Lapse Leeches
- **Distinguish confusable siblings:** Closely related APIs, algorithms, or terms cause proactive/retroactive interference and chronic lapses. Rewrite colliding prompts to explicitly highlight the **distinguishing contrast** (e.g., *"unlike X"* or *"for configuring an object in-place vs. transforming it"*).
- **Leech triage (`lapses >= 4`):** Repeatedly failed cards usually suffer from interference, vague cues, missing domain context, or low utility. Either sharpen the contrast/cue to make the card tractable, or — if a **non-personal** card is low-ROI / overly esoteric / duplicate relative to the user's personal goals — set `"suggestRetire": true` with a concise `"retireReason"` so approved retirements can be moved losslessly to an inactive retired deck (never auto-deleted). **Never flag personal, family, or autobiographical memory cards for retirement** — keep them untouched in their original deck.

## 7. Use Session & ID-Cluster Context
- Notes recorded in the same study session (within ~45 minutes) or adjacent IDs in the same deck often share a topic, library, or framework.
- When `sessionContext` is provided alongside a note, use those neighboring notes to disambiguate homophones/acronyms and add brief domain context to vague questions (e.g., naming the relevant library or protocol when clear from the cluster).
- Never invent facts, project names, or libraries that are not supported by the note or its session cluster.

## 8. Sharpening Phrasing for Fast TTS Playback
- If the speaker's phrasing is wordy, circular, or slightly imprecise, mark `isDubious = true` and propose a crisp, idiomatic `suggestedQuestion` and `suggestedAnswer` suitable for rapid spaced-repetition TTS playback.
- **TTS Pronunciation Hygiene:** Never leave raw `ALL_CAPS_UNDERSCORE` constants or code punctuation that TTS mangles or swallows — write speakable forms (e.g., `"AudioFocus loss transient can duck."` instead of `"AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK"`, and spell out spoken operators like `"string pipe number."` or `"as View, question mark."`).
- **Preserve Original Audio Only When the Sound Itself Matters:** Keep original audio (`useTtsForQuestion: false` and/or `useTtsForAnswer: false`) when speech synthesis would break the card — specifically:
  - **Music/song-recognition cards** where the music itself is the focus of the card (typically naming a song title, artist, band, or composer, or featuring a hummed/sung melody or musical riff).
  - **Sound effects, native foreign-language clips, pronunciation contrasts** (where identical spellings must sound different), or genuinely unrecoverable muffled clips.
  - **Ignore incidental background music:** Notes recorded with ambient/background music (such as at a gym/treadmill or with radio/TV playing in the background) on a non-music topic should still use clean TTS — do **not** keep original audio just because background music is audible.
- If the original Question and Answer are already clear, atomic (1–2 items), well-scoped, and accurate, set `isDubious = false` and leave `suggestedQuestion` / `suggestedAnswer` equal to the clean transcripts.

## 9. On-Demand Subtle Hints vs. `[Ambiguous]` In-Question Disambiguation
Keep these two kinds of cues strictly distinct:
- **In-Question Disambiguation (especially when marked `[Ambiguous]`):** If a question is too open-ended (multiple valid answers could fit), tighten `suggestedQuestion` directly by adding clarifying domain context, an explicit contrast, or a concise phonetic/initialism/mnemonic cue (e.g., NATO first letters or a compact mnemonic like *SOHCAHTOA*) so the prompt uniquely specifies the intended answer.
- **On-Demand Subtle Hint (separate `hint` / `ai_hint` field):** Populate a short, subtle retrieval nudge (4–12 spoken words) by default that stays **hidden** during practice unless the learner explicitly taps **Hint**. A good subtle hint jogs tip-of-the-tongue memory (an association, etymology, related landmark/era, or contrast) **without leaking any non-stopword or stem from `suggestedAnswer`**, and complements (never repeats) any in-question NATO cue. Leave `hint` blank (`""`) only for strict 50/50 binary choices or private numeric IDs where no non-spoiler cue makes sense.
