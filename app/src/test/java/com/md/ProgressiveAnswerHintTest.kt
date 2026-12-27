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
}
