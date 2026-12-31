package com.md.modesetters

import com.md.provider.AbstractNote

/**
 * Resolved visual + spoken (TTS) text pair for one side (Question or Answer) of a note.
 *
 * - [visualText] is the canonical visual text shown on screen (e.g., `"!!"`, `"string | number"`,
 *   or an ordinary sentence).
 * - [spokenOverride] is an optional, distinct TTS-friendly spoken form (e.g.,
 *   `"Exclamation point, exclamation point."` or `"string pipe number."`). It is always `null`
 *   when absent, blank, or identical to [visualText].
 */
data class NoteSideText(
    val visualText: String,
    val spokenOverride: String?,
) {
    /** Primary text shown on screen (falls back to spoken override only if visual text is empty). */
    val primaryDisplayText: String
        get() = visualText.ifEmpty { spokenOverride.orEmpty() }

    /** True when both visual and distinct spoken forms exist and should be displayed with a divider. */
    val hasDistinctSpokenText: Boolean
        get() = visualText.isNotEmpty() && !spokenOverride.isNullOrEmpty() && spokenOverride != visualText

    /** Text sent to Android TextToSpeech — always prefers the spoken override when present. */
    val textForTts: String
        get() = spokenOverride?.takeIf { it.isNotEmpty() } ?: visualText

    /**
     * Text used by [ProgressiveAnswerHint] for initials, NATO hints, and FSRS hint-grade caps.
     * Prefers the spoken override when present so pure-symbol or code-operator visual answers
     * (e.g., `"!!"`, `"⌘⇧G"`, `"string | number"`) still produce clean, spoiler-free hints.
     */
    val textForProgressiveHint: String
        get() = textForTts

    /**
     * True when the visual half is a compact single-line symbol/expression (e.g., `"!!"`,
     * `"string | number"`, `"as View?"`) that benefits from prominent headline typography above
     * the Practice-mode divider.
     */
    val isShortVisualExpression: Boolean
        get() = visualText.isNotEmpty() &&
            !visualText.contains('\n') &&
            visualText.length <= SHORT_VISUAL_EXPRESSION_MAX_CHARS

    companion object {
        const val SHORT_VISUAL_EXPRESSION_MAX_CHARS = 28
    }
}

/**
 * Normalization and resolution helpers for dual visual + spoken (TTS) note text.
 */
object NoteTtsText {
    /**
     * Normalizes a raw spoken TTS override against the side's [visualText].
     * Returns `""` when [rawTtsText] is null, blank, or identical to trimmed [visualText]
     * so redundant duplicate text is never stored or displayed behind a divider.
     */
    @JvmStatic
    fun normalizeOverride(visualText: String?, rawTtsText: String?): String {
        val spoken = rawTtsText?.trim().orEmpty()
        if (spoken.isEmpty()) return ""
        val visual = visualText?.trim().orEmpty()
        if (visual.isNotEmpty() && spoken == visual) return ""
        return spoken
    }

    /**
     * Resolves a raw visual string and optional raw spoken override into a [NoteSideText].
     */
    @JvmStatic
    fun resolve(visualText: String?, spokenOverride: String?): NoteSideText {
        val visual = visualText?.trim().orEmpty()
        val normalizedSpoken = normalizeOverride(visual, spokenOverride).ifEmpty { null }
        return NoteSideText(visualText = visual, spokenOverride = normalizedSpoken)
    }

    @JvmStatic
    fun forQuestion(note: AbstractNote?): NoteSideText {
        if (note == null) return NoteSideText("", null)
        return resolve(note.effectiveQuestionText, note.effectiveQuestionTtsOverride)
    }

    @JvmStatic
    fun forAnswer(note: AbstractNote?): NoteSideText {
        if (note == null) return NoteSideText("", null)
        return resolve(note.effectiveAnswerText, note.effectiveAnswerTtsOverride)
    }

    @JvmStatic
    fun forPart(note: AbstractNote?, partIsAnswer: Boolean): NoteSideText =
        if (partIsAnswer) forAnswer(note) else forQuestion(note)
}
