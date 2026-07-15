# Opus Improvement Prompts for MemoryPrime

Copy-paste-ready prompts for a strong coding model (Opus/Fable) to improve this project.
Each prompt is self-contained and cites the exact files/lines involved (line numbers as of
2026-07-06). Ordered roughly by impact within each section.

---

## 1. Backup encryption & backup reliability

> **Status (2026-07-06): 1.1 implemented** (differently than proposed — as *parallel* options
> rather than replacing the existing flows): "Encrypted backup" and "Restore encrypted" in the
> More menu write/read AES-256 zip4j zips to a dedicated location, with the password managed
> in Settings → Encrypted backup (stored in EncryptedSharedPreferences). Wrong-password
> verification runs before the restore touches local data. Encrypted zips are validated with
> zip4j on every backup run so interrupted runs get repaired. 1.2–1.4 remain open for the
> legacy unencrypted flows.

### 1.1 Encrypt backup zips with a user-remembered password

> MemoryPrime backs up a SQLite database and thousands of small `.m4a` voice recordings as
> plain, unencrypted zips using `java.util.zip` (`app/src/main/java/com/md/MemPrimeManager.kt`,
> `zip()`), written to user-chosen SAF directories (often cloud-synced) by
> `app/src/main/java/com/md/workers/IncrementalBackupManager.kt`. Restore happens in
> `RestoreFromZipManager.kt` and `RestoreFromIncrementalDirectoryManager.kt`.
>
> Add password-based AES-256 encryption to all backup zips:
> 1. Add the `net.lingala.zip4j:zip4j` dependency and replace `java.util.zip.ZipOutputStream`
>    in `MemPrimeManager.zip()` with zip4j's `ZipOutputStream` using `EncryptionMethod.AES`,
>    `AesKeyStrength.KEY_STRENGTH_256`. Note the current code writes to a `FileOutputStream`
>    obtained from a SAF `ParcelFileDescriptor`, so keep the stream-based API (zip4j supports
>    wrapping an arbitrary `OutputStream`).
> 2. Password UX: the first time the user enables backup (in
>    `composeModes/BackupModeComposeManager.kt` / `SettingsModeComposeManager.kt`), prompt for
>    a passphrase twice (entry + confirmation) with a clear warning that losing it makes
>    backups unrecoverable. Persist it locally in `EncryptedSharedPreferences` (Jetpack
>    Security, backed by Android Keystore) so automatic/daily backups never re-prompt.
> 3. Restore UX: before restoring in `RestoreFromZipManager` /
>    `RestoreFromIncrementalDirectoryManager`, prompt for the passphrase (this is the
>    fresh-install case, so nothing is in Keystore yet). Verify it by attempting to read the
>    first zip entry before wiping/renaming `com.md.MemoryPrime` — currently
>    `restoreInBackground()` renames the data dir *before* opening the zip, which would brick
>    the local data on a wrong password. Validate first, then rename.
> 4. Backward compatibility: detect unencrypted legacy zips (zip4j can check
>    `LocalFileHeader.isEncrypted`) and restore them without a password, so old backups still work.
> 5. Speak/toast clear errors on wrong password ("Wrong backup password") via the existing
>    `TtsSpeaker` pattern rather than the current generic "Failed to restore files" catch.

### 1.2 Fix the Zip Slip path-traversal vulnerability in both unzip implementations

> `RestoreFromZipManager.unzip()` (`app/src/main/java/com/md/RestoreFromZipManager.kt:60-97`)
> and the duplicated `RestoreFromIncrementalDirectoryManager.unzip()` build output paths with
> `File(targetDirectory, ze.getName())` and never verify the canonical path stays inside
> `targetDirectory`. A malicious or corrupted zip with `../../` entries can write anywhere the
> app can (classic Zip Slip). Fix: after constructing the file, check
> `file.canonicalPath.startsWith(targetDirectory.canonicalPath + File.separator)` and throw a
> `SecurityException` otherwise. While there: deduplicate the two identical `unzip()` methods
> into one shared function, and stop swallowing exceptions — the current
> `catch (e: Exception) { TtsSpeaker.speak("Failed to restore files") }` makes a partial,
> corrupt restore look like success to the caller (the function returns normally and the caller
> announces "Restore finished").

### 1.3 Back up the SQLite database safely (WAL/journal, atomicity)

> `IncrementalBackupManager.backupOnBackground()`
> (`app/src/main/java/com/md/workers/IncrementalBackupManager.kt:154-215`) closes
> `NotesProvider.mOpenHelper` and then zips only the file literally named `memory_droid.db`,
> explicitly ignoring `memory_droid.db-journal` (and any `-wal`/`-shm` files if WAL mode is
> ever enabled). It also closes the open helper out from under any concurrent DB user, and
> `DbNoteEditor` separately opens the DB directly via `SQLiteDatabase.openDatabase()` in
> several places, so a write can be in flight during the copy.
>
> Make the database backup consistent and atomic:
> 1. Before copying, run `PRAGMA wal_checkpoint(TRUNCATE)` (or use SQLite's online backup via
>    `SQLiteDatabase.rawQuery("VACUUM INTO ?", ...)` to a temp file) instead of closing the
>    helper and hoping nothing else touches the file.
> 2. Zip the checkpointed snapshot, not the live file.
> 3. Write each backup zip to a temporary name (e.g. `database.zip.tmp`) and rename into place
>    only after `MemPrimeManager.zip()` returns true. Today the audio-dir logic *deletes* the
>    previous `NN.zip` before writing the new one (lines 306-345), so a crash or process death
>    mid-backup permanently loses that directory's only backup copy. The database path has a
>    `.last` rename dance but the audio zips have no such protection.
> 4. After writing, run the existing `isZipValidAndHasExpectedAudioFiles()` check on the new
>    zip unconditionally (not just with `runExtraValidation`) before deleting anything old.

### 1.4 Verify restore correctness and stop treating partial restores as success

> In `RestoreFromZipManager.restoreInBackground()` and
> `RestoreFromIncrementalDirectoryManager.restoreInBackground()`:
> - The return value of `memPrimeDir.renameTo(...)` is ignored; if the rename fails the unzip
>   then merges into a half-populated live directory.
> - `restoreFromZip()` announces "Restore finished" even when `restoreInBackground()` bailed
>   early ("Clear data first!", empty dir, unzip exception).
> - The incremental restore loops over every `*.zip` in the chosen tree in arbitrary
>   `listFiles()` order with no check that `database.zip` was present or that the number of
>   restored audio files matches the DB's note count.
>
> Refactor both to return a sealed result (success with file count / failure with reason),
> propagate it to the UI/TTS message, verify `database.zip` exists before starting, and after
> unzipping cross-check: open the restored DB, count notes with non-blank question/answer audio
> file names, and report how many referenced `.m4a` files are actually present on disk (reuse
> the file-existence logic from `AudioPlayer.preload`). This turns silent data loss into an
> actionable message.

---

## 2. Audio playback errors

> **Status (2026-07-06): 2.1–2.7 implemented.** 2.1–2.5 fixed in `AudioPlayer.kt` /
> `RevisionQueue.kt`. 2.6: new recordings use AAC-LC again, and Settings → Audio diagnostics
> has a per-codec playability scanner (`audio/AudioCompatibilityScanner.kt`). 2.7:
> `AudioRecorder.stop()` deletes the file when `MediaRecorder.stop()` fails and verifies
> playability before setting `isRecorded`. 2.8 (path derivation) remains open.

### 2.1 Fix the shadowed `LoudnessEnhancer` — it is created but never released (resource leak)

> In `app/src/main/java/com/md/AudioPlayer.kt:105-115`, `MediaPlayerForASingleFile.init` does:
> `val loudnessEnhancer = LoudnessEnhancer(mediaPlayer.audioSessionId)` — a *local* `val` that
> shadows the class property `loudnessEnhancer` declared at line 103. The property stays null,
> so `cleanup()` releases nothing and every created player leaks a system `AudioEffect`
> instance when the "increase loudness" setting is on. Android's effect instances are a
> limited global resource; leaking one per note played is a plausible root cause of the
> intermittent playback errors after long review sessions. Fix the assignment
> (`this.loudnessEnhancer = ...`), and audit `cleanup()` to release the enhancer *before*
> `mediaPlayer.release()` (releasing the session first can invalidate the effect).

### 2.2 Evict and release broken MediaPlayers from the LRU cache on error

> `AudioPlayer.suspendPlayReturningTrueIfLoadedFileChanged()`
> (`app/src/main/java/com/md/AudioPlayer.kt:149-218`) catches MediaPlayer errors (e.g. the
> documented error -38) and returns false — but the failed `MediaPlayerForASingleFile` remains
> in `fileToMediaPlayerCache`, still marked usable (`isCleanedUp == false`). Once a
> MediaPlayer enters the Error state, every subsequent `seekTo`/`start` on it fails, so that
> note's audio stays broken until the entry happens to be evicted. Fix: in the error path (and
> in the `OnErrorListener`), remove the entry from the cache and call `cleanup()`, then retry
> once with a freshly created player before giving up. Also reset `focusedPlayer` to null if
> it was the broken player.

### 2.3 Fix the cache evicting the currently playing player mid-playback

> `fileToMediaPlayerCache` (`AudioPlayer.kt:84-95`) is an `LruCache(20)` whose `entryRemoved`
> unconditionally calls `oldValue.cleanup()` → `mediaPlayer.release()`. Nothing prevents the
> *currently playing* `focusedPlayer` (or a player whose `awaitCompletion()` a coroutine is
> suspended on) from being evicted when `preload()` inserts the 21st entry — releasing a
> playing MediaPlayer triggers exactly the kind of sporadic playback error/hang being reported,
> and the suspended coroutine never resumes because the completion listener dies with the
> player. Fix: in `entryRemoved`, if `oldValue === focusedPlayer` (or it has a pending
> completion continuation), skip release and defer cleanup until the player loses focus; also
> resume any pending continuation with an exception so practice mode doesn't hang. Consider
> shrinking the cache — 20 simultaneously prepared MediaPlayers each hold an AudioTrack and
> native decoder resources, and some devices cap concurrent instances well below that.

### 2.4 Fix the completion/error listener races in `awaitCompletion`

> In `AudioPlayer.kt:180-203` the code calls `mediaPlayer.seekTo(0); mediaPlayer.start()` and
> only *afterwards* attaches `OnCompletionListener`/`OnErrorListener` inside
> `suspendCancellableCoroutine`. Two races:
> 1. A very short recording (or an immediate error) can complete before the listeners are
>    attached, so the continuation never resumes and the practice-mode loop in
>    `PracticeModeStateHandler` hangs forever on that note.
> 2. If the error listener fires after the completion listener already resumed (or vice
>    versa), the second `resume`/`resumeWithException` throws `IllegalStateException: Already
>    resumed`, crashing the app.
>
> Restructure: attach both listeners *before* `start()`, guard both callbacks with a single
> atomic "resumed" flag (or check `continuation.isActive`), clear both listeners in every exit
> path (the current cleanup lambda passed to `continuation.resume(mp) { ... }` only runs on
> *cancellation*, so listeners are never detached on the normal path), and add
> `continuation.invokeOnCancellation` to detach listeners and pause the player.

### 2.5 Release the MediaPlayer when construction/prepare fails

> `MediaPlayerForASingleFile.init` (`AudioPlayer.kt:105-134`) calls `setDataSource()` +
> `prepare()` in the constructor. If `prepare()` throws (corrupt/truncated m4a — which the
> recorder can produce, see 2.7), the exception propagates out of `preload()` and is caught in
> `suspendPlayReturningTrueIfLoadedFileChanged`, but the half-constructed `MediaPlayer()` is
> never `release()`d and any created `LoudnessEnhancer` leaks too. Wrap the init block so that
> on failure the MediaPlayer and enhancer are released before rethrowing. Also note
> `preload()` only catches `IOException`/`IllegalStateException` at the *call site in
> suspendPlay*; `RevisionQueue.preload()` (`app/src/main/java/com/md/RevisionQueue.kt:87-91`)
> calls `audioPlayer.preload()` with no try/catch at all, so a single corrupt next-note file
> crashes the preloading coroutine.

### 2.6 Investigate AAC_ELD encoding as a playback-compatibility source

> `AudioRecorder.start()` (`app/src/main/java/com/md/AudioRecorder.kt:101-147`) records with
> `MediaRecorder.AudioEncoder.AAC_ELD` in an MPEG_4 container (comment: "switched to this and
> tested just with the Shokz headphones. Be ready to revert."). AAC-ELD decode support in
> `MediaPlayer` is noticeably less uniform across devices/codec implementations than plain
> AAC-LC, and mixing old AAC-LC recordings with new AAC-ELD ones means playback errors would
> appear "sometimes" — only on newer notes. Write a small instrumented check (or a debug
> settings toggle) that decodes a sample of recordings with `MediaExtractor`+`MediaCodec`
> (reuse `app/src/main/java/com/md/audio/AudioDecoder.kt`) and reports per-codec failure
> counts; if AAC-ELD files fail on the current device, switch new recordings back to
> `AAC` (LC) at 44.1kHz and consider a one-time re-encode migration for ELD files.

### 2.7 Harden `AudioRecorder.stop()` so it can't leave notes pointing at deleted/corrupt files

> In `AudioRecorder.stop()` (`app/src/main/java/com/md/AudioRecorder.kt:56-88`):
> - If the recording is larger than 4MB it is silently deleted in the `finally` block, but
>   `isRecorded` handling then proceeds to the exists/size checks on a now-deleted file and
>   only toasts — the caller can still have saved the filename onto a Note, producing the
>   "Missing audio file" TTS at review time later (see the comment in `AudioPlayer.preload`
>   about exactly such a ghost file).
> - `recorder!!.stop()` failures are swallowed with `print(...)`, and `MediaRecorder.stop()`
>   throwing means the moov atom was never written — the file exists, passes the >4000-byte
>   check, but is unplayable. This is a direct source of intermittent playback errors.
>
> Fix: make `stop()` return a sealed result; on any stop/release exception delete the file and
> report failure so the note-creation flow (`composeModes/AddNoteComposeManager.kt` /
> `RecordAgainButton.kt`) never persists a filename whose file is missing or truncated. After a
> successful stop, validate playability cheaply (e.g. `MediaMetadataRetriever` duration > 0)
> before setting `isRecorded = true`.

### 2.8 Remove the sign-stripping assumption in audio path derivation

> `AudioPlayer.getAudioDirectory()` (`AudioPlayer.kt:232-246`) does
> `basename = basename.substring(1)` with the comment "Cut off the negative sign" — but
> filenames generated today by `AudioRecorder` (`System.currentTimeMillis() / 100` + suffix)
> are positive, so this silently drops the first *digit* and the directory is computed from a
> truncated number. It works only because writer and reader share the same bug. Make the
> function parse the numeric part robustly (strip an optional leading `-`, keep all digits),
> and add a unit test asserting old negative-style names and current names map to the same
> directories they map to today (backward compatibility with existing on-disk layout is
> mandatory — do NOT change where existing files resolve to).

---

## 3. Spaced repetition system mistakes

### 3.1 `daysSinceStart` is computed once and goes stale

> Note: the day boundary rolling over at a fixed UTC time (11:00 GMT anchor) rather than local
> midnight is **intended behavior** — do not change it (see the comment in
> `CategorySingleton.turnMilliSecondsIntoDaysSinceStart`).
>
> `CategorySingleton` (`app/src/main/java/com/md/CategorySingleton.java`) computes
> `daysSinceStart` once in its constructor and never refreshes it. If the app process stays
> alive past the day boundary (very common — it's kept resumed for screen-off review), no new
> cards become due until process restart, and `Note.process_answer()` /
> `processFsrsAnswer()` stamp `last_rep`/`next_rep` with a stale day.
> Fix: recompute days-since-start on every access (keeping the existing UTC-anchored
> `turnMilliSecondsIntoDaysSinceStart` math), or refresh it in
> `SpacedRepeaterActivity.onResume()` and before scheduling queries run. Preserve the existing
> `debugIncrementDay()`/`setDaysSinceStart()` testing hooks. Audit all callers of
> `getDaysSinceStart()`.

### 3.2 Off-by-one: cards scheduled for today are not due today

> `DbNoteEditor.getOverdue()` (`app/src/main/java/com/md/DbNoteEditor.kt:180-182`) selects
> `daysSinceStart > NEXT_REP`, and `Note.is_overdue()` (`provider/Note.java:161-166`) matches
> with `overDueDate > next_rep` — both strictly greater. A card whose `next_rep` equals today
> is not reviewable until tomorrow, so every interval is effectively +1 day beyond what SM-2/
> FSRS computed (`next_rep = daysSinceStart + newInterval`, `Note.java:307/378`). Meanwhile
> `is_due_for_retention_rep()` uses `>=`, so the codebase disagrees with itself. Decide the
> intended semantics (standard SRS: due when `today >= next_rep`), change both the SQL and
> `is_overdue()` consistently, and add unit tests covering a card reviewed today with interval
> 1 becoming due exactly tomorrow.

### 3.3 The last review of every session is never written to the rep-history table

> `PracticeModeStateHandler.applyGradeStatic()`
> (`app/src/main/java/com/md/modesetters/PracticeModeStateHandler.kt:338-356`) builds
> `lastNoteRep` for the note just graded but only inserts the *previous* `lastNoteRep` when the
> *next* grade arrives. The final rep before leaving practice mode / killing the app is never
> persisted. This history feeds `FsrsMigrator.replayHistory()`, so lost reps directly degrade
> FSRS migration accuracy. It also means an undo (`undoFromQuestionToAnswerMode`) leaves a
> stale `lastNoteRep` that gets inserted later even though the review was undone. Fix: insert
> the rep immediately in `applyGradeStatic` (the deferred-insert appears to exist only to
> support undo), and on undo delete/skip the pending rep instead. Add a flush on
> activity pause as a safety net.

### 3.4 Undo crashes on empty history and mismanages the queue

> `PracticeModeStateHandler.undoFromQuestionToAnswerMode()`
> (`PracticeModeStateHandler.kt:419-445`): when `lastNoteList` is empty it speaks "Nothing to
> undo" but does not return — the next line `lastNoteList.removeLast()` throws
> `NoSuchElementException` and crashes. Also review the rest of the undo path: it restores the
> cloned pre-grade note to the DB (good, the clone includes FSRS fields), but it decrements
> `notesPracticed`, re-adds the note to the queue front, and leaves `lastNoteRep` pending (see
> 3.3). Write instrumented/unit tests for: undo with empty history, undo immediately after a
> grade (note back at queue front with pre-grade `next_rep`, no rep row persisted), and
> double-undo.

### 3.5 Bring `FsrsScheduler` in line with the FSRS-5 spec

> `app/src/main/java/com/md/fsrs/FsrsScheduler.kt` deviates from FSRS-5
> (https://github.com/open-spaced-repetition/fsrs4anki/wiki/The-Algorithm) in ways that
> materially change scheduling:
> 1. **Missing linear damping in difficulty update** (`nextDifficulty`, lines 196-203): spec is
>    `D' = D + ΔD · (10 − D) / 9`; the code applies `ΔD` undamped, so difficulty saturates at
>    the 1/10 clamps far too fast.
> 2. **Wrong mean-reversion target**: spec reverts toward `D0(Easy)` (rating 4); the code uses
>    `initialDifficulty(Rating.Good)`.
> 3. **`shortTermReview` for Again** (lines 143-158) uses `stability * W[17]` instead of the
>    spec's uniform `S' = S · e^(w17 · (G − 3 + w18))`, and same-day reviews of *Review*-state
>    cards don't use the short-term formula at all (`longTermReview` with `elapsedDays = 0`
>    yields `retrievability = 1.0` → near-zero stability gain).
> 4. **Missing post-lapse cap**: after Again, spec caps new stability at
>    `min(S_forget, S_current)`; `forgetStability` output is used uncapped, so a lapse can
>    *increase* stability for high-stability cards.
> 5. **`firstReview` sends Hard to `Review`** (line 138); spec treats first-rating Hard as
>    still learning.
> 6. The inline comments on the `W` array (lines 18-38) mislabel several weights (e.g. w6/w7,
>    w10) — fix comments to match usage.
>
> Fix each against the spec, keep the parameter array, and add a unit-test file that pins
> expected stability/difficulty/interval values for a canonical review sequence (New→Good→
> Good→Again→Good with known elapsed days) computed from a reference FSRS implementation.

### 3.6 Fix FSRS bookkeeping in `Note.processFsrsAnswer()`

> `app/src/main/java/com/md/provider/Note.java:322-382`:
> 1. `acq_reps` is never incremented on the FSRS path, so `is_new()` (`acq_reps == 0 &&
>    ret_reps == 0`) can stay true after real FSRS reviews of an Again-graded card
>    (`ret_reps` only increments on pass) — and `is_new()` still gates the SM-2 fallback logic
>    and stats.
> 2. Every Again increments `lapses` even for cards in Learning that were never learned
>    (SM-2 counted only retention-phase lapses), inflating lapse stats.
> 3. On pass, `grade` is forced to 4 even for Hard(2)/Easy(5), losing the user's actual answer
>    for history and for `Rating.fromSm2Grade` on any future re-migration.
> 4. In Learning/Relearning the interval is forced to 0 with `grade = 4` on Hard — such a card
>    is neither an acquisition rep (`grade >= 2`) nor overdue today
>    (`daysSinceStart > next_rep` is false), so if the session ends it silently becomes due
>    tomorrow despite the "review again today" intent. Make the requeue-vs-due semantics
>    explicit and consistent with `applyGradeStatic`'s requeue logic
>    (`PracticeModeStateHandler.kt:382-395`).
> 5. `elapsedDays` treats `last_rep == 0` as "no previous review", but 0 is a valid day value
>    (2010-09-04); use `unseen`/`is_new()` instead.

### 3.7 Fix double-counting in FSRS migration scenario B

> `FsrsMigrator.partialReplay()` (`app/src/main/java/com/md/fsrs/FsrsMigrator.kt:92-111`)
> seeds the state from `mapFromSm2(note)` — which reflects the note's *final* SM-2 state after
> all reviews — and then replays the available rep history *on top of it*, counting those
> reviews twice and inflating stability. The synthetic baseline should approximate the state
> *before* the earliest available rep (e.g. seed stability from the earliest rep's recorded
> `interval` field rather than the note's current interval, and difficulty from easiness).
> Also in `migrateNote`, `sortedReps.size >= totalRepsInNote` misclassifies notes whose rep
> rows include acquisition reps but whose counters were reset — sanity-check with timestamps.
> Add tests: full-history replay equals partial-replay when the "partial" set is actually
> complete.

### 3.8 Interval noise is biased downward and never positive

> `Note.calculate_interval_noise()` (`provider/Note.java:115-136`) ports Mnemosyne's
> `random.randint` with `(int)` truncation: `(int)(2*Math.random()) - 1` yields only {-1, 0}
> (never +1), `(int)(6*Math.random()) - 3` yields {-3..2} (never +3), and for interval == 1
> `(int)(Math.random())` is always 0. All noise is biased toward shorter intervals. Use
> `Random.nextInt(bound)` to produce the intended symmetric ranges ({-1..1}, {-3..3},
> {-a..a}), and note the noise is (correctly) not applied on the FSRS path — decide whether
> FSRS intervals should also get fuzz like Anki's to prevent cards clumping on the same day.

### 3.9 Revision queue ordering and duplicate-note hygiene

> `RevisionQueue.populate()` (`app/src/main/java/com/md/RevisionQueue.kt:19-43`) concatenates
> overdue notes and acquisition notes, then sorts by
> `note.interval * 10000 + -note.priority`. Issues to review and fix with tests:
> 1. A note can satisfy both queries across a lapse boundary edge case? Verify `getOverdue`
>    (grade >= 2) and `getAquisitionReps` (grade < 2) are truly disjoint and add an
>    id-uniqueness assertion.
> 2. `interval` for FSRS Learning cards is 0 and priority defaults to 100, so all new/lapsed
>    cards tie at -100 and order degenerates to DB order; the TODO at line 30 ("restore
>    ability to have these go last") suggests acquisition reps were meant to come after
>    overdue reviews — implement that explicitly (e.g. sort key tuple: isAcquisition,
>    interval, -priority) instead of the magic 10000 multiplier.
> 3. `updateNote(keepQueueLocation=false)` re-adds a note even if it was not present
>    (`removeIf` then `add`), which is how `undoFromQuestionToAnswerMode` can duplicate a note
>    it also `addToFront`s — audit callers.

---

## 4. Cross-cutting quality prompts

### 4.1 Replace GlobalScope with structured concurrency

> `MemPrimeManager`, `IncrementalBackupManager`, `RestoreFromZipManager`,
> `RestoreFromIncrementalDirectoryManager`, and `BackupToUsbManager` all launch work in
> `GlobalScope`. A mid-backup process death or activity recreation leaves zips half-written
> with no cancellation or error propagation (see 1.3 atomicity). Convert backup/restore to
> `WorkManager` (`CoroutineWorker`) — the package `com.md.workers` already exists — with
> foreground notifications for long runs, unique-work names to prevent two backups racing over
> the same SAF files (`markAudioDirectoryWithUpdateTime` writing `updateTime.txt` async in
> `GlobalScope` while a backup enumerates the same directory is a live race), and
> `setExpedited`/constraints as appropriate.

### 4.2 Add a scheduler regression test suite

> There are effectively no unit tests (`app/src/test` has only the template
> `ExampleUnitTest.java`) for the code that decides when memories are reviewed. Add pure-JVM
> tests for: `FsrsScheduler` (pinned against reference values), `Note.process_answer` (SM-2
> transitions: new→acquisition→retention, lapse, easiness floor 1.3),
> `Note.processFsrsAnswer` (state/grade/next_rep bookkeeping), `FsrsMigrator` (all three
> scenarios), `CategorySingleton` day math across DST/timezones, `RevisionQueue`
> populate/update/undo interactions, and `AudioPlayer.getAudioDirectory` path mapping. These
> classes are already dependency-light; the main blocker is `CategorySingleton.getInstance()`
> statics inside `Note` — introduce an injectable clock/day provider as part of 3.1.

### 4.3 Stop swallowing database write failures

> `DbNoteEditor.update()` (`app/src/main/java/com/md/DbNoteEditor.kt:57-70`) catches all
> exceptions from the ContentResolver update and just `println`s — a failed write after
> grading means the review silently never happened (the queue moves on but `next_rep` is
> unchanged in the DB). Same pattern in `insert` (rethrows, good) vs `update` (swallows).
> Surface failures via `TtsSpeaker.error`/toast and return a boolean the callers
> (`applyGradeStatic`, undo, postpone) must check.
