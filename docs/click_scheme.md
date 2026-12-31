# Click Scheme — Context-Aware FSRS-6 Interaction Model

MemoryPrime uses a **rhythm-tap navigation model** (working identically on screen taps and Bluetooth shutter clickers) with **separate command menus for Question Mode and Answer Mode**.

## Rhythm-Tap Gestures (500ms rapid-click window)

| Rapid Taps | Action |
|------------|--------|
| **1 tap (slow)** | Step **forward** through options (voice announces selected option) |
| **2 taps (rapid)** | **Execute** the selected option (or option **1** immediately if none selected) |
| **3 taps (rapid)** | Step **backward** through options (wraps to last option) |
| **4+ taps (rapid)** | **Cancel** selection |

Switching between Question and Answer automatically resets any pending menu selection to `0`.

## Question Mode Menu (6 Options)

Grading options (`Good`, `Bad`, `Easy`, `Hard`) are intentionally hidden on the Question side so you cannot grade before hearing the answer.

| Option | Voice / Badge | Action |
|--------|---------------|--------|
| **1** | **Proceed** | Flip from Question to Answer (also triggered by an immediate double tap) |
| **2** | **Hint** | Reveal next progressive initials/letter hint AND speak it aloud via TTS (NATO phonetic initials on Step 1) |
| **3** | **Back** | Undo to previous Answer |
| **4** | **Postpone** | Move note to end of queue |
| **5** | **Mark / Unmark** | Toggle review flag for AI review |
| **6** | **Delete** | Delete note from storage |

## Answer Mode Menu (8 Options)

Slots **3–6** remain identical to Question Mode for consistent muscle memory.

| Option | Voice / Badge | Action |
|--------|---------------|--------|
| **1** | **Good** | Normal recall (auto-capped to **Hard** if a light hint was used, or **Again** if a heavy hint revealed ≥50% / full answer) |
| **2** | **Bad** | Failed recall (`Again` — re-inserts card ~10 positions ahead for intra-session relearning) |
| **3** | **Back** | Undo back to Question |
| **4** | **Postpone** | Move note to end of queue |
| **5** | **Mark / Unmark** | Toggle review flag for AI review |
| **6** | **Delete** | Delete note from storage |
| **7** | **Easy** | Effortless recall (subject to hint-aware cap) |
| **8** | **Hard** | Difficult recall (capped to **Again** if a heavy hint revealed ≥50% / full answer) |

### FSRS-6 Grade Mapping (`Note.java` / `FsrsScheduler.kt`)

| FSRS Rating | Internal Grade | Hint-Aware Cap Rule |
|-------------|---------------|---------------------|
| **Again** | `1` | Forced if heavy hint used (≥50% of characters or full answer revealed) |
| **Hard** | `2` | Maximum passing grade if light hint used (Step 1 initials or <50% revealed) |
| **Good** | `4` | Unassisted normal recall |
| **Easy** | `5` | Unassisted effortless recall |
