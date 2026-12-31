package com.md.modesetters

import java.text.Normalizer

/**
 * Generates progressive, initials-first hints directly from a note's answer text.
 *
 * Step 1 reveals the initial character of every word (e.g. `"Alice Walker"` -> `"A_ W_"`).
 * Each subsequent step reveals one additional character round-robin left-to-right across
 * words that still have hidden characters (e.g. `"Al_ W_"` -> `"Al_ Wa_"` -> ... -> `"Alice Walker"`).
 */
object ProgressiveAnswerHint {
    private val LEADING_STRIP_CHARS = setOf(
        '"', '\'', '“', '”', '‘', '’', '(', '[', '{', '«', '¿', '¡'
    )
    private val TRAILING_STRIP_CHARS = setOf(
        '.', ',', ';', ':', '!', '?', '"', '\'', '“', '”', '‘', '’', ')', ']', '}', '»'
    )
    private val WHITESPACE_REGEX = Regex("\\s+")

    private data class HintToken(
        val raw: String,
        val revealEndOffsets: List<Int>,
    ) {
        val totalSteps: Int get() = revealEndOffsets.size
    }

    fun canGenerateHint(answerText: String?): Boolean = maxSteps(answerText) > 0

    fun maxSteps(answerText: String?): Int {
        val tokens = parseTokens(answerText)
        val wordTokens = tokens.filter { it.totalSteps > 0 }
        if (wordTokens.isEmpty()) return 0
        return 1 + wordTokens.sumOf { it.totalSteps - 1 }
    }

    private val NATO_BY_CHAR = mapOf(
        'a' to "Alpha", 'b' to "Bravo", 'c' to "Charlie", 'd' to "Delta",
        'e' to "Echo", 'f' to "Foxtrot", 'g' to "Golf", 'h' to "Hotel",
        'i' to "India", 'j' to "Juliett", 'k' to "Kilo", 'l' to "Lima",
        'm' to "Mike", 'n' to "November", 'o' to "Oscar", 'p' to "Papa",
        'q' to "Quebec", 'r' to "Romeo", 's' to "Sierra", 't' to "Tango",
        'u' to "Uniform", 'v' to "Victor", 'w' to "Whiskey", 'x' to "X-ray",
        'y' to "Yankee", 'z' to "Zulu",
    )

    private val SPOKEN_SYMBOL_NAMES = mapOf(
        '!' to "exclamation point",
        '?' to "question mark",
        ':' to "colon",
        ';' to "semicolon",
        '|' to "pipe",
        '&' to "ampersand",
        '=' to "equals",
        '>' to "greater than",
        '<' to "less than",
        '/' to "slash",
        '\\' to "backslash",
        '_' to "underscore",
        '-' to "dash",
        '+' to "plus",
        '*' to "asterisk",
        '@' to "at",
        '#' to "hash",
        '$' to "dollar",
        '%' to "percent",
        '^' to "caret",
        '~' to "tilde",
        '.' to "dot",
        '(' to "open paren",
        ')' to "close paren",
        '[' to "open bracket",
        ']' to "close bracket",
        '{' to "open brace",
        '}' to "close brace",
        '⌘' to "command",
        '⇧' to "shift",
        '⌥' to "option",
        '⌃' to "control",
    )

    /**
     * Selects the best text source for progressive hints when a note has both visual and spoken
     * representations. Prefers the non-blank spoken form so pure-symbol or code-operator visual
     * answers (e.g. `"!!"`, `"⌘⇧G"`, `"string | number"`) still produce clean initials and
     * spoken NATO hints without leaking symbols.
     */
    fun hintSourceText(visualAnswer: String?, spokenAnswer: String?): String? {
        val spoken = spokenAnswer?.trim()
        if (!spoken.isNullOrEmpty()) return spoken
        return visualAnswer?.trim()?.takeIf { it.isNotEmpty() }
    }

    enum class HintGradeCapReason {
        NONE,
        CAPPED_HARD_LIGHT_HINT,
        CAPPED_AGAIN_HEAVY_HINT,
    }

    data class HintGradeResolution(
        val effectiveGrade: Int,
        val wasCapped: Boolean,
        val reason: HintGradeCapReason,
    )

    /**
     * Fraction of revealable character units exposed at [step], in [0.0, 1.0].
     */
    fun revealedFraction(answerText: String?, step: Int): Double {
        if (step <= 0) return 0.0
        val tokens = parseTokens(answerText)
        val totalUnits = tokens.sumOf { it.totalSteps }
        if (totalUnits <= 0) return 0.0
        val revealedCounts = computeRevealedCounts(tokens, step)
        val revealedUnits = revealedCounts.sum()
        return (revealedUnits.toDouble() / totalUnits.toDouble()).coerceIn(0.0, 1.0)
    }

    /**
     * FSRS-aligned hint-aware grade cap:
     * - No hint (`hintStep <= 0`) or already `Again` (`requestedGrade <= 1`): unchanged.
     * - Heavy hint (`maxSteps <= 1`, `hintStep >= maxSteps`, or `hintStep >= 2` with >=50%
     *   of characters revealed): the hint did the heavy lifting -> cap to `Again` (1) so
     *   FSRS never treats a spoiled answer as a passing recall.
     * - Light hint (Step 1 initials nudge, or progressive reveal < 50%): cap `Good` (4)
     *   and `Easy` (5) down to `Hard` (2) so FSRS records effortful assisted recall without
     *   over-inflating stability.
     */
    fun resolveGradeForHint(
        requestedGrade: Int,
        answerText: String?,
        hintStep: Int,
    ): HintGradeResolution {
        if (hintStep <= 0 || requestedGrade <= 1) {
            return HintGradeResolution(requestedGrade, wasCapped = false, HintGradeCapReason.NONE)
        }
        val max = maxSteps(answerText)
        val frac = revealedFraction(answerText, hintStep)
        val isHeavy = max <= 1 || hintStep >= max || (hintStep >= 2 && frac >= 0.50)
        if (isHeavy) {
            return HintGradeResolution(
                effectiveGrade = 1,
                wasCapped = requestedGrade > 1,
                reason = HintGradeCapReason.CAPPED_AGAIN_HEAVY_HINT,
            )
        }
        return if (requestedGrade > 2) {
            HintGradeResolution(
                effectiveGrade = 2,
                wasCapped = true,
                reason = HintGradeCapReason.CAPPED_HARD_LIGHT_HINT,
            )
        } else {
            HintGradeResolution(
                effectiveGrade = requestedGrade,
                wasCapped = false,
                reason = HintGradeCapReason.NONE,
            )
        }
    }

    /**
     * Speaks a progressive hint cleanly for eyes-free click-menu / Bluetooth review:
     * - Single-character reveals use NATO phonetic names ("Alpha", "Whiskey") for A–Z.
     * - Multi-character incomplete prefixes spell out spaced letters ("A L") so TTS never
     *   mispronounces partial word fragments.
     * - Completed words are spoken normally.
     */
    fun spokenHintForStep(answerText: String?, step: Int): String? {
        if (step <= 0) return null
        val tokens = parseTokens(answerText)
        if (tokens.none { it.totalSteps > 0 }) return null
        val max = maxSteps(answerText)
        if (step >= max) {
            val full = tokens.joinToString(" ") { speakTokenIfSymbolOnly(it.raw) }
            return "Hint: $full."
        }
        val revealed = computeRevealedCounts(tokens, step)
        val spokenParts = tokens.mapIndexed { index, token ->
            if (token.revealEndOffsets.isEmpty()) {
                speakTokenIfSymbolOnly(token.raw)
            } else {
                val clamped = revealed[index].coerceAtMost(token.totalSteps)
                val prefix = token.raw.substring(0, token.revealEndOffsets[clamped - 1])
                if (clamped >= token.totalSteps) {
                    speakTokenIfSymbolOnly(prefix)
                } else if (clamped == 1) {
                    val baseChar = stripAccentToAsciiLower(prefix)
                    NATO_BY_CHAR[baseChar] ?: speakTokenIfSymbolOnly(prefix)
                } else if (isSymbolOnlyToken(token.raw)) {
                    speakTokenIfSymbolOnly(prefix)
                } else {
                    prefix.filter { !it.isWhitespace() }.toCharArray().joinToString(" ")
                }
            }
        }
        return "Hint: ${spokenParts.joinToString(", ")}."
    }

    private fun isSymbolOnlyToken(token: String): Boolean {
        var i = 0
        while (i < token.length) {
            val cp = token.codePointAt(i)
            if (Character.isLetterOrDigit(cp)) return false
            i += Character.charCount(cp)
        }
        return token.isNotEmpty()
    }

    private fun speakTokenIfSymbolOnly(token: String): String {
        if (!isSymbolOnlyToken(token)) return token
        val parts = token.filter { !it.isWhitespace() }.map { ch ->
            SPOKEN_SYMBOL_NAMES[ch] ?: ch.toString()
        }
        return parts.joinToString(" ").ifEmpty { token }
    }

    private fun stripAccentToAsciiLower(text: String): Char? {
        val decomposed = Normalizer.normalize(text, Normalizer.Form.NFD)
        for (ch in decomposed) {
            if (ch in 'a'..'z' || ch in 'A'..'Z') {
                return ch.lowercaseChar()
            }
        }
        return null
    }

    private fun computeRevealedCounts(tokens: List<HintToken>, step: Int): IntArray {
        val revealed = IntArray(tokens.size) { index ->
            if (tokens[index].totalSteps > 0) 1 else 0
        }
        var remaining = step - 1
        while (remaining > 0) {
            var progressed = false
            for (i in tokens.indices) {
                if (remaining == 0) break
                val total = tokens[i].totalSteps
                if (revealed[i] < total) {
                    revealed[i]++
                    remaining--
                    progressed = true
                }
            }
            if (!progressed) break
        }
        return revealed
    }

    fun hintForStep(answerText: String?, step: Int): String? {
        if (step <= 0) return null
        val tokens = parseTokens(answerText)
        if (tokens.none { it.totalSteps > 0 }) return null

        val revealed = computeRevealedCounts(tokens, step)

        return tokens.mapIndexed { index, token ->
            if (token.revealEndOffsets.isEmpty()) {
                token.raw
            } else {
                val clamped = revealed[index].coerceAtMost(token.totalSteps)
                val prefix = token.raw.substring(0, token.revealEndOffsets[clamped - 1])
                if (clamped >= token.totalSteps) prefix else "${prefix}_"
            }
        }.joinToString(" ")
    }

    private fun parseTokens(answerText: String?): List<HintToken> {
        if (answerText.isNullOrBlank()) return emptyList()
        val rawChunks = answerText.trim().split(WHITESPACE_REGEX)
        val normalizedChunks = ArrayList<String>(rawChunks.size)
        val cleanedChunks = ArrayList<String>(rawChunks.size)
        val tokens = ArrayList<HintToken>(rawChunks.size)

        for (rawChunk in rawChunks) {
            val normalized = Normalizer.normalize(rawChunk, Normalizer.Form.NFC)
            if (normalized.isNotEmpty()) {
                normalizedChunks.add(normalized)
            }
            val cleaned = stripBoundaryPunctuation(normalized)
            if (cleaned.isEmpty()) continue
            cleanedChunks.add(cleaned)
            tokens.add(HintToken(cleaned, computeLetterOrDigitOffsets(cleaned)))
        }

        if (tokens.none { it.totalSteps > 0 }) {
            val fallbackChunks = if (cleanedChunks.isNotEmpty()) cleanedChunks else normalizedChunks
            if (fallbackChunks.isNotEmpty()) {
                return fallbackChunks.map { chunk ->
                    HintToken(chunk, computeNonCombiningOffsets(chunk))
                }
            }
        }
        return tokens
    }

    private fun stripBoundaryPunctuation(value: String): String {
        var start = 0
        var end = value.length
        while (start < end && value[start] in LEADING_STRIP_CHARS) {
            start++
        }
        while (end > start && value[end - 1] in TRAILING_STRIP_CHARS) {
            end--
        }
        return value.substring(start, end)
    }

    private fun computeLetterOrDigitOffsets(text: String): List<Int> {
        val offsets = ArrayList<Int>()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charEnd = i + Character.charCount(cp)
            if (Character.isLetterOrDigit(cp)) {
                val endWithMarks = advancePastCombiningMarks(text, charEnd)
                offsets.add(endWithMarks)
                i = endWithMarks
            } else {
                i = charEnd
            }
        }
        if (offsets.isNotEmpty() && offsets.last() < text.length) {
            offsets.add(text.length)
        }
        return offsets
    }

    private fun computeNonCombiningOffsets(text: String): List<Int> {
        val offsets = ArrayList<Int>()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charEnd = i + Character.charCount(cp)
            if (!isCombiningMark(cp)) {
                val endWithMarks = advancePastCombiningMarks(text, charEnd)
                offsets.add(endWithMarks)
                i = endWithMarks
            } else {
                i = charEnd
            }
        }
        return offsets
    }

    private fun advancePastCombiningMarks(text: String, startIndex: Int): Int {
        var idx = startIndex
        while (idx < text.length) {
            val nextCp = text.codePointAt(idx)
            if (!isCombiningMark(nextCp)) break
            idx += Character.charCount(nextCp)
        }
        return idx
    }

    private fun isCombiningMark(codePoint: Int): Boolean = when (Character.getType(codePoint).toByte()) {
        Character.NON_SPACING_MARK,
        Character.COMBINING_SPACING_MARK,
        Character.ENCLOSING_MARK,
        -> true
        else -> false
    }
}
