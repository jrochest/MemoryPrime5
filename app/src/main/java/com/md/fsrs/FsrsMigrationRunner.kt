package com.md.fsrs

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.md.DbContants
import com.md.provider.AbstractNote
import com.md.provider.AbstractRep
import com.md.provider.Note

/**
 * One-time batch migration runner that converts all SM-2 notes to FSRS state.
 *
 * Features:
 * - Pre-migration validation (schema presence, note counts)
 * - Post-migration validation (value range checks per note)
 * - Detailed MigrationReport with per-scenario counts
 * - Full rollback via [rollbackAll]
 * - Results persisted to SharedPreferences for later inspection
 */
object FsrsMigrationRunner {

    private const val TAG = "FSRS"
    private const val PREFS_NAME = "fsrs_migration"
    private const val KEY_MIGRATION_COMPLETED = "migration_completed"
    private const val KEY_MIGRATION_TIMESTAMP = "migration_timestamp_ms"
    private const val KEY_REPORT_JSON = "migration_report"
    private const val KEY_FSRS6_SYNC_VERSION = "fsrs6_sync_version"
    private const val CURRENT_FSRS6_SYNC_VERSION = 1

    /**
     * Migration result for a single note.
     */
    data class NoteResult(
        val noteId: Int,
        val scenario: String,        // "A", "B", "C"
        val stability: Double,
        val difficulty: Double,
        val state: Int,
        val valid: Boolean,
        val errorMessage: String? = null,
    )

    /**
     * Summary of the entire migration batch.
     */
    data class MigrationReport(
        val totalNotesFound: Int = 0,
        val totalMigrated: Int = 0,
        val totalFailed: Int = 0,
        val totalSkippedAlreadyMigrated: Int = 0,
        val scenarioACounts: Int = 0,  // Full history replay
        val scenarioBCounts: Int = 0,  // Partial history
        val scenarioCCounts: Int = 0,  // No history (heuristic)
        val validationErrors: MutableList<String> = mutableListOf(),
        val failedNoteIds: MutableList<Int> = mutableListOf(),
        val durationMs: Long = 0,
    ) {
        fun toLogString(): String = buildString {
            appendLine("═══ FSRS Migration Report ═══")
            appendLine("Total notes found:      $totalNotesFound")
            appendLine("Successfully migrated:  $totalMigrated")
            appendLine("Failed:                 $totalFailed")
            appendLine("Already migrated:       $totalSkippedAlreadyMigrated")
            appendLine("───────────────────────────")
            appendLine("Scenario A (full replay):  $scenarioACounts")
            appendLine("Scenario B (partial):      $scenarioBCounts")
            appendLine("Scenario C (heuristic):    $scenarioCCounts")
            appendLine("───────────────────────────")
            appendLine("Duration:               ${durationMs}ms")
            if (validationErrors.isNotEmpty()) {
                appendLine("───────────────────────────")
                appendLine("Validation warnings (${validationErrors.size}):")
                validationErrors.take(20).forEach { appendLine("  ⚠ $it") }
                if (validationErrors.size > 20) {
                    appendLine("  ... and ${validationErrors.size - 20} more")
                }
            }
            if (failedNoteIds.isNotEmpty()) {
                appendLine("Failed note IDs: ${failedNoteIds.take(20)}")
            }
            appendLine("═════════════════════════════")
        }

        fun toPrefsJson(): String = buildString {
            append("{")
            append("\"totalNotesFound\":$totalNotesFound,")
            append("\"totalMigrated\":$totalMigrated,")
            append("\"totalFailed\":$totalFailed,")
            append("\"scenarioA\":$scenarioACounts,")
            append("\"scenarioB\":$scenarioBCounts,")
            append("\"scenarioC\":$scenarioCCounts,")
            append("\"validationErrors\":${validationErrors.size},")
            append("\"durationMs\":$durationMs")
            append("}")
        }
    }

    // ─── Public API ─────────────────────────────────────────────────────

    /**
     * Check if migration has already completed on this device.
     */
    fun isMigrationCompleted(context: Context): Boolean {
        return getPrefs(context).getBoolean(KEY_MIGRATION_COMPLETED, false)
    }

    /**
     * Migrate all unmigrated notes to FSRS state.
     * Skips if migration was already completed.
     *
     * @param context Android context.
     * @return MigrationReport with full details.
     */
    fun migrateAll(context: Context): MigrationReport {
        if (isMigrationCompleted(context)) {
            Log.i(TAG, "FSRS migration already completed, skipping.")
            return MigrationReport()
        }

        val startTime = System.currentTimeMillis()
        val report = MigrationReport()
        var db: SQLiteDatabase? = null

        try {
            db = SQLiteDatabase.openDatabase(
                DbContants.getDatabasePath(),
                null,
                SQLiteDatabase.OPEN_READWRITE
            )

            // ── Pre-migration validation ──
            if (!validateSchema(db, report)) {
                Log.e(TAG, "Schema validation failed, aborting migration.")
                return report
            }

            // Count total notes
            val totalCursor = db.rawQuery("SELECT COUNT(*) FROM notes", null)
            val totalNotes = if (totalCursor.moveToFirst()) totalCursor.getInt(0) else 0
            totalCursor.close()

            // Count unmigrated notes
            val unmigratedCursor = db.rawQuery(
                "SELECT COUNT(*) FROM notes WHERE ${AbstractNote.FSRS_STABILITY} < 0", null
            )
            val unmigratedCount = if (unmigratedCursor.moveToFirst()) unmigratedCursor.getInt(0) else 0
            unmigratedCursor.close()

            (report as MigrationReport).let {
                // We'll build the report inline since data class is immutable on fields we
                // need to update. Using a mutable approach instead.
            }

            var totalFound = unmigratedCount
            var totalMigrated = 0
            var totalFailed = 0
            var scenarioA = 0
            var scenarioB = 0
            var scenarioC = 0
            val validationErrors = mutableListOf<String>()
            val failedIds = mutableListOf<Int>()

            Log.i(TAG, "Starting FSRS migration: $unmigratedCount of $totalNotes notes to migrate")

            // ── Begin transaction for atomicity ──
            db.beginTransaction()
            try {
                // Select only the columns we need (not SELECT *) and batch
                // to avoid CursorWindow overflow on large collections.
                val BATCH_SIZE = 500
                val columns = "${Note._ID}, ${Note.EASINESS}, ${Note.GRADE}, " +
                        "${Note.LAST_REP}, ${Note.NEXT_REP}, ${Note.ACQ_REPS}, " +
                        "${Note.RET_REPS}, ${Note.LAPSES}, ${Note.UNSEEN}"
                var offset = 0
                var hasMore = true

                while (hasMore) {
                    val notesCursor = db.rawQuery(
                        "SELECT $columns FROM notes WHERE ${AbstractNote.FSRS_STABILITY} < 0 " +
                                "LIMIT $BATCH_SIZE OFFSET $offset", null
                    )

                    if (notesCursor.count == 0) {
                        notesCursor.close()
                        hasMore = false
                        break
                    }

                    while (notesCursor.moveToNext()) {
                        val noteId = notesCursor.getInt(notesCursor.getColumnIndexOrThrow(Note._ID))
                        try {
                            val result = migrateOneNote(db, notesCursor, noteId)

                            // ── Post-migration validation per note ──
                            val errors = validateResult(result)
                            if (errors.isNotEmpty()) {
                                validationErrors.addAll(errors)
                            }

                            if (result.valid) {
                                db.execSQL(
                                    "UPDATE notes SET " +
                                            "${AbstractNote.FSRS_STABILITY} = ${result.stability}, " +
                                            "${AbstractNote.FSRS_DIFFICULTY} = ${result.difficulty}, " +
                                            "${AbstractNote.FSRS_STATE} = ${result.state} " +
                                            "WHERE ${Note._ID} = $noteId"
                                )
                                totalMigrated++
                                when (result.scenario) {
                                    "A" -> scenarioA++
                                    "B" -> scenarioB++
                                    "C" -> scenarioC++
                                }
                            } else {
                                totalFailed++
                                failedIds.add(noteId)
                                Log.w(TAG, "Note $noteId: invalid result, skipping: ${result.errorMessage}")
                            }
                        } catch (e: Exception) {
                            totalFailed++
                            failedIds.add(noteId)
                            Log.e(TAG, "Failed to migrate note $noteId: ${e.message}", e)
                        }

                        // Progress logging every 100 notes
                        val processed = totalMigrated + totalFailed
                        if (processed % 100 == 0 && processed > 0) {
                            val elapsed = System.currentTimeMillis() - startTime
                            val pct = if (totalFound > 0) (processed * 100 / totalFound) else 0
                            Log.i(TAG, "FSRS progress: $processed/$totalFound ($pct%) — ${elapsed}ms elapsed")
                        }
                    }

                    val count = notesCursor.count
                    notesCursor.close()

                    // Since we UPDATE the notes (setting stability >= 0), they drop
                    // out of the WHERE clause, so we don't need to advance the offset
                    // for successfully migrated notes. Only advance for failures.
                    offset = if (totalFailed > 0) totalFailed else 0

                    if (count < BATCH_SIZE) {
                        hasMore = false
                    }
                }

                // If too many failures (>10%), abort the transaction
                if (totalFailed > 0 && totalFound > 0 &&
                    totalFailed.toDouble() / totalFound > 0.10
                ) {
                    Log.e(TAG, "Too many failures ($totalFailed/$totalFound > 10%), rolling back!")
                    validationErrors.add("ABORTED: Failure rate exceeded 10% ($totalFailed/$totalFound)")
                    // Don't set transaction successful → rollback
                } else {
                    db.setTransactionSuccessful()
                }
            } finally {
                db.endTransaction()
            }

            val durationMs = System.currentTimeMillis() - startTime

            val finalReport = MigrationReport(
                totalNotesFound = totalFound,
                totalMigrated = totalMigrated,
                totalFailed = totalFailed,
                totalSkippedAlreadyMigrated = totalNotes - unmigratedCount,
                scenarioACounts = scenarioA,
                scenarioBCounts = scenarioB,
                scenarioCCounts = scenarioC,
                validationErrors = validationErrors,
                failedNoteIds = failedIds,
                durationMs = durationMs,
            )

            // ── Persist report ──
            if (totalFailed == 0 || (totalFound > 0 && totalFailed.toDouble() / totalFound <= 0.10)) {
                getPrefs(context).edit()
                    .putBoolean(KEY_MIGRATION_COMPLETED, true)
                    .putLong(KEY_MIGRATION_TIMESTAMP, System.currentTimeMillis())
                    .putString(KEY_REPORT_JSON, finalReport.toPrefsJson())
                    .apply()
            }

            Log.i(TAG, finalReport.toLogString())
            return finalReport

        } catch (e: Exception) {
            Log.e(TAG, "Migration failed catastrophically: ${e.message}", e)
            return MigrationReport(
                validationErrors = mutableListOf("FATAL: ${e.message}"),
                durationMs = System.currentTimeMillis() - startTime,
            )
        } finally {
            db?.close()
        }
    }

    /**
     * Check if the one-time FSRS-6 re-sync (fixing partial-history stability inflation
     * and extending stale SM-2 `next_rep` dates whose true FSRS-6 R is still > 90%)
     * has already completed.
     */
    fun isFsrs6SyncCompleted(context: Context): Boolean {
        return getPrefs(context).getInt(KEY_FSRS6_SYNC_VERSION, 0) >= CURRENT_FSRS6_SYNC_VERSION
    }

    /**
     * Compute the safe updated `next_rep` day when syncing a migrated review note to FSRS-6.
     * Only extends `next_rep` forward when FSRS-6 predicts the card is not yet due (R > 90%),
     * never pulling future-scheduled cards prematurely into today's backlog.
     */
    fun computeSyncedNextRep(
        grade: Int,
        lastRep: Int,
        existingNextRep: Int,
        fsrsStability: Double,
    ): Int {
        if (grade < 2 || lastRep <= 0 || fsrsStability <= 0.0) {
            return existingNextRep
        }
        val fsrsInterval = FsrsScheduler.nextInterval(fsrsStability, FsrsScheduler.DEFAULT_RETENTION)
        val fsrsNextRep = lastRep + fsrsInterval
        return maxOf(existingNextRep, fsrsNextRep)
    }

    /**
     * One-time fast batch upgrade to personalized FSRS-6:
     * 1. Loads all review history in a single sequential scan (no N+1 queries).
     * 2. Recomputes accurate FSRS-6 (stability, difficulty, state) using fixed Scenario A/B/C.
     * 3. Safely extends stale SM-2 `next_rep` dates where FSRS-6 retrievability is still > 90%
     *    so phantom-overdue cards stop cluttering the backlog.
     */
    fun syncToFsrs6IfNeeded(context: Context): MigrationReport {
        if (isFsrs6SyncCompleted(context)) {
            return MigrationReport()
        }

        val startTime = System.currentTimeMillis()
        val report = MigrationReport()
        var db: SQLiteDatabase? = null

        try {
            db = SQLiteDatabase.openDatabase(
                DbContants.getDatabasePath(),
                null,
                SQLiteDatabase.OPEN_READWRITE
            )
            if (!validateSchema(db, report)) {
                return report
            }

            // Load entire reps table in one pass grouped by note_id.
            val repsByNote = HashMap<Int, ArrayList<AbstractRep>>(32768)
            db.rawQuery(
                "SELECT ${AbstractRep.NOTE_ID}, ${AbstractRep.INTERVAL}, ${AbstractRep.SCORE}, ${AbstractRep.TIME_STAMP_MS} " +
                    "FROM reps WHERE ${AbstractRep.TIME_STAMP_MS} > 0 ORDER BY ${AbstractRep.NOTE_ID} ASC, ${AbstractRep.TIME_STAMP_MS} ASC",
                null
            ).use { repsCursor ->
                val idxNoteId = repsCursor.getColumnIndexOrThrow(AbstractRep.NOTE_ID)
                val idxInterval = repsCursor.getColumnIndexOrThrow(AbstractRep.INTERVAL)
                val idxScore = repsCursor.getColumnIndexOrThrow(AbstractRep.SCORE)
                val idxTs = repsCursor.getColumnIndexOrThrow(AbstractRep.TIME_STAMP_MS)
                while (repsCursor.moveToNext()) {
                    val nid = repsCursor.getInt(idxNoteId)
                    val list = repsByNote.getOrPut(nid) { ArrayList(8) }
                    list.add(
                        AbstractRep(
                            nid,
                            repsCursor.getInt(idxInterval),
                            repsCursor.getInt(idxScore),
                            repsCursor.getLong(idxTs),
                        )
                    )
                }
            }

            var totalFound = 0
            var totalMigrated = 0
            var totalFailed = 0
            var scenarioA = 0
            var scenarioB = 0
            var scenarioC = 0
            var nextRepExtendedCount = 0

            val updateStmt = db.compileStatement(
                "UPDATE notes SET " +
                    "${AbstractNote.FSRS_STABILITY} = ?, " +
                    "${AbstractNote.FSRS_DIFFICULTY} = ?, " +
                    "${AbstractNote.FSRS_STATE} = ?, " +
                    "${Note.NEXT_REP} = ? " +
                    "WHERE ${Note._ID} = ?"
            )

            db.beginTransaction()
            try {
                val columns = "${Note._ID}, ${Note.EASINESS}, ${Note.GRADE}, " +
                    "${Note.LAST_REP}, ${Note.NEXT_REP}, ${Note.ACQ_REPS}, " +
                    "${Note.RET_REPS}, ${Note.LAPSES}, ${Note.UNSEEN}"
                db.rawQuery("SELECT $columns FROM notes", null).use { c ->
                    val idxId = c.getColumnIndexOrThrow(Note._ID)
                    val idxEase = c.getColumnIndexOrThrow(Note.EASINESS)
                    val idxGrade = c.getColumnIndexOrThrow(Note.GRADE)
                    val idxLast = c.getColumnIndexOrThrow(Note.LAST_REP)
                    val idxNext = c.getColumnIndexOrThrow(Note.NEXT_REP)
                    val idxAcq = c.getColumnIndexOrThrow(Note.ACQ_REPS)
                    val idxRet = c.getColumnIndexOrThrow(Note.RET_REPS)
                    val idxLapses = c.getColumnIndexOrThrow(Note.LAPSES)
                    val idxUnseen = c.getColumnIndexOrThrow(Note.UNSEEN)

                    while (c.moveToNext()) {
                        totalFound++
                        val noteId = c.getInt(idxId)
                        try {
                            val grade = c.getInt(idxGrade)
                            val lastRep = c.getInt(idxLast)
                            val nextRep = c.getInt(idxNext)
                            val acqReps = c.getInt(idxAcq)
                            val retReps = c.getInt(idxRet)

                            val note = Note("", "", 0).apply {
                                id = noteId
                                easiness = c.getFloat(idxEase)
                                this.grade = grade
                                last_rep = lastRep
                                next_rep = nextRep
                                acq_reps = acqReps
                                ret_reps = retReps
                                lapses = c.getInt(idxLapses)
                                isUnseen = c.getString(idxUnseen) == "1"
                            }

                            val reps = repsByNote[noteId].orEmpty()
                            val totalReps = acqReps + retReps
                            when {
                                reps.isEmpty() -> scenarioC++
                                reps.size >= totalReps && totalReps > 0 && reps.first().interval <= 6 -> scenarioA++
                                else -> scenarioB++
                            }

                            val fsrsState = FsrsMigrator.migrateNote(note, reps)
                            val syncedNextRep = computeSyncedNextRep(
                                grade = grade,
                                lastRep = lastRep,
                                existingNextRep = nextRep,
                                fsrsStability = fsrsState.stability,
                            )
                            if (syncedNextRep > nextRep) {
                                nextRepExtendedCount++
                            }

                            updateStmt.clearBindings()
                            updateStmt.bindDouble(1, fsrsState.stability)
                            updateStmt.bindDouble(2, fsrsState.difficulty)
                            updateStmt.bindLong(3, fsrsState.state.value.toLong())
                            updateStmt.bindLong(4, syncedNextRep.toLong())
                            updateStmt.bindLong(5, noteId.toLong())
                            updateStmt.executeUpdateDelete()
                            totalMigrated++
                        } catch (e: Exception) {
                            totalFailed++
                            Log.e(TAG, "FSRS-6 sync failed for note $noteId: ${e.message}")
                        }
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                updateStmt.close()
                db.endTransaction()
            }

            val durationMs = System.currentTimeMillis() - startTime
            getPrefs(context).edit()
                .putBoolean(KEY_MIGRATION_COMPLETED, true)
                .putInt(KEY_FSRS6_SYNC_VERSION, CURRENT_FSRS6_SYNC_VERSION)
                .putLong(KEY_MIGRATION_TIMESTAMP, System.currentTimeMillis())
                .apply()

            Log.i(
                TAG,
                "FSRS-6 sync complete: $totalMigrated/$totalFound notes (A=$scenarioA, B=$scenarioB, C=$scenarioC), " +
                    "extended next_rep on $nextRepExtendedCount cards in ${durationMs}ms"
            )
            return MigrationReport(
                totalNotesFound = totalFound,
                totalMigrated = totalMigrated,
                totalFailed = totalFailed,
                scenarioACounts = scenarioA,
                scenarioBCounts = scenarioB,
                scenarioCCounts = scenarioC,
                durationMs = durationMs,
            )
        } catch (e: Exception) {
            Log.e(TAG, "FSRS-6 sync failed: ${e.message}", e)
            return MigrationReport(
                validationErrors = mutableListOf("FSRS-6 sync error: ${e.message}"),
                durationMs = System.currentTimeMillis() - startTime,
            )
        } finally {
            db?.close()
        }
    }

    /**
     * Rollback ALL notes from FSRS back to SM-2.
     *
     * This resets the three FSRS columns to their "unmigrated" sentinel values.
     * The original SM-2 scheduling fields (easiness, grade, last_rep, next_rep)
     * are never deleted, so SM-2 scheduling resumes automatically.
     *
     * @param context Android context.
     * @return Number of notes rolled back.
     */
    fun rollbackAll(context: Context): Int {
        var db: SQLiteDatabase? = null
        try {
            db = SQLiteDatabase.openDatabase(
                DbContants.getDatabasePath(),
                null,
                SQLiteDatabase.OPEN_READWRITE
            )

            // Count how many are currently migrated
            val countCursor = db.rawQuery(
                "SELECT COUNT(*) FROM notes WHERE ${AbstractNote.FSRS_STABILITY} >= 0", null
            )
            val count = if (countCursor.moveToFirst()) countCursor.getInt(0) else 0
            countCursor.close()

            // Reset all FSRS columns to sentinel values
            db.execSQL(
                "UPDATE notes SET " +
                        "${AbstractNote.FSRS_STABILITY} = -1, " +
                        "${AbstractNote.FSRS_DIFFICULTY} = -1, " +
                        "${AbstractNote.FSRS_STATE} = 0"
            )

            // Clear migration and FSRS-6 sync completion flags so they can be re-run
            getPrefs(context).edit()
                .putBoolean(KEY_MIGRATION_COMPLETED, false)
                .putInt(KEY_FSRS6_SYNC_VERSION, 0)
                .apply()

            Log.i(TAG, "FSRS rollback complete: $count notes reverted to SM-2")
            return count
        } catch (e: Exception) {
            Log.e(TAG, "Rollback failed: ${e.message}", e)
            return -1
        } finally {
            db?.close()
        }
    }

    /**
     * Get the last migration report stored in SharedPreferences.
     */
    fun getLastReport(context: Context): String? {
        return getPrefs(context).getString(KEY_REPORT_JSON, null)
    }

    // ─── Internal ───────────────────────────────────────────────────────

    private fun getPrefs(context: Context): SharedPreferences {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /**
     * Validate that the FSRS columns exist in the schema.
     */
    private fun validateSchema(db: SQLiteDatabase, report: MigrationReport): Boolean {
        val cursor = db.rawQuery("PRAGMA table_info(notes)", null)
        val columns = mutableSetOf<String>()
        while (cursor.moveToNext()) {
            columns.add(cursor.getString(cursor.getColumnIndex("name")))
        }
        cursor.close()

        val required = listOf(
            AbstractNote.FSRS_STABILITY,
            AbstractNote.FSRS_DIFFICULTY,
            AbstractNote.FSRS_STATE
        )
        val missing = required.filter { it !in columns }
        if (missing.isNotEmpty()) {
            report.validationErrors.add("Missing columns: $missing")
            return false
        }
        return true
    }

    /**
     * Migrate a single note from the cursor.
     */
    private fun migrateOneNote(
        db: SQLiteDatabase,
        notesCursor: android.database.Cursor,
        noteId: Int
    ): NoteResult {
        val easiness = notesCursor.getFloat(notesCursor.getColumnIndexOrThrow(Note.EASINESS))
        val grade = notesCursor.getInt(notesCursor.getColumnIndexOrThrow(Note.GRADE))
        val lastRep = notesCursor.getInt(notesCursor.getColumnIndexOrThrow(Note.LAST_REP))
        val nextRep = notesCursor.getInt(notesCursor.getColumnIndexOrThrow(Note.NEXT_REP))
        val acqReps = notesCursor.getInt(notesCursor.getColumnIndexOrThrow(Note.ACQ_REPS))
        val retReps = notesCursor.getInt(notesCursor.getColumnIndexOrThrow(Note.RET_REPS))
        val lapses = notesCursor.getInt(notesCursor.getColumnIndexOrThrow(Note.LAPSES))
        val unseenStr = notesCursor.getString(notesCursor.getColumnIndexOrThrow(Note.UNSEEN))
        val unseen = unseenStr == "1"

        // Fetch review history (select only needed columns)
        val repsCursor = db.rawQuery(
            "SELECT ${AbstractRep.NOTE_ID}, ${AbstractRep.INTERVAL}, ${AbstractRep.SCORE}, ${AbstractRep.TIME_STAMP_MS} " +
                    "FROM reps WHERE ${AbstractRep.NOTE_ID} = ? ORDER BY ${AbstractRep.TIME_STAMP_MS} ASC",
            arrayOf(noteId.toString())
        )
        val reps = mutableListOf<AbstractRep>()
        while (repsCursor.moveToNext()) {
            reps.add(
                AbstractRep(
                    repsCursor.getInt(repsCursor.getColumnIndexOrThrow(AbstractRep.NOTE_ID)),
                    repsCursor.getInt(repsCursor.getColumnIndexOrThrow(AbstractRep.INTERVAL)),
                    repsCursor.getInt(repsCursor.getColumnIndexOrThrow(AbstractRep.SCORE)),
                    repsCursor.getLong(repsCursor.getColumnIndexOrThrow(AbstractRep.TIME_STAMP_MS))
                )
            )
        }
        repsCursor.close()

        // Build Note object for migrator
        val note = Note("", "", 0)
        note.id = noteId
        note.easiness = easiness
        note.grade = grade
        note.last_rep = lastRep
        note.next_rep = nextRep
        note.acq_reps = acqReps
        note.ret_reps = retReps
        note.lapses = lapses
        note.isUnseen = unseen

        // Determine scenario
        val totalRepsInNote = acqReps + retReps
        val scenario = when {
            reps.isEmpty() -> "C"
            reps.size >= totalRepsInNote && totalRepsInNote > 0 -> "A"
            else -> "B"
        }

        // Migrate
        val fsrsState = FsrsMigrator.migrateNote(note, reps)

        return NoteResult(
            noteId = noteId,
            scenario = scenario,
            stability = fsrsState.stability,
            difficulty = fsrsState.difficulty,
            state = fsrsState.state.value,
            valid = true,
        )
    }

    /**
     * Validate that a migration result has sane values.
     * Returns a list of validation error messages (empty = OK).
     */
    private fun validateResult(result: NoteResult): List<String> {
        val errors = mutableListOf<String>()

        if (result.stability <= 0) {
            errors.add("Note ${result.noteId}: stability=${result.stability} (should be > 0)")
        }
        if (result.stability > 36500) { // > 100 years is suspicious
            errors.add("Note ${result.noteId}: stability=${result.stability} (suspiciously high, >100 years)")
        }
        if (result.difficulty < 1.0 || result.difficulty > 10.0) {
            errors.add("Note ${result.noteId}: difficulty=${result.difficulty} (should be 1-10)")
        }
        if (result.state !in 0..3) {
            errors.add("Note ${result.noteId}: state=${result.state} (should be 0-3)")
        }

        return errors
    }
}
