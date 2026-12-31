package com.md

import com.md.composeModes.CurrentNotePartManager
import com.md.composeModes.OldNoteTranscriptContent
import com.md.composeModes.PracticeMode
import com.md.modesetters.DeckInfo
import com.md.modesetters.PlaybackRepeatCoordinator
import com.md.modesetters.PracticeModeStateHandler
import com.md.modesetters.TtsSpeakResult
import com.md.modesetters.TtsSpeaker
import com.md.provider.AbstractNote
import com.md.provider.Deck
import com.md.provider.Note
import com.md.receivers.TranscriptImportReceiver
import com.md.utils.KeepScreenOn
import com.md.workers.GeminiNoteWorker
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AiNoteFeaturesTest {

    private fun makeTestNote(): Note {
        val note = Note("123.m4a", "456.m4a", 1)
        note.id = 42
        note.questionTranscript = "Original question transcript"
        note.answerTranscript = "Original answer transcript"
        note.aiSuggestedQuestion = "Improved question"
        note.aiSuggestedAnswer = "Improved answer"
        return note
    }

    @Test
    fun effectiveText_returnsOriginalTranscriptUnlessApproved() {
        val note = makeTestNote()

        note.aiSuggestionStatus = AbstractNote.AI_STATUS_NONE
        assertEquals("Original question transcript", note.effectiveQuestionText)
        assertEquals("Original answer transcript", note.effectiveAnswerText)

        note.aiSuggestionStatus = AbstractNote.AI_STATUS_PENDING
        assertEquals("Original question transcript", note.effectiveQuestionText)
        assertEquals("Original answer transcript", note.effectiveAnswerText)

        note.aiSuggestionStatus = AbstractNote.AI_STATUS_DISMISSED
        assertEquals("Original question transcript", note.effectiveQuestionText)
        assertEquals("Original answer transcript", note.effectiveAnswerText)
    }

    @Test
    fun effectiveText_healsApprovedSideWhenStatusIsNoneAndUseTtsIsTrue() {
        val note = makeTestNote()
        note.aiSuggestionStatus = AbstractNote.AI_STATUS_NONE
        note.isUseTtsForQuestion = false
        note.isUseTtsForAnswer = true

        assertEquals("Original question transcript", note.effectiveQuestionText)
        assertEquals("Improved answer", note.effectiveAnswerText)

        note.isUseTtsForQuestion = true
        assertEquals("Improved question", note.effectiveQuestionText)

        // Never overrides PENDING or DISMISSED even if TTS flag was somehow set.
        note.aiSuggestionStatus = AbstractNote.AI_STATUS_PENDING
        assertEquals("Original question transcript", note.effectiveQuestionText)
        assertEquals("Original answer transcript", note.effectiveAnswerText)

        note.aiSuggestionStatus = AbstractNote.AI_STATUS_DISMISSED
        assertEquals("Original question transcript", note.effectiveQuestionText)
        assertEquals("Original answer transcript", note.effectiveAnswerText)
    }

    @Test
    fun applyReRecordedAudio_keepsUntouchedSideIntact() {
        // Re-recording Question on an approved Q+A TTS note leaves Answer completely untouched.
        val noteQ = makeTestNote().apply {
            aiSuggestionStatus = AbstractNote.AI_STATUS_APPROVED
            isUseTtsForQuestion = true
            isUseTtsForAnswer = true
            aiReviewedAt = 1_000L
            questionLocale = "fr"
            answerLocale = "es"
            questionTtsText = "Spoken Q"
            answerTtsText = "Spoken A"
            questionAudioUpdatedAt = 500L
            answerAudioUpdatedAt = 600L
        }
        CurrentNotePartManager.applyReRecordedAudio(
            note = noteQ,
            partIsAnswer = false,
            filename = "new_q.m4a",
            nowMs = 2_000L,
        )
        assertEquals("new_q.m4a", noteQ.question)
        assertEquals(2_000L, noteQ.questionAudioUpdatedAt)
        assertFalse(noteQ.isUseTtsForQuestion)
        assertEquals(null, noteQ.questionTranscript)
        assertEquals(null, noteQ.aiSuggestedQuestion)
        assertEquals("", noteQ.questionLocale)
        assertEquals("", noteQ.questionTtsText)

        assertEquals("456.m4a", noteQ.answer)
        assertEquals(600L, noteQ.answerAudioUpdatedAt)
        assertTrue(noteQ.isUseTtsForAnswer)
        assertEquals("Original answer transcript", noteQ.answerTranscript)
        assertEquals("Improved answer", noteQ.aiSuggestedAnswer)
        assertEquals("es", noteQ.answerLocale)
        assertEquals("Spoken A", noteQ.answerTtsText)
        assertEquals("Improved answer", noteQ.effectiveAnswerText)
        assertEquals("Spoken A", noteQ.effectiveAnswerTtsText)
        assertEquals(AbstractNote.AI_STATUS_APPROVED, noteQ.aiSuggestionStatus)
        assertEquals(0L, noteQ.aiReviewedAt)

        // Symmetric check: re-recording Answer leaves Question untouched.
        val noteA = makeTestNote().apply {
            aiSuggestionStatus = AbstractNote.AI_STATUS_APPROVED
            isUseTtsForQuestion = true
            isUseTtsForAnswer = true
            aiReviewedAt = 1_000L
            questionLocale = "fr"
            answerLocale = "es"
            questionTtsText = "Spoken Q"
            answerTtsText = "Spoken A"
        }
        CurrentNotePartManager.applyReRecordedAudio(
            note = noteA,
            partIsAnswer = true,
            filename = "new_a.m4a",
            nowMs = 3_000L,
        )
        assertEquals("new_a.m4a", noteA.answer)
        assertEquals(3_000L, noteA.answerAudioUpdatedAt)
        assertFalse(noteA.isUseTtsForAnswer)
        assertEquals(null, noteA.answerTranscript)
        assertEquals(null, noteA.aiSuggestedAnswer)
        assertEquals("", noteA.answerLocale)
        assertEquals("", noteA.answerTtsText)

        assertEquals("123.m4a", noteA.question)
        assertTrue(noteA.isUseTtsForQuestion)
        assertEquals("Improved question", noteA.effectiveQuestionText)
        assertEquals("fr", noteA.questionLocale)
        assertEquals("Spoken Q", noteA.questionTtsText)
        assertEquals("Spoken Q", noteA.effectiveQuestionTtsText)
        assertEquals(AbstractNote.AI_STATUS_APPROVED, noteA.aiSuggestionStatus)
        assertEquals(0L, noteA.aiReviewedAt)

        // If the untouched Answer had no approved AI/TTS state, status drops to NONE.
        val noteNoOtherAi = makeTestNote().apply {
            aiSuggestionStatus = AbstractNote.AI_STATUS_APPROVED
            isUseTtsForQuestion = true
            isUseTtsForAnswer = false
            aiSuggestedAnswer = null
        }
        CurrentNotePartManager.applyReRecordedAudio(
            note = noteNoOtherAi,
            partIsAnswer = false,
            filename = "new_q2.m4a",
            nowMs = 4_000L,
        )
        assertEquals(AbstractNote.AI_STATUS_NONE, noteNoOtherAi.aiSuggestionStatus)
        assertEquals(0L, noteNoOtherAi.aiReviewedAt)
    }

    @Test
    fun geminiResolvePostEvalFields_preservesUntouchedAnswerWhenQuestionReRecorded() {
        val candidate = GeminiNoteWorker.CandidateNote(
            id = 42,
            questionFile = "new_q.m4a",
            answerFile = "456.m4a",
            existingQuestionTranscript = null,
            existingAnswerTranscript = "Original answer",
            currentSuggestionStatus = AbstractNote.AI_STATUS_APPROVED,
            aiDecidedAt = 500L,
            useTtsForQuestion = false,
            useTtsForAnswer = true,
            questionAudioUpdatedAt = 2_000L,
            answerAudioUpdatedAt = 600L,
            aiReviewedAt = 0L,
            existingSuggestedQuestion = null,
            existingSuggestedAnswer = "Approved answer text",
            existingQuestionLocale = "",
            existingAnswerLocale = "es",
            existingQuestionTtsText = "",
            existingAnswerTtsText = "string pipe number.",
        )
        val eval = GeminiNoteWorker.GeminiNoteEvaluation(
            questionTranscript = "Updated question?",
            answerTranscript = "Re-transcribed answer",
            isDubious = false,
            dubiousReason = "",
            suggestedQuestion = "Updated { a: b } question?",
            suggestedAnswer = "Changed answer text",
            questionLocale = "",
            answerLocale = "",
            questionTtsText = "Updated curly a colon b close curly question?",
            answerTtsText = "Should be ignored",
        )

        val resolved = GeminiNoteWorker.resolvePostEvalFields(candidate, eval)
        assertTrue(resolved.applyAiFields)
        assertTrue(resolved.updateQuestionFields)
        assertFalse(resolved.updateAnswerFields)
        assertEquals("Updated { a: b } question?", resolved.stagedQuestion)
        assertEquals("Updated curly a colon b close curly question?", resolved.questionTtsText)
        assertEquals("Approved answer text", resolved.stagedAnswer)
        assertEquals("string pipe number.", resolved.answerTtsText)
        assertTrue(resolved.useTtsForAnswer)
        assertEquals("es", resolved.answerLocale)
        assertEquals(AbstractNote.AI_STATUS_APPROVED, resolved.newStatus)
    }

    @Test
    fun effectiveText_returnsSuggestedWhenApprovedAndNonBlank() {
        val note = makeTestNote()
        note.aiSuggestionStatus = AbstractNote.AI_STATUS_APPROVED

        assertEquals("Improved question", note.effectiveQuestionText)
        assertEquals("Improved answer", note.effectiveAnswerText)
    }

    @Test
    fun effectiveText_fallsBackToOriginalWhenApprovedSuggestionBlank() {
        val note = makeTestNote()
        note.aiSuggestionStatus = AbstractNote.AI_STATUS_APPROVED
        note.aiSuggestedQuestion = "   "
        note.aiSuggestedAnswer = null

        assertEquals("Original question transcript", note.effectiveQuestionText)
        assertEquals("Original answer transcript", note.effectiveAnswerText)
    }

    @Test
    fun noteClone_preservesAllAiAndPostponedFields() {
        val note = makeTestNote().apply {
            isAiIsDubious = true
            aiDubiousReason = "Too many items"
            aiSuggestionStatus = AbstractNote.AI_STATUS_APPROVED
            isUseTtsForQuestion = true
            isUseTtsForAnswer = false
            aiReviewedAt = 1_795_000_000_000L
            aiReviewModel = "antigravity-gemini-4-neon"
            postponedAt = 1_795_100_000_000L
            questionTranscriptModel = "mlx-whisper-large-v3-turbo-mac"
            answerTranscriptModel = "gemini-3.8-flash"
            aiFeedback = "Keep phrase hint open-ended"
            aiOriginalSuggestedQuestion = "Original AI question"
            aiOriginalSuggestedAnswer = "Original AI answer"
            aiDecidedAt = 1_795_200_000_000L
            markedForReviewAt = 1_795_300_000_000L
            aiHint = "Think of a triangular mnemonic"
            aiFeedbackAudio = "-1795300000123.m4a"
            aiFeedbackAudioTranscript = "Add a hint for the second word"
            questionLocale = "es"
            answerLocale = "ja"
            questionTtsText = "Spoken Q text"
            answerTtsText = "Spoken A text"
        }

        val cloned = note.clone()
        assertTrue(cloned.isAiIsDubious)
        assertEquals("Too many items", cloned.aiDubiousReason)
        assertEquals("Improved question", cloned.aiSuggestedQuestion)
        assertEquals("Improved answer", cloned.aiSuggestedAnswer)
        assertEquals(AbstractNote.AI_STATUS_APPROVED, cloned.aiSuggestionStatus)
        assertTrue(cloned.isUseTtsForQuestion)
        assertFalse(cloned.isUseTtsForAnswer)
        assertEquals(1_795_000_000_000L, cloned.aiReviewedAt)
        assertEquals("antigravity-gemini-4-neon", cloned.aiReviewModel)
        assertEquals(1_795_100_000_000L, cloned.postponedAt)
        assertEquals("mlx-whisper-large-v3-turbo-mac", cloned.questionTranscriptModel)
        assertEquals("gemini-3.8-flash", cloned.answerTranscriptModel)
        assertEquals("Keep phrase hint open-ended", cloned.aiFeedback)
        assertEquals("Original AI question", cloned.aiOriginalSuggestedQuestion)
        assertEquals("Original AI answer", cloned.aiOriginalSuggestedAnswer)
        assertEquals(1_795_200_000_000L, cloned.aiDecidedAt)
        assertEquals(1_795_300_000_000L, cloned.markedForReviewAt)
        assertTrue(cloned.isMarkedForReview)
        assertEquals("Think of a triangular mnemonic", cloned.aiHint)
        assertTrue(cloned.hasAiHint())
        assertEquals("-1795300000123.m4a", cloned.aiFeedbackAudio)
        assertTrue(cloned.hasAiFeedbackAudio())
        assertEquals("Add a hint for the second word", cloned.aiFeedbackAudioTranscript)
        assertEquals("es", cloned.questionLocale)
        assertEquals("ja", cloned.answerLocale)
        assertEquals("Spoken Q text", cloned.questionTtsText)
        assertEquals("Spoken A text", cloned.answerTtsText)
    }

    @Test
    fun mergeAmbiguousFeedback_addsTagWithoutDuplicatingOrDroppingNotes() {
        assertEquals("[Ambiguous]", PracticeModeStateHandler.mergeAmbiguousFeedback(null))
        assertEquals("[Ambiguous]", PracticeModeStateHandler.mergeAmbiguousFeedback("   "))
        assertEquals(
            "[Ambiguous] Could be multiple answers",
            PracticeModeStateHandler.mergeAmbiguousFeedback("Could be multiple answers")
        )
        assertEquals(
            "[Ambiguous] Already tagged",
            PracticeModeStateHandler.mergeAmbiguousFeedback("[Ambiguous] Already tagged")
        )
    }

    @Test
    fun tapCommandMapping_hasBadAndMarkInExpectedPositions() {
        assertEquals(8, ExternalClickCounter.MAX_COMMAND_COUNT)
        assertEquals("good", ExternalClickCounter.commandAnnouncement(1))
        assertEquals("bad", ExternalClickCounter.commandAnnouncement(2))
        assertEquals("back", ExternalClickCounter.commandAnnouncement(3))
        assertEquals("postpone", ExternalClickCounter.commandAnnouncement(4))
        assertEquals("mark", ExternalClickCounter.commandAnnouncement(5))
        assertEquals("mark", ExternalClickCounter.commandAnnouncement(5, isCurrentNoteMarked = false))
        assertEquals("unmark", ExternalClickCounter.commandAnnouncement(5, isCurrentNoteMarked = true))
        assertEquals("delete", ExternalClickCounter.commandAnnouncement(6))
        assertEquals("easy", ExternalClickCounter.commandAnnouncement(7))
        assertEquals("hard", ExternalClickCounter.commandAnnouncement(8))

        assertEquals(null, ExternalClickCounter.commandDisplayLabel(0))
        assertEquals("Good", ExternalClickCounter.commandDisplayLabel(1))
        assertEquals("Bad", ExternalClickCounter.commandDisplayLabel(2))
        assertEquals("Back", ExternalClickCounter.commandDisplayLabel(3))
        assertEquals("Postpone", ExternalClickCounter.commandDisplayLabel(4))
        assertEquals("Mark", ExternalClickCounter.commandDisplayLabel(5, isCurrentNoteMarked = false))
        assertEquals("Unmark", ExternalClickCounter.commandDisplayLabel(5, isCurrentNoteMarked = true))
        assertEquals("Delete", ExternalClickCounter.commandDisplayLabel(6))
        assertEquals("Easy", ExternalClickCounter.commandDisplayLabel(7))
        assertEquals("Hard", ExternalClickCounter.commandDisplayLabel(8))
        assertEquals(null, ExternalClickCounter.commandDisplayLabel(9))
    }

    @Test
    fun tapNavigation_stepsForwardBackwardAndCancelsOnFourPlus() {
        assertEquals(null, ExternalClickCounter.actionForTapCount(0))
        assertEquals(ExternalClickCounter.TapGroupAction.STEP_FORWARD, ExternalClickCounter.actionForTapCount(1))
        assertEquals(ExternalClickCounter.TapGroupAction.EXECUTE, ExternalClickCounter.actionForTapCount(2))
        assertEquals(ExternalClickCounter.TapGroupAction.STEP_BACKWARD, ExternalClickCounter.actionForTapCount(3))
        assertEquals(ExternalClickCounter.TapGroupAction.CANCEL, ExternalClickCounter.actionForTapCount(4))
        assertEquals(ExternalClickCounter.TapGroupAction.CANCEL, ExternalClickCounter.actionForTapCount(5))
        assertEquals(ExternalClickCounter.TapGroupAction.CANCEL, ExternalClickCounter.actionForTapCount(8))

        // Forward progression wraps 8 -> 1 and starts from 0 -> 1.
        assertEquals(1, ExternalClickCounter.nextCommand(0))
        assertEquals(2, ExternalClickCounter.nextCommand(1))
        assertEquals(8, ExternalClickCounter.nextCommand(7))
        assertEquals(1, ExternalClickCounter.nextCommand(8))

        // Backward progression goes Hard (8) -> Easy (7) -> ... -> Good (1) and wraps to Hard (8).
        assertEquals(7, ExternalClickCounter.previousCommand(8))
        assertEquals(6, ExternalClickCounter.previousCommand(7))
        assertEquals(1, ExternalClickCounter.previousCommand(2))
        assertEquals(8, ExternalClickCounter.previousCommand(1))
        assertEquals(8, ExternalClickCounter.previousCommand(0))
    }

    @Test
    fun questionModeClickMenu_exposesProceedHintAndHidesGradingOptions() {
        assertEquals(6, ExternalClickCounter.QUESTION_MAX_COMMAND_COUNT)
        assertEquals(6, ExternalClickCounter.maxCommandCount(isAnswerMode = false))
        assertEquals(8, ExternalClickCounter.maxCommandCount(isAnswerMode = true))

        assertEquals("proceed", ExternalClickCounter.commandAnnouncement(1, isAnswerMode = false))
        assertEquals("hint", ExternalClickCounter.commandAnnouncement(2, isAnswerMode = false))
        assertEquals("back", ExternalClickCounter.commandAnnouncement(3, isAnswerMode = false))
        assertEquals("postpone", ExternalClickCounter.commandAnnouncement(4, isAnswerMode = false))
        assertEquals("mark", ExternalClickCounter.commandAnnouncement(5, isCurrentNoteMarked = false, isAnswerMode = false))
        assertEquals("unmark", ExternalClickCounter.commandAnnouncement(5, isCurrentNoteMarked = true, isAnswerMode = false))
        assertEquals("delete", ExternalClickCounter.commandAnnouncement(6, isAnswerMode = false))
        assertEquals("unknown command", ExternalClickCounter.commandAnnouncement(7, isAnswerMode = false))
        assertEquals("unknown command", ExternalClickCounter.commandAnnouncement(8, isAnswerMode = false))

        assertEquals("Proceed", ExternalClickCounter.commandDisplayLabel(1, isAnswerMode = false))
        assertEquals("Hint", ExternalClickCounter.commandDisplayLabel(2, isAnswerMode = false))
        assertEquals("Back", ExternalClickCounter.commandDisplayLabel(3, isAnswerMode = false))
        assertEquals("Postpone", ExternalClickCounter.commandDisplayLabel(4, isAnswerMode = false))
        assertEquals("Mark", ExternalClickCounter.commandDisplayLabel(5, isCurrentNoteMarked = false, isAnswerMode = false))
        assertEquals("Unmark", ExternalClickCounter.commandDisplayLabel(5, isCurrentNoteMarked = true, isAnswerMode = false))
        assertEquals("Delete", ExternalClickCounter.commandDisplayLabel(6, isAnswerMode = false))
        assertEquals(null, ExternalClickCounter.commandDisplayLabel(7, isAnswerMode = false))
        assertEquals(null, ExternalClickCounter.commandDisplayLabel(8, isAnswerMode = false))

        // Forward wraps 6 -> 1; backward wraps 1 -> 6 and 0 -> 6.
        assertEquals(1, ExternalClickCounter.nextCommand(0, isAnswerMode = false))
        assertEquals(2, ExternalClickCounter.nextCommand(1, isAnswerMode = false))
        assertEquals(6, ExternalClickCounter.nextCommand(5, isAnswerMode = false))
        assertEquals(1, ExternalClickCounter.nextCommand(6, isAnswerMode = false))
        assertEquals(5, ExternalClickCounter.previousCommand(6, isAnswerMode = false))
        assertEquals(6, ExternalClickCounter.previousCommand(1, isAnswerMode = false))
        assertEquals(6, ExternalClickCounter.previousCommand(0, isAnswerMode = false))
    }

    @Test
    fun extractOutputText_supportsOutputTextField() {
        val resp = JSONObject().put("output_text", "{\"isDubious\":false}")
        assertEquals("{\"isDubious\":false}", GeminiNoteWorker.extractOutputTextFromInteraction(resp))
    }

    @Test
    fun extractOutputText_supportsStepsModelOutput() {
        val step = JSONObject()
            .put("type", "model_output")
            .put(
                "content",
                JSONArray().put(
                    JSONObject()
                        .put("type", "text")
                        .put("text", "{\"questionTranscript\":\"Hello\"}")
                )
            )
        val resp = JSONObject().put("steps", JSONArray().put(step))
        assertEquals("{\"questionTranscript\":\"Hello\"}", GeminiNoteWorker.extractOutputTextFromInteraction(resp))
    }

    @Test
    fun extractOutputText_supportsLegacyOutputsArray() {
        val resp = JSONObject().put(
            "outputs",
            JSONArray().put(
                JSONObject()
                    .put("type", "text")
                    .put("text", "{\"answerTranscript\":\"World\"}")
            )
        )
        assertEquals("{\"answerTranscript\":\"World\"}", GeminiNoteWorker.extractOutputTextFromInteraction(resp))
    }

    @Test
    fun extractOutputText_throwsWhenEmpty() {
        assertThrows(IllegalStateException::class.java) {
            GeminiNoteWorker.extractOutputTextFromInteraction(JSONObject())
        }
    }

    @Test
    fun stripMarkdownJsonFences_cleansCodeBlocks() {
        val fenced = "```json\n{\"a\": 1}\n```"
        assertEquals("{\"a\": 1}", GeminiNoteWorker.stripMarkdownJsonFences(fenced))

        val plainFenced = "```\n{\"b\": 2}\n```"
        assertEquals("{\"b\": 2}", GeminiNoteWorker.stripMarkdownJsonFences(plainFenced))

        val plain = "  {\"c\": 3}  "
        assertEquals("{\"c\": 3}", GeminiNoteWorker.stripMarkdownJsonFences(plain))
    }

    @Test
    fun playbackRepeatCoordinator_usesDefaultDelayWithoutClicks() {
        var now = 1_000L
        val coordinator = PlaybackRepeatCoordinator(clockMs = { now })

        assertFalse(coordinator.isPostponedNow())
        assertEquals(2_000L, coordinator.remainingWaitMs(playbackFinishedAtMs = 1_000L))

        now = 2_500L
        assertEquals(500L, coordinator.remainingWaitMs(playbackFinishedAtMs = 1_000L))

        now = 3_000L
        assertEquals(0L, coordinator.remainingWaitMs(playbackFinishedAtMs = 1_000L))
    }

    @Test
    fun playbackRepeatCoordinator_postponesRepeatBy10SecondsOnClicksAndSlidesForward() {
        var now = 1_000L
        val coordinator = PlaybackRepeatCoordinator(clockMs = { now })

        // Playback finished at t=1000; click arrives at t=2500 -> postpone until t=12500.
        now = 2_500L
        coordinator.postponeAfterClick()
        assertTrue(coordinator.isPostponedNow())
        assertEquals(10_000L, coordinator.remainingWaitMs(playbackFinishedAtMs = 1_000L))

        // Another menu click arrives at t=5000 -> slides postpone window to t=15000.
        now = 5_000L
        coordinator.postponeAfterClick()
        assertEquals(10_000L, coordinator.remainingWaitMs(playbackFinishedAtMs = 1_000L))

        // At t=14999 still postponed; at t=15000 repeat may resume.
        now = 14_999L
        assertTrue(coordinator.isPostponedNow())
        assertEquals(1L, coordinator.remainingWaitMs(playbackFinishedAtMs = 1_000L))

        now = 15_000L
        assertFalse(coordinator.isPostponedNow())
        assertEquals(0L, coordinator.remainingWaitMs(playbackFinishedAtMs = 1_000L))
    }

    @Test
    fun playbackRepeatCoordinator_clearForNewNotePartCancelsPostponement() {
        var now = 5_000L
        val coordinator = PlaybackRepeatCoordinator(clockMs = { now })

        coordinator.postponeAfterClick()
        assertTrue(coordinator.isPostponedNow())

        coordinator.clearForNewNotePart()
        assertFalse(coordinator.isPostponedNow())
        assertEquals(2_000L, coordinator.remainingWaitMs(playbackFinishedAtMs = 5_000L))
    }

    @Test
    fun ttsSpeaker_usesTwentyPercentFasterSpeechRates() {
        assertEquals(1.2f, TtsSpeaker.DEFAULT_SPEECH_RATE, 0.001f)
        assertEquals(1.2f, TtsSpeaker.speechRateFor(speedUp = false), 0.001f)
        assertEquals(1.68f, TtsSpeaker.speechRateFor(speedUp = true), 0.001f)
    }

    @Test
    fun ttsSpeaker_stopImmediatelyInterruptsPendingCallbacks() {
        val results = mutableListOf<TtsSpeakResult>()
        TtsSpeaker.registerPendingCallbackForTest("test_utt_1") { results.add(it) }
        TtsSpeaker.registerPendingCallbackForTest("test_utt_2") { results.add(it) }
        assertEquals(2, TtsSpeaker.pendingCallbackCountForTest())

        TtsSpeaker.stop()

        assertEquals(listOf(TtsSpeakResult.INTERRUPTED, TtsSpeakResult.INTERRUPTED), results)
        assertEquals(0, TtsSpeaker.pendingCallbackCountForTest())
    }

    @Test
    fun shouldApplyDeckMove_guardsSourceDeckAndSkipsRedundantMoves() {
        assertTrue(TranscriptImportReceiver.shouldApplyDeckMove(currentCategory = 1, targetDeckId = 1009, onlyFromCategory = 1))
        assertFalse(TranscriptImportReceiver.shouldApplyDeckMove(currentCategory = 1003, targetDeckId = 1009, onlyFromCategory = 1))
        assertFalse(TranscriptImportReceiver.shouldApplyDeckMove(currentCategory = 1009, targetDeckId = 1009, onlyFromCategory = null))
        assertFalse(TranscriptImportReceiver.shouldApplyDeckMove(currentCategory = 1, targetDeckId = -1, onlyFromCategory = 1))
        assertTrue(TranscriptImportReceiver.shouldApplyDeckMove(currentCategory = 1, targetDeckId = 1009, onlyFromCategory = null))
    }

    @Test
    fun retiredInactiveDeck_isMarkedInactiveByDeckInfo() {
        val retiredDeck = DeckInfo(Deck(1009, "Retired (saved) inactive"), null)
        val activeDeck = DeckInfo(Deck(1, "New Trivia (saved) active"), null)
        assertFalse(retiredDeck.isActive)
        assertTrue(activeDeck.isActive)
    }

    @Test
    fun oldNoteTranscriptContent_handlesEmptyPartialAndFullTranscripts() {
        val empty = OldNoteTranscriptContent.from(null, "   ")
        assertFalse(empty.hasContent)
        assertEquals(null, empty.question)
        assertEquals(null, empty.answer)

        val questionOnly = OldNoteTranscriptContent.from("  What is Alpha Bravo? ", "")
        assertTrue(questionOnly.hasContent)
        assertEquals("What is Alpha Bravo?", questionOnly.question)
        assertEquals(null, questionOnly.answer)

        val answerOnly = OldNoteTranscriptContent.from(null, "  Always Be Closing  ")
        assertTrue(answerOnly.hasContent)
        assertEquals(null, answerOnly.question)
        assertEquals("Always Be Closing", answerOnly.answer)

        val both = OldNoteTranscriptContent.from(" Q text ", " A text ")
        assertTrue(both.hasContent)
        assertEquals("Q text", both.question)
        assertEquals("A text", both.answer)
    }

    @Test
    fun keepScreenOn_suppressesStayAwakeWarningDuringPracticeRecordingAndStaging() {
        assertTrue(KeepScreenOn.isRecordingPracticeMode(PracticeMode.Recording))
        assertTrue(KeepScreenOn.isRecordingPracticeMode(PracticeMode.RecordingFeedback))
        assertFalse(KeepScreenOn.isRecordingPracticeMode(PracticeMode.Practicing))
        assertFalse(KeepScreenOn.isRecordingPracticeMode(PracticeMode.Marking))
        assertFalse(KeepScreenOn.isRecordingPracticeMode(PracticeMode.Deleting))

        assertTrue(KeepScreenOn.shouldSuppressStayAwakeWarning(hasActiveNote = true, practiceMode = PracticeMode.Recording))
        assertTrue(KeepScreenOn.shouldSuppressStayAwakeWarning(hasActiveNote = true, practiceMode = PracticeMode.RecordingFeedback))
        assertTrue(KeepScreenOn.shouldSuppressStayAwakeWarning(hasActiveNote = false, practiceMode = PracticeMode.Practicing))
        assertFalse(KeepScreenOn.shouldSuppressStayAwakeWarning(hasActiveNote = true, practiceMode = PracticeMode.Practicing))
    }
}
