package com.md

import com.md.modesetters.ProgressiveAnswerHint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressiveAnswerHintTest {

    @Test
    fun aliceWalker_revealsInitialsThenRoundRobinToFullAnswer() {
        val expected = listOf(
            "A_ W_",
            "Al_ W_",
            "Al_ Wa_",
            "Ali_ Wa_",
            "Ali_ Wal_",
            "Alic_ Wal_",
            "Alic_ Walk_",
            "Alice Walk_",
            "Alice Walke_",
            "Alice Walker",
        )

        assertTrue(ProgressiveAnswerHint.canGenerateHint("Alice Walker"))
        assertEquals(expected.size, ProgressiveAnswerHint.maxSteps("Alice Walker"))
        assertEquals(expected.size, ProgressiveAnswerHint.maxSteps("Alice Walker."))

        assertNull(ProgressiveAnswerHint.hintForStep("Alice Walker", 0))
        assertNull(ProgressiveAnswerHint.hintForStep("Alice Walker", -2))

        for ((index, exp) in expected.withIndex()) {
            val step = index + 1
            assertEquals("step $step", exp, ProgressiveAnswerHint.hintForStep("Alice Walker", step))
            assertEquals("trailing period step $step", exp, ProgressiveAnswerHint.hintForStep("Alice Walker.", step))
        }

        // Clamps at the full answer past maxSteps.
        assertEquals("Alice Walker", ProgressiveAnswerHint.hintForStep("Alice Walker", 11))
        assertEquals("Alice Walker", ProgressiveAnswerHint.hintForStep("Alice Walker", 99))
    }

    @Test
    fun blankAndNullAnswers_haveNoHint() {
        assertFalse(ProgressiveAnswerHint.canGenerateHint(null))
        assertFalse(ProgressiveAnswerHint.canGenerateHint(""))
        assertFalse(ProgressiveAnswerHint.canGenerateHint("   \t\n  "))
        assertEquals(0, ProgressiveAnswerHint.maxSteps(null))
        assertEquals(0, ProgressiveAnswerHint.maxSteps("   "))
        assertNull(ProgressiveAnswerHint.hintForStep(null, 1))
        assertNull(ProgressiveAnswerHint.hintForStep("   ", 1))
    }

    @Test
    fun singleLetterWords_haveNoUnderscoreAndWasteNoSteps() {
        assertEquals(3, ProgressiveAnswerHint.maxSteps("A dog"))
        assertEquals("A d_", ProgressiveAnswerHint.hintForStep("A dog", 1))
        assertEquals("A do_", ProgressiveAnswerHint.hintForStep("A dog", 2))
        assertEquals("A dog", ProgressiveAnswerHint.hintForStep("A dog", 3))

        assertEquals(3, ProgressiveAnswerHint.maxSteps("I am OK"))
        assertEquals("I a_ O_", ProgressiveAnswerHint.hintForStep("I am OK", 1))
        assertEquals("I am O_", ProgressiveAnswerHint.hintForStep("I am OK", 2))
        assertEquals("I am OK", ProgressiveAnswerHint.hintForStep("I am OK", 3))
    }

    @Test
    fun punctuationContractionsHyphensAndAcronyms_revealCleanly() {
        // Contraction
        assertEquals("D_ s_", ProgressiveAnswerHint.hintForStep("Don't stop.", 1))
        assertEquals("Do_ s_", ProgressiveAnswerHint.hintForStep("Don't stop.", 2))
        assertEquals("Do_ st_", ProgressiveAnswerHint.hintForStep("Don't stop.", 3))
        assertEquals("Don_ st_", ProgressiveAnswerHint.hintForStep("Don't stop.", 4))
        assertEquals("Don_ sto_", ProgressiveAnswerHint.hintForStep("Don't stop.", 5))
        assertEquals("Don't sto_", ProgressiveAnswerHint.hintForStep("Don't stop.", 6))
        assertEquals("Don't stop", ProgressiveAnswerHint.hintForStep("Don't stop.", 7))

        // Hyphenated word
        assertEquals("T_ C_", ProgressiveAnswerHint.hintForStep("Two-Phase Commit.", 1))
        assertEquals("Two-Phase Commit", ProgressiveAnswerHint.hintForStep("Two-Phase Commit.", ProgressiveAnswerHint.maxSteps("Two-Phase Commit.")))

        // Acronym with periods (trailing period stripped)
        assertEquals("U_", ProgressiveAnswerHint.hintForStep("U.S.A.", 1))
        assertEquals("U.S_", ProgressiveAnswerHint.hintForStep("U.S.A.", 2))
        assertEquals("U.S.A", ProgressiveAnswerHint.hintForStep("U.S.A.", 3))

        // Quotes and punctuation
        assertEquals("H_ w_", ProgressiveAnswerHint.hintForStep("\"Hello,\" world!", 1))
        assertEquals("Hello world", ProgressiveAnswerHint.hintForStep("\"Hello,\" world!", ProgressiveAnswerHint.maxSteps("\"Hello,\" world!")))
    }

    @Test
    fun nonAsciiAndSymbols_handleAccentsJapaneseTrailingSymbolsCurrencyAndSymbolOnly() {
        // Spanish punctuation and combining/precomposed accents
        assertEquals("B_ d_", ProgressiveAnswerHint.hintForStep("¿Buenos días?", 1))
        assertEquals("Bu_ d_", ProgressiveAnswerHint.hintForStep("¿Buenos días?", 2))
        assertEquals("Bu_ dí_", ProgressiveAnswerHint.hintForStep("¿Buenos días?", 3))
        assertEquals("Buenos días", ProgressiveAnswerHint.hintForStep("¿Buenos días?", ProgressiveAnswerHint.maxSteps("¿Buenos días?")))

        // Decomposed accent (i + combining acute) should stay grouped as one reveal step.
        val decomposed = "di\u0301a"
        assertEquals(3, ProgressiveAnswerHint.maxSteps(decomposed))
        assertEquals("d_", ProgressiveAnswerHint.hintForStep(decomposed, 1))
        assertEquals("d\u00ed_", ProgressiveAnswerHint.hintForStep(decomposed, 2))
        assertEquals("d\u00eda", ProgressiveAnswerHint.hintForStep(decomposed, 3))

        // Japanese text
        assertEquals(5, ProgressiveAnswerHint.maxSteps("ありがとう"))
        assertEquals("あ_", ProgressiveAnswerHint.hintForStep("ありがとう", 1))
        assertEquals("あり_", ProgressiveAnswerHint.hintForStep("ありがとう", 2))
        assertEquals("ありがとう", ProgressiveAnswerHint.hintForStep("ありがとう", 5))

        // Trailing symbols revealed on the final step
        assertEquals(2, ProgressiveAnswerHint.maxSteps("C++"))
        assertEquals("C_", ProgressiveAnswerHint.hintForStep("C++", 1))
        assertEquals("C++", ProgressiveAnswerHint.hintForStep("C++", 2))

        assertEquals(3, ProgressiveAnswerHint.maxSteps("50%"))
        assertEquals("5_", ProgressiveAnswerHint.hintForStep("50%", 1))
        assertEquals("50_", ProgressiveAnswerHint.hintForStep("50%", 2))
        assertEquals("50%", ProgressiveAnswerHint.hintForStep("50%", 3))

        // Currency prefix stays attached to the first digit reveal.
        assertEquals("\$1_", ProgressiveAnswerHint.hintForStep("\$100", 1))
        assertEquals("\$10_", ProgressiveAnswerHint.hintForStep("\$100", 2))
        assertEquals("\$100", ProgressiveAnswerHint.hintForStep("\$100", 3))

        // Symbol-only fallback
        assertEquals(2, ProgressiveAnswerHint.maxSteps("::"))
        assertEquals(":_", ProgressiveAnswerHint.hintForStep("::", 1))
        assertEquals("::", ProgressiveAnswerHint.hintForStep("::", 2))
    }

    @Test
    fun spokenHintForStep_speaksNatoInitialsThenSpacedLettersThenFullAnswer() {
        assertNull(ProgressiveAnswerHint.spokenHintForStep("Jane Doe", 0))
        assertEquals("Hint: Juliett, Delta.", ProgressiveAnswerHint.spokenHintForStep("Jane Doe", 1))
        assertEquals("Hint: J a, Delta.", ProgressiveAnswerHint.spokenHintForStep("Jane Doe", 2))
        assertEquals("Hint: J a, D o.", ProgressiveAnswerHint.spokenHintForStep("Jane Doe", 3))
        assertEquals(
            "Hint: Jane Doe.",
            ProgressiveAnswerHint.spokenHintForStep("Jane Doe", ProgressiveAnswerHint.maxSteps("Jane Doe"))
        )
    }

    @Test
    fun resolveGradeForHint_capsLightHintToHardAndHeavyHintToAgain() {
        // No hint used -> ratings untouched.
        val noHintGood = ProgressiveAnswerHint.resolveGradeForHint(4, "Jane Doe", 0)
        assertEquals(4, noHintGood.effectiveGrade)
        assertFalse(noHintGood.wasCapped)

        // Step 1 (initials nudge) on multi-letter answer -> Good/Easy capped to Hard (2).
        val step1Good = ProgressiveAnswerHint.resolveGradeForHint(4, "Jane Doe", 1)
        assertEquals(2, step1Good.effectiveGrade)
        assertTrue(step1Good.wasCapped)
        assertEquals(ProgressiveAnswerHint.HintGradeCapReason.CAPPED_HARD_LIGHT_HINT, step1Good.reason)

        val step1Easy = ProgressiveAnswerHint.resolveGradeForHint(5, "Jane Doe", 1)
        assertEquals(2, step1Easy.effectiveGrade)
        assertTrue(step1Easy.wasCapped)

        // Step 1 + already graded Hard -> stays Hard (not double-penalized).
        val step1Hard = ProgressiveAnswerHint.resolveGradeForHint(2, "Jane Doe", 1)
        assertEquals(2, step1Hard.effectiveGrade)
        assertFalse(step1Hard.wasCapped)

        // Step 1 + graded Again -> stays Again.
        val step1Again = ProgressiveAnswerHint.resolveGradeForHint(1, "Jane Doe", 1)
        assertEquals(1, step1Again.effectiveGrade)
        assertFalse(step1Again.wasCapped)

        // Step 3 on "Jane Doe" (7 chars; step 3 reveals 4/7 = 57% >= 50%) -> Heavy hint -> Again (1).
        val heavyGood = ProgressiveAnswerHint.resolveGradeForHint(4, "Jane Doe", 3)
        assertEquals(1, heavyGood.effectiveGrade)
        assertTrue(heavyGood.wasCapped)
        assertEquals(ProgressiveAnswerHint.HintGradeCapReason.CAPPED_AGAIN_HEAVY_HINT, heavyGood.reason)

        // Full reveal -> Again even if user chose Hard.
        val fullHard = ProgressiveAnswerHint.resolveGradeForHint(
            2,
            "Jane Doe",
            ProgressiveAnswerHint.maxSteps("Jane Doe")
        )
        assertEquals(1, fullHard.effectiveGrade)
        assertTrue(fullHard.wasCapped)

        // Single-character answer: step 1 reveals full answer -> Again.
        val singleChar = ProgressiveAnswerHint.resolveGradeForHint(4, "A", 1)
        assertEquals(1, singleChar.effectiveGrade)
        assertEquals(ProgressiveAnswerHint.HintGradeCapReason.CAPPED_AGAIN_HEAVY_HINT, singleChar.reason)
    }

    @Test
    fun dualVisualAndSpokenAnswers_deriveUsefulProgressiveAndSpokenHints() {
        val bangSource = ProgressiveAnswerHint.hintSourceText(
            visualAnswer = "!!",
            spokenAnswer = "Exclamation point, exclamation point.",
        )
        assertEquals("Exclamation point, exclamation point.", bangSource)
        assertEquals("E_ p_ e_ p_", ProgressiveAnswerHint.hintForStep(bangSource, 1))
        assertEquals("Hint: Echo, Papa, Echo, Papa.", ProgressiveAnswerHint.spokenHintForStep(bangSource, 1))
        // Step 1 on spoken form is a light hint (Hard), not an instant heavy-hint spoil.
        val bangGrade = ProgressiveAnswerHint.resolveGradeForHint(4, bangSource, 1)
        assertEquals(2, bangGrade.effectiveGrade)
        assertEquals(ProgressiveAnswerHint.HintGradeCapReason.CAPPED_HARD_LIGHT_HINT, bangGrade.reason)

        val pipeSource = ProgressiveAnswerHint.hintSourceText(
            visualAnswer = "string | number",
            spokenAnswer = "string pipe number.",
        )
        assertEquals("s_ p_ n_", ProgressiveAnswerHint.hintForStep(pipeSource, 1))
        assertEquals("Hint: Sierra, Papa, November.", ProgressiveAnswerHint.spokenHintForStep(pipeSource, 1))

        // Falls back cleanly to visual text when spoken override is blank/null.
        assertEquals("BinarySearch", ProgressiveAnswerHint.hintSourceText("BinarySearch", ""))
        assertEquals("BinarySearch", ProgressiveAnswerHint.hintSourceText("BinarySearch", null))
    }

    @Test
    fun legacySymbolOnlyAnswersWithoutSpokenOverride_speakSymbolNamesInsteadOfSilence() {
        assertEquals("Hint: colon.", ProgressiveAnswerHint.spokenHintForStep("::", 1))
        assertEquals("Hint: colon colon.", ProgressiveAnswerHint.spokenHintForStep("::", 2))
        assertEquals("Hint: exclamation point.", ProgressiveAnswerHint.spokenHintForStep("!!", 1))
        assertEquals(
            "Hint: exclamation point exclamation point.",
            ProgressiveAnswerHint.spokenHintForStep("!!", 2)
        )
    }
}
