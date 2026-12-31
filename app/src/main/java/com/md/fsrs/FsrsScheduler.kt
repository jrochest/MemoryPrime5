package com.md.fsrs

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure-Kotlin implementation of FSRS-6 (Free Spaced Repetition Scheduler, 21 parameters).
 *
 * Uses personalized weights fitted via PyTorch on clean full-history review logs
 * (out-of-sample calibration RMSE 1.4% vs 4.6% for FSRS-5 defaults), retaining
 * official FSRS-6 Hard/Easy priors (w15, w16) for newly introduced hint-capped
 * Hard grading.
 *
 * Reference: https://github.com/open-spaced-repetition/fsrs4anki/wiki/The-Algorithm
 */
object FsrsScheduler {

    /** Official FSRS-6 default parameters (w0..w20), retained for reference/tests. */
    val FSRS6_DEFAULT_WEIGHTS = doubleArrayOf(
        0.2120, 1.2931, 2.3065, 8.2956, 6.4133, 0.8334, 3.0194, 0.0010,
        1.8722, 0.1666, 0.7960, 1.4835, 0.0614, 0.2629, 1.6483, 0.6014,
        1.8729, 0.5425, 0.0912, 0.0658, 0.1542,
    )

    /** Personalized FSRS-6 parameters (w0..w20). */
    val PERSONALIZED_WEIGHTS = doubleArrayOf(
        0.2975,   // w0:  initial stability for Again
        1.5974,   // w1:  initial stability for Hard
        4.0633,   // w2:  initial stability for Good
        8.2956,   // w3:  initial stability for Easy
        6.5296,   // w4:  difficulty baseline
        1.1072,   // w5:  difficulty grade slope
        2.8976,   // w6:  difficulty update step
        0.0152,   // w7:  difficulty mean reversion strength
        2.3991,   // w8:  recall stability exp factor
        0.3731,   // w9:  recall stability damping exponent (S)
        1.2671,   // w10: recall retrievability exponent (R)
        1.5345,   // w11: forget stability factor
        0.0010,   // w12: forget difficulty exponent (D)
        0.2301,   // w13: forget stability exponent (S)
        2.0489,   // w14: forget retrievability exponent (R)
        0.6014,   // w15: hard penalty (FSRS-6 default prior)
        1.8729,   // w16: easy bonus (FSRS-6 default prior)
        0.5971,   // w17: same-day stability factor
        1.1926,   // w18: same-day stability shift
        0.0520,   // w19: same-day stability damping exponent
        0.1000,   // w20: personalized forgetting-curve decay
    )

    private val W: DoubleArray = PERSONALIZED_WEIGHTS

    /** FSRS-6 power-law decay (-w20) and factor anchored so R(S, S) = 0.9. */
    private val DECAY: Double = -W[20]
    private val FACTOR: Double = 0.9.pow(1.0 / DECAY) - 1.0

    /** Default desired retention probability. */
    const val DEFAULT_RETENTION: Double = 0.9

    const val MIN_STABILITY: Double = 0.01
    const val MAX_STABILITY: Double = 36500.0

    /** FSRS card states. */
    enum class CardState(val value: Int) {
        New(0),
        Learning(1),
        Review(2),
        Relearning(3);

        companion object {
            fun fromInt(v: Int): CardState = entries.firstOrNull { it.value == v } ?: New
        }
    }

    /** FSRS rating (maps to user actions). */
    enum class Rating(val value: Int) {
        Again(1),
        Hard(2),
        Good(3),
        Easy(4);

        companion object {
            /**
             * Convert SM-2 grade (1,2,4,5) to FSRS Rating.
             * Grade 0,3 are not used in the current click scheme.
             */
            fun fromSm2Grade(grade: Int): Rating = when (grade) {
                0, 1 -> Again
                2 -> Hard
                3, 4 -> Good
                5 -> Easy
                else -> Good
            }
        }
    }

    /** Immutable FSRS card state. */
    data class FsrsState(
        val stability: Double,
        val difficulty: Double,
        val state: CardState,
    )

    // ─── Core Algorithm (FSRS-6) ───────────────────────────────────────

    /**
     * Compute the next FSRS-6 state after a review.
     *
     * @param current Current card state (or null for a new card).
     * @param rating  The user rating.
     * @param elapsedDays Days since last review (0 for first review or same-day review).
     */
    fun nextState(current: FsrsState?, rating: Rating, elapsedDays: Double): FsrsState {
        if (current == null || current.state == CardState.New) {
            return firstReview(rating)
        }

        val isSameDay = elapsedDays < 0.5
        return when {
            current.state == CardState.Learning ||
                current.state == CardState.Relearning ||
                isSameDay -> shortTermReview(current, rating)
            current.state == CardState.Review ->
                longTermReview(current, rating, elapsedDays)
            else -> firstReview(rating)
        }
    }

    /**
     * Compute retrievability (probability of recall) given stability and elapsed days.
     *
     * R(t, S) = (1 + FACTOR * t / S) ^ DECAY
     * where DECAY = -w[20] and FACTOR = 0.9^(1/DECAY) - 1, guaranteeing R(S, S) = 0.9.
     */
    fun retrievability(stability: Double, elapsedDays: Double): Double {
        if (stability <= 0.0 || elapsedDays <= 0.0) return 1.0
        return (1.0 + FACTOR * elapsedDays / stability).pow(DECAY)
    }

    /**
     * Compute the next interval in days from stability and desired retention.
     *
     * interval = S / FACTOR * (R^(1/DECAY) - 1)
     */
    fun nextInterval(stability: Double, desiredRetention: Double = DEFAULT_RETENTION): Int {
        val clampedS = stability.coerceIn(MIN_STABILITY, MAX_STABILITY)
        val interval = clampedS / FACTOR * (desiredRetention.pow(1.0 / DECAY) - 1.0)
        return max(1, interval.roundToInt())
    }

    // ─── Internal ──────────────────────────────────────────────────────

    /** First review: initialize stability and difficulty from the rating. */
    private fun firstReview(rating: Rating): FsrsState {
        val s = initialStability(rating)
        val d = initialDifficulty(rating)
        val state = if (rating == Rating.Again) CardState.Learning else CardState.Review
        return FsrsState(stability = clampStability(s), difficulty = d, state = state)
    }

    /** Short-term / same-day review (FSRS-6 formula with w17, w18, w19). */
    private fun shortTermReview(current: FsrsState, rating: Rating): FsrsState {
        val newD = nextDifficulty(current.difficulty, rating)
        val sClamped = max(MIN_STABILITY, current.stability)
        val rawS = sClamped * exp(W[17] * (rating.value - 3 + W[18])) * sClamped.pow(-W[19])
        val newS = if (rating.value >= Rating.Good.value) max(rawS, sClamped) else rawS
        val newState = when {
            rating == Rating.Again -> CardState.Relearning
            rating.value >= Rating.Good.value -> CardState.Review
            current.state == CardState.Review -> CardState.Review
            else -> current.state
        }
        return FsrsState(stability = clampStability(newS), difficulty = newD, state = newState)
    }

    /** Long-term review (Review state, elapsedDays >= 0.5). */
    private fun longTermReview(current: FsrsState, rating: Rating, elapsedDays: Double): FsrsState {
        val r = retrievability(current.stability, elapsedDays)
        val newD = nextDifficulty(current.difficulty, rating)

        val newS: Double
        val newState: CardState

        if (rating == Rating.Again) {
            newS = min(current.stability, forgetStability(current.difficulty, current.stability, r))
            newState = CardState.Relearning
        } else {
            newS = recallStability(current.difficulty, current.stability, r, rating)
            newState = CardState.Review
        }

        return FsrsState(stability = clampStability(newS), difficulty = newD, state = newState)
    }

    /** S_0(G): Initial stability based on first rating. */
    private fun initialStability(rating: Rating): Double = W[rating.value - 1]

    /** D_0(G): Initial difficulty based on first rating. */
    private fun initialDifficulty(rating: Rating): Double =
        clampDifficulty(W[4] - exp(W[5] * (rating.value - 1)) + 1.0)

    /**
     * D'(D, G): Next difficulty after a review (FSRS-6).
     * Applies linear damping toward 10 and mean reversion toward D_0(Easy).
     */
    private fun nextDifficulty(d: Double, rating: Rating): Double {
        val deltaD = -W[6] * (rating.value - 3)
        val damped = d + deltaD * (10.0 - d) / 9.0
        val d0Easy = initialDifficulty(Rating.Easy)
        val reverted = W[7] * d0Easy + (1.0 - W[7]) * damped
        return clampDifficulty(reverted)
    }

    /** S'_r(D, S, R, G): Stability after successful long-term recall. */
    private fun recallStability(d: Double, s: Double, r: Double, rating: Rating): Double {
        val hardPenalty = if (rating == Rating.Hard) W[15] else 1.0
        val easyBonus = if (rating == Rating.Easy) W[16] else 1.0
        return s * (1.0 + exp(W[8]) *
                (11.0 - d) *
                max(MIN_STABILITY, s).pow(-W[9]) *
                (exp((1.0 - r) * W[10]) - 1.0) *
                hardPenalty *
                easyBonus)
    }

    /** S'_f(D, S, R): Stability after a long-term lapse (forget). */
    private fun forgetStability(d: Double, s: Double, r: Double): Double {
        return W[11] *
                d.pow(-W[12]) *
                ((max(MIN_STABILITY, s) + 1.0).pow(W[13]) - 1.0) *
                exp((1.0 - r) * W[14])
    }

    private fun clampDifficulty(d: Double): Double = max(1.0, min(10.0, d))

    private fun clampStability(s: Double): Double = s.coerceIn(MIN_STABILITY, MAX_STABILITY)
}
