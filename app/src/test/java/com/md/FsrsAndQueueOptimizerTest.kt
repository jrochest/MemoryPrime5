package com.md

import com.md.fsrs.FsrsMigrationRunner
import com.md.fsrs.FsrsMigrator
import com.md.fsrs.FsrsScheduler
import com.md.fsrs.QueueOrderOptimizer
import com.md.provider.AbstractNote
import com.md.provider.AbstractRep
import com.md.provider.Note
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class FsrsAndQueueOptimizerTest {

    private fun makeReviewNote(
        id: Int,
        question: String,
        answer: String,
        lastRep: Int,
        nextRep: Int,
        stability: Float,
        grade: Int = 4,
        priority: Int = Note.DEFAULT_PRIORITY,
    ): Note {
        return Note("", "", 1).apply {
            this.id = id
            this.grade = grade
            this.ret_reps = if (grade >= 2) 1 else 0
            this.last_rep = lastRep
            this.next_rep = nextRep
            this.fsrsStability = stability
            this.fsrsDifficulty = 5.0f
            this.fsrsState = if (grade < 2) {
                FsrsScheduler.CardState.Relearning.value
            } else {
                FsrsScheduler.CardState.Review.value
            }
            this.priority = priority
            this.aiSuggestionStatus = AbstractNote.AI_STATUS_APPROVED
            this.aiSuggestedQuestion = question
            this.aiSuggestedAnswer = answer
            this.isUseTtsForQuestion = true
            this.isUseTtsForAnswer = true
        }
    }

    @Test
    fun fsrs6_retrievabilityAtStabilityEqualsTarget90Percent() {
        for (s in listOf(1.0, 10.0, 100.0, 1500.0)) {
            val r = FsrsScheduler.retrievability(s, s)
            assertEquals("R(S, S) must equal 0.9 for S=$s", 0.9, r, 1e-6)
            assertEquals(s.toInt(), FsrsScheduler.nextInterval(s, 0.9))
        }
    }

    @Test
    fun fsrs6_hardPenaltyAndLapseProduceShorterStabilityThanGood() {
        val base = FsrsScheduler.FsrsState(
            stability = 30.0,
            difficulty = 5.0,
            state = FsrsScheduler.CardState.Review,
        )
        val afterGood = FsrsScheduler.nextState(base, FsrsScheduler.Rating.Good, 30.0)
        val afterHard = FsrsScheduler.nextState(base, FsrsScheduler.Rating.Hard, 30.0)
        val afterAgain = FsrsScheduler.nextState(base, FsrsScheduler.Rating.Again, 30.0)

        assertTrue("Good S > Hard S", afterGood.stability > afterHard.stability)
        assertTrue("Hard S > base S", afterHard.stability > base.stability)
        assertTrue("Hard increases difficulty vs Good", afterHard.difficulty > afterGood.difficulty)
        assertTrue("Again reduces stability", afterAgain.stability < base.stability)
        assertEquals(FsrsScheduler.CardState.Relearning, afterAgain.state)
    }

    @Test
    fun fsrs6_partialReplayDoesNotDoubleCountPostLogInterval() {
        // Note had pre-log interval 200d, passed once at 200d -> SM-2 updated note.interval to 500d.
        val note = Note("", "", 1).apply {
            id = 100
            grade = 4
            easiness = 2.5f
            acq_reps = 5
            ret_reps = 10
            last_rep = 2000
            next_rep = 2500 // note.interval = 500 (post-rep!)
        }
        val reps = listOf(AbstractRep(100, 200, 4, 1_700_000_000_000L))
        val migrated = FsrsMigrator.migrateNote(note, reps)

        // Compare directly with a single Good transition from S=200d at dt=200d.
        val expected = FsrsScheduler.nextState(
            FsrsScheduler.FsrsState(200.0, FsrsMigrator.mapEasinessToDifficulty(2.5f), FsrsScheduler.CardState.Review),
            FsrsScheduler.Rating.Good,
            200.0,
        )
        assertEquals(expected.stability, migrated.stability, 1e-4)
        assertTrue("Should not inflate from double-counted 500d seed", migrated.stability < 900.0)
    }

    @Test
    fun computeSyncedNextRep_onlyExtendsForwardForReviewCards() {
        // Card with stale SM-2 next_rep=1100 (ivl=100), but FSRS stability=300 -> extends to 1300.
        assertEquals(
            1300,
            FsrsMigrationRunner.computeSyncedNextRep(
                grade = 4,
                lastRep = 1000,
                existingNextRep = 1100,
                fsrsStability = 300.0,
            )
        )
        // Card already scheduled far ahead (next_rep=1500) -> never pulled back early.
        assertEquals(
            1500,
            FsrsMigrationRunner.computeSyncedNextRep(
                grade = 4,
                lastRep = 1000,
                existingNextRep = 1500,
                fsrsStability = 300.0,
            )
        )
        // Acquisition card (grade < 2) -> untouched.
        assertEquals(
            1000,
            FsrsMigrationRunner.computeSyncedNextRep(
                grade = 1,
                lastRep = 1000,
                existingNextRep = 1000,
                fsrsStability = 300.0,
            )
        )
    }

    @Test
    fun queueOptimizer_ordersAcqFirstThenDescendingRetrievability() {
        val today = 2000
        val acq = makeReviewNote(1, "New term?", "Alpha", lastRep = 0, nextRep = 0, stability = 1f, grade = 0)
        // Low R: elapsed=200, S=10 -> very low R
        val lowR = makeReviewNote(2, "Old forgotten fact?", "Beta", lastRep = 1800, nextRep = 1810, stability = 10f)
        // High R: elapsed=105, S=100 -> R ~ 0.896 (prime rescue zone)
        val highR = makeReviewNote(3, "Slightly overdue fact?", "Gamma", lastRep = 1895, nextRep = 1995, stability = 100f)
        // Mid R: elapsed=100, S=40 -> R ~ 0.80
        val midR = makeReviewNote(4, "Moderately overdue fact?", "Delta", lastRep = 1900, nextRep = 1940, stability = 40f)

        val ordered = QueueOrderOptimizer.orderQueue(listOf(lowR, midR, highR, acq), daysSinceStart = today)
        assertEquals(listOf(1, 3, 4, 2), ordered.map { it.id })
    }

    @Test
    fun queueOptimizer_dispersesReciprocalAndOneWaySpoilers() {
        val today = 2000
        // Reciprocal spoiler pair (both at identical high R):
        val capQ = makeReviewNote(10, "In geography, what is the capital of Valdoria?", "Solisburg", 1895, 1995, 100f)
        val countryQ = makeReviewNote(11, "In geography, Solisburg is the capital of what country?", "Valdoria", 1895, 1995, 100f)
        // Filler unrelated cards with distinct content tokens so dispersion has room to separate them
        val fillers = (20 until 50).map { i ->
            makeReviewNote(i, "In domain$i, describe concept$i and attribute$i?", "Answer$i", 1895, 1995, 100f)
        }

        val ordered = QueueOrderOptimizer.orderQueue(
            listOf(capQ, countryQ) + fillers,
            daysSinceStart = today,
            repelWindow = 20,
        )
        val idx10 = ordered.indexOfFirst { it.id == 10 }
        val idx11 = ordered.indexOfFirst { it.id == 11 }
        assertTrue(
            "Reciprocal spoiler pair must be separated beyond repel window (got |$idx10 - $idx11|)",
            abs(idx10 - idx11) > 20
        )
    }

    @Test
    fun queueOptimizer_softMiniClustersSameDomainWithinSameRetrievabilityBand() {
        val today = 2000
        // All cards in the same ~89% R-band, interleaved domains input
        val notes = listOf(
            makeReviewNote(1, "In physics, what measures electrical resistance?", "Ohms", 1895, 1995, 100f),
            makeReviewNote(2, "In botany, what pigment drives photosynthesis?", "Chlorophyll", 1895, 1995, 100f),
            makeReviewNote(3, "In physics, what unit measures magnetic flux?", "Weber", 1895, 1995, 100f),
            makeReviewNote(4, "In botany, what tissue carries water upward?", "Xylem", 1895, 1995, 100f),
            makeReviewNote(5, "In physics, what constant scales photon energy?", "Planck", 1895, 1995, 100f),
        )
        val ordered = QueueOrderOptimizer.orderQueue(notes, daysSinceStart = today)
        // Physics cards (1, 3, 5) should cluster together before switching to botany (2, 4)
        assertEquals(listOf(1, 3, 5, 2, 4), ordered.map { it.id })
    }

    @Test
    fun insertForRelearning_insertsAheadInsteadOfTailOfBacklog() {
        val queue = (1..100).map { i ->
            makeReviewNote(i, "Q$i", "A$i", 1895, 1995, 100f)
        }.toMutableList()
        val failed = queue.first()
        RevisionQueue.insertForRelearning(queue, failed, offset = 10)

        assertEquals(100, queue.size)
        assertEquals(2, queue[0].id)
        assertEquals(1, queue[10].id)
    }
}
