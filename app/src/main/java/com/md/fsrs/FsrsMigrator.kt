package com.md.fsrs

import com.md.provider.AbstractRep
import com.md.provider.Note

/**
 * Handles migration / FSRS-6 synchronization of notes from SM-2 + historical review logs.
 */
object FsrsMigrator {

    /**
     * Migrate a single note to FSRS-6 state.
     * Determines the scenario (A=full history from birth, B=partial, C=no history)
     * and applies the appropriate conversion logic.
     *
     * @param note The note to migrate.
     * @param reps Review history records for this note, sorted by timestamp ascending.
     * @return The computed FSRS state.
     */
    fun migrateNote(note: Note, reps: List<AbstractRep>): FsrsScheduler.FsrsState {
        if (reps.isEmpty()) {
            return mapFromSm2(note)
        }

        val totalRepsInNote = note.acq_reps + note.ret_reps
        val sortedReps = reps.sortedBy { it.timeStampMs }
        val firstInterval = sortedReps.first().interval

        // True full history starts near card birth (first recorded pre-review interval <= 6d).
        if (sortedReps.size >= totalRepsInNote && totalRepsInNote > 0 && firstInterval <= 6) {
            return replayHistory(sortedReps)
        }

        return partialReplay(note, sortedReps)
    }

    /**
     * Scenario C: Map SM-2 values directly to FSRS state.
     *
     * Stability = current interval (days).
     * Difficulty = max(1, min(10, 11 - 2 × easiness)).
     */
    fun mapFromSm2(note: Note): FsrsScheduler.FsrsState {
        val interval = note.interval
        val stability = if (interval > 0) interval.toDouble() else 1.0
        val difficulty = mapEasinessToDifficulty(note.easiness)

        val state = when {
            note.is_new -> FsrsScheduler.CardState.New
            note.grade < 2 -> FsrsScheduler.CardState.Relearning
            else -> FsrsScheduler.CardState.Review
        }

        return FsrsScheduler.FsrsState(
            stability = stability,
            difficulty = difficulty,
            state = state
        )
    }

    /**
     * Scenario A: Replay full history from birth through FSRS-6.
     */
    private fun replayHistory(reps: List<AbstractRep>): FsrsScheduler.FsrsState {
        var current: FsrsScheduler.FsrsState? = null
        var lastTimestampMs: Long = 0

        for (rep in reps) {
            val elapsedDays = if (lastTimestampMs == 0L) {
                0.0
            } else {
                val rawDays = (rep.timeStampMs - lastTimestampMs).toDouble() / (1000.0 * 3600.0 * 24.0)
                if (rawDays < 0.5) 0.0 else rawDays.coerceAtLeast(1.0)
            }
            val rating = FsrsScheduler.Rating.fromSm2Grade(rep.score)
            current = FsrsScheduler.nextState(current, rating, elapsedDays)
            lastTimestampMs = rep.timeStampMs
        }

        return current ?: FsrsScheduler.FsrsState(
            stability = 1.0,
            difficulty = 5.0,
            state = FsrsScheduler.CardState.New
        )
    }

    /**
     * Scenario B: Partial history (notes created before the `reps` table existed).
     *
     * Seed stability from `reps[0].interval` (the pre-review interval right BEFORE
     * the first recorded rep) instead of `note.interval` (which reflects state AFTER
     * all recorded reps and would otherwise double-count post-log reviews).
     */
    private fun partialReplay(note: Note, reps: List<AbstractRep>): FsrsScheduler.FsrsState {
        val firstRepInterval = reps.first().interval
        val initialStability = when {
            firstRepInterval > 0 -> firstRepInterval.toDouble()
            note.interval > 0 -> note.interval.toDouble()
            else -> 1.0
        }
        var current = FsrsScheduler.FsrsState(
            stability = initialStability,
            difficulty = mapEasinessToDifficulty(note.easiness),
            state = FsrsScheduler.CardState.Review,
        )

        var lastTimestampMs: Long = 0
        for (rep in reps) {
            val elapsedDays = if (lastTimestampMs == 0L) {
                rep.interval.toDouble().coerceAtLeast(1.0)
            } else {
                val rawDays = (rep.timeStampMs - lastTimestampMs).toDouble() / (1000.0 * 3600.0 * 24.0)
                if (rawDays < 0.5) 0.0 else rawDays.coerceAtLeast(1.0)
            }
            val rating = FsrsScheduler.Rating.fromSm2Grade(rep.score)
            current = FsrsScheduler.nextState(current, rating, elapsedDays)
            lastTimestampMs = rep.timeStampMs
        }

        return current
    }

    /**
     * Map SM-2 easiness (1.3–3.0+) to FSRS difficulty (1–10).
     * Higher easiness = lower difficulty.
     * D = max(1, min(10, 11 - 2 × easiness))
     */
    fun mapEasinessToDifficulty(easiness: Float): Double {
        return (11.0 - 2.0 * easiness).coerceIn(1.0, 10.0)
    }
}
