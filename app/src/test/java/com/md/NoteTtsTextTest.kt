package com.md

import com.md.modesetters.NoteTtsText
import com.md.provider.AbstractNote
import com.md.provider.Note
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteTtsTextTest {

    @Test
    fun normalizeOverride_handlesBlankIdenticalAndDistinctValues() {
        assertEquals("", NoteTtsText.normalizeOverride("!!", null))
        assertEquals("", NoteTtsText.normalizeOverride("!!", ""))
        assertEquals("", NoteTtsText.normalizeOverride("!!", "   \n\t "))
        assertEquals("", NoteTtsText.normalizeOverride("BinarySearch", "BinarySearch"))
        assertEquals("", NoteTtsText.normalizeOverride("  BinarySearch  ", "BinarySearch"))
        assertEquals(
            "Exclamation point, exclamation point.",
            NoteTtsText.normalizeOverride("!!", "  Exclamation point, exclamation point.  ")
        )
    }

    @Test
    fun resolve_handlesSingleDualShortAndLongRepresentations() {
        val plain = NoteTtsText.resolve("BinarySearch", null)
        assertEquals("BinarySearch", plain.primaryDisplayText)
        assertFalse(plain.hasDistinctSpokenText)
        assertEquals("BinarySearch", plain.textForTts)
        assertEquals("BinarySearch", plain.textForProgressiveHint)

        val redundant = NoteTtsText.resolve("BinarySearch", "BinarySearch")
        assertFalse(redundant.hasDistinctSpokenText)
        assertNull(redundant.spokenOverride)

        val shortSymbols = NoteTtsText.resolve("!!", "Exclamation point, exclamation point.")
        assertTrue(shortSymbols.hasDistinctSpokenText)
        assertTrue(shortSymbols.isShortVisualExpression)
        assertEquals("!!", shortSymbols.primaryDisplayText)
        assertEquals("Exclamation point, exclamation point.", shortSymbols.textForTts)
        assertEquals("Exclamation point, exclamation point.", shortSymbols.textForProgressiveHint)

        val codeExpr = NoteTtsText.resolve("string | number", "string pipe number.")
        assertTrue(codeExpr.hasDistinctSpokenText)
        assertTrue(codeExpr.isShortVisualExpression)
        assertEquals("string pipe number.", codeExpr.textForTts)

        val longSentence = NoteTtsText.resolve(
            "In TypeScript, in destructuring { a: b }, is a given type b or renamed?",
            "In TypeScript, in destructuring curly a colon b close curly, is a given type b or renamed?"
        )
        assertTrue(longSentence.hasDistinctSpokenText)
        assertFalse(longSentence.isShortVisualExpression)

        val spokenOnlyFallback = NoteTtsText.resolve("", "Exclamation point, exclamation point.")
        assertFalse(spokenOnlyFallback.hasDistinctSpokenText)
        assertEquals("Exclamation point, exclamation point.", spokenOnlyFallback.primaryDisplayText)
        assertEquals("Exclamation point, exclamation point.", spokenOnlyFallback.textForTts)
    }

    @Test
    fun abstractNote_effectiveTtsTextRespectsApprovalStatusAndDeduplicates() {
        val note = Note("q.m4a", "a.m4a", 1).apply {
            id = 77
            questionTranscript = "Original spoken question"
            answerTranscript = "Original spoken answer"
            aiSuggestedQuestion = "In Kotlin, what is !! called?"
            aiSuggestedAnswer = "!!"
            questionTtsText = "In Kotlin, what is double bang called?"
            answerTtsText = "Exclamation point, exclamation point."
        }

        // PENDING and DISMISSED must fall back to original transcripts and hide overrides.
        note.aiSuggestionStatus = AbstractNote.AI_STATUS_PENDING
        assertNull(note.effectiveQuestionTtsOverride)
        assertNull(note.effectiveAnswerTtsOverride)
        assertEquals("Original spoken question", note.effectiveQuestionTtsText)
        assertEquals("Original spoken answer", note.effectiveAnswerTtsText)
        assertFalse(NoteTtsText.forAnswer(note).hasDistinctSpokenText)

        note.aiSuggestionStatus = AbstractNote.AI_STATUS_DISMISSED
        assertNull(note.effectiveQuestionTtsOverride)
        assertNull(note.effectiveAnswerTtsOverride)
        assertEquals("Original spoken question", note.effectiveQuestionTtsText)
        assertEquals("Original spoken answer", note.effectiveAnswerTtsText)

        // APPROVED exposes both visual and spoken override cleanly.
        note.aiSuggestionStatus = AbstractNote.AI_STATUS_APPROVED
        assertEquals("In Kotlin, what is !! called?", note.effectiveQuestionText)
        assertEquals("In Kotlin, what is double bang called?", note.effectiveQuestionTtsOverride)
        assertEquals("In Kotlin, what is double bang called?", note.effectiveQuestionTtsText)
        assertEquals("!!", note.effectiveAnswerText)
        assertEquals("Exclamation point, exclamation point.", note.effectiveAnswerTtsOverride)
        assertEquals("Exclamation point, exclamation point.", note.effectiveAnswerTtsText)
        assertTrue(NoteTtsText.forQuestion(note).hasDistinctSpokenText)
        assertTrue(NoteTtsText.forAnswer(note).hasDistinctSpokenText)

        // Identical override is suppressed as non-distinct.
        note.questionTtsText = "In Kotlin, what is !! called?"
        assertNull(note.effectiveQuestionTtsOverride)
        assertFalse(NoteTtsText.forQuestion(note).hasDistinctSpokenText)

        // Self-healed AI_STATUS_NONE + useTtsForAnswer exposes spoken override on that side only.
        note.aiSuggestionStatus = AbstractNote.AI_STATUS_NONE
        note.isUseTtsForQuestion = false
        note.isUseTtsForAnswer = true
        assertNull(note.effectiveQuestionTtsOverride)
        assertEquals("Exclamation point, exclamation point.", note.effectiveAnswerTtsOverride)
        assertEquals("Exclamation point, exclamation point.", note.effectiveAnswerTtsText)
    }
}
