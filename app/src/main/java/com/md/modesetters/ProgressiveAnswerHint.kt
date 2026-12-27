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

    fun hintForStep(answerText: String?, step: Int): String? {
        if (step <= 0) return null
        val tokens = parseTokens(answerText)
        if (tokens.none { it.totalSteps > 0 }) return null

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
