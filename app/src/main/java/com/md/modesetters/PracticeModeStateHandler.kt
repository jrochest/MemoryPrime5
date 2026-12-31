package com.md.modesetters

import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.md.AudioPlayer
import com.md.AudioRecorder
import com.md.CategorySingleton
import com.md.DbNoteEditor
import com.md.DbRepEditor
import com.md.FocusedQueueStateModel
import com.md.SpacedRepeaterActivity
import com.md.application.MainDispatcher
import com.md.composeModes.CurrentNotePartManager
import com.md.composeModes.Mode
import com.md.composeModes.PracticeMode
import com.md.composeModes.PracticeModeViewModel
import com.md.composeModes.SettingsModeStateModel
import com.md.isAtLeastResumed
import com.md.provider.AbstractNote
import com.md.provider.AbstractRep
import com.md.provider.Note
import com.md.utils.ToastSingleton
import com.md.viewmodel.TopModeFlowProvider
import com.md.workers.AiSuggestionEvents
import com.md.workers.GeminiConfigStore
import dagger.hilt.android.qualifiers.ActivityContext
import dagger.hilt.android.scopes.ActivityScoped
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import java.util.Deque
import javax.inject.Inject
import kotlin.coroutines.coroutineContext

/**
 * Tracks click-driven postponement of automatic Q/A playback repeats so menu tap TTS
 * announcements are never cut off or talked over by the next repeat cycle.
 */
internal class PlaybackRepeatCoordinator(
    private val clockMs: () -> Long = { SystemClock.uptimeMillis() },
    val defaultRepeatDelayMs: Long = DEFAULT_REPEAT_DELAY_MS,
    val clickPostponeDurationMs: Long = MENU_CLICK_REPEAT_POSTPONE_MS,
) {
    @Volatile
    private var postponedUntilMs: Long = 0L

    fun postponeAfterClick(durationMs: Long = clickPostponeDurationMs) {
        val target = clockMs() + durationMs
        if (target > postponedUntilMs) {
            postponedUntilMs = target
        }
    }

    fun clearForNewNotePart() {
        postponedUntilMs = 0L
    }

    fun isPostponedNow(): Boolean = clockMs() < postponedUntilMs

    fun remainingWaitMs(playbackFinishedAtMs: Long): Long {
        val defaultResumeAt = playbackFinishedAtMs + defaultRepeatDelayMs
        val target = maxOf(defaultResumeAt, postponedUntilMs)
        return (target - clockMs()).coerceAtLeast(0L)
    }

    companion object {
        const val DEFAULT_REPEAT_DELAY_MS = 2_000L
        const val MENU_CLICK_REPEAT_POSTPONE_MS = 10_000L
    }
}

@ActivityScoped
class PracticeModeStateHandler @Inject constructor(
    val currentNotePartManager: CurrentNotePartManager,
    @ActivityContext val context: Context,
    private val focusedQueueStateModel: FocusedQueueStateModel,
    private val modeFlowProvider: TopModeFlowProvider,
    private val practiceModeViewModel: PracticeModeViewModel,
    private val deckLoadManager: DeckLoadManager,
    private val audioPlayer: AudioPlayer,
    private val settingsStateModel: SettingsModeStateModel,
    @MainDispatcher private val mainDispatcher: CoroutineDispatcher,
) {
    val activity: SpacedRepeaterActivity = context as SpacedRepeaterActivity

    private val lastNoteList: Deque<Note> = ArrayDeque()
    private var lastNoteRep: AbstractRep? = null
    private var lastTtsPlayedQuestionNoteId: Int = -1
    private val chimedNoteIdsThisSession = mutableSetOf<Int>()
    private val repeatCoordinator = PlaybackRepeatCoordinator()

    private var originalSize = 0
    private var missCounter = 0

    /**
     * Postpones the next automatic Q/A repeat for [durationMs] (default 10s) so menu click
     * announcements and tap navigation don't collide with card replay.
     */
    fun postponePlaybackRepeat(durationMs: Long = PlaybackRepeatCoordinator.MENU_CLICK_REPEAT_POSTPONE_MS) {
        repeatCoordinator.postponeAfterClick(durationMs)
    }

    private suspend fun awaitBeforeNextRepeat(playbackFinishedAtMs: Long) {
        while (coroutineContext.isActive) {
            while (!activity.isAtLeastResumed()) {
                delay(1000)
            }
            val remaining = repeatCoordinator.remainingWaitMs(playbackFinishedAtMs)
            if (remaining > 0L) {
                delay(minOf(remaining, 200L))
                continue
            }
            if (TtsSpeaker.isSpeakingAnnouncement()) {
                TtsSpeaker.awaitActiveAnnouncement()
                continue
            }
            // This tone is mostly helpful to avoid the bluetooth speakers being off during
            // replay.
            val unused = activity.lifecycleScope.async { activity.lowVolumePrimeSpeakerTone() }
            delay(500)
            // Re-check in case a click or activity pause arrived during the 500ms speaker-prime window.
            if (activity.isAtLeastResumed() &&
                !repeatCoordinator.isPostponedNow() &&
                !TtsSpeaker.isSpeakingAnnouncement()
            ) {
                break
            }
        }
    }

    fun onSwitchToMode() {
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                combine(
                    flow = modeFlowProvider.modeModel,
                    flow2 = practiceModeViewModel.practiceStateFlow,
                    flow3 = focusedQueueStateModel.deck,
                    // Restart playback only when the note or part changes. An AI refresh
                    // re-emits the same note/part with updated fields, and that must not
                    // replay the question mid-session. The play loop re-reads the latest
                    // value on each pass, so it still picks up the refreshed text.
                    flow4 = currentNotePartManager.noteStateFlow.distinctUntilChanged { old, new ->
                        old?.currentNote?.id == new?.currentNote?.id &&
                            old?.notePart === new?.notePart
                    }
                ) { mode: Mode, practiceMode: PracticeMode, deckInfo: DeckInfo?,
                    noteState: CurrentNotePartManager.NoteState? ->
                    if (mode != Mode.Practice || practiceMode != PracticeMode.Practicing) {
                        MoveManager.cancelJobs()
                        return@combine
                    }


                    if (deckInfo == null) {
                        // Do nothing until a new deck is loaded, and only upon user action.
                        return@combine
                    }

                    if (deckInfo.revisionQueue.isEmpty()) {
                        TtsSpeaker.speak("Deck done")
                    }

                    if (noteState == null) {
                        // The user tapping proceed will load the next deck and note.
                        return@combine
                    }

                    // Ensure that we don't allow the user to go forward without playing through the
                    // audio file once.
                    practiceModeViewModel.hasPlayedCurrentNotePartOrIgnoredAProceed.value = false
                    if (noteState.notePart.partIsAnswer ||
                        practiceModeViewModel.hintRevealStateFlow.value?.noteId != noteState.currentNote.id
                    ) {
                        practiceModeViewModel.hintRevealStateFlow.value = null
                    }
                    // Preserve activeNoteHintUsedStepFlow across Question -> Answer on the same note
                    // so Answer-side grading respects any progressive hint revealed on the Question side.
                    if (practiceModeViewModel.activeNoteHintUsedStepFlow.value?.noteId != noteState.currentNote.id) {
                        practiceModeViewModel.activeNoteHintUsedStepFlow.value = null
                    }
                    repeatCoordinator.clearForNewNotePart()
                    MoveManager.replaceMoveJobWith(activity.lifecycleScope.launch(mainDispatcher) {
                        // Let any short command confirmation ("bad", "postponed", "back", etc.)
                        // finish speaking before starting playback for the newly focused note/part.
                        TtsSpeaker.awaitActiveAnnouncement()
                        while (isActive) {
                            while (!activity.isAtLeastResumed()) {
                                delay(1000)
                            }
                            val noteState =
                                currentNotePartManager.noteStateFlow.value ?: return@launch

                            val part = noteState.notePart
                            val note = checkNotNull(noteState.currentNote)

                            val enableProceedJob = launch {
                                delay(3000)
                                practiceModeViewModel.hasPlayedCurrentNotePartOrIgnoredAProceed.value = true
                            }

                            if (part.partIsAnswer) {
                                val answerText = note.effectiveAnswerTtsText
                                val useTts = (note.isUseTtsForAnswer || note.answer.isNullOrBlank()) &&
                                    !answerText.isNullOrBlank()
                                val ttsResult = if (useTts) {
                                    audioPlayer.pause()
                                    TtsSpeaker.speakAndAwaitCompletionResult(
                                        answerText!!,
                                        speedUp = settingsStateModel.speedUpPlayback.value,
                                        localeTag = note.answerLocale,
                                    )
                                } else {
                                    TtsSpeakResult.UNAVAILABLE_OR_ERROR
                                }
                                // Only fall back to the .m4a clip when TTS wasn't used or failed —
                                // never when TTS was intentionally interrupted by a menu click.
                                if (ttsResult == TtsSpeakResult.UNAVAILABLE_OR_ERROR &&
                                    !note.answer.isNullOrBlank()
                                ) {
                                    audioPlayer.suspendPlayReturningTrueIfLoadedFileChanged(
                                        note.answer
                                    )
                                }
                            } else {
                                val questionText = note.effectiveQuestionTtsText
                                val useTts = (note.isUseTtsForQuestion || note.question.isNullOrBlank()) &&
                                    !questionText.isNullOrBlank()
                                val ttsResult = if (useTts) {
                                    audioPlayer.pause()
                                    val firstPlay = lastTtsPlayedQuestionNoteId != note.id
                                    val firstResult = TtsSpeaker.speakAndAwaitCompletionResult(
                                        questionText!!,
                                        speedUp = settingsStateModel.speedUpPlayback.value,
                                        localeTag = note.questionLocale,
                                    )
                                    if (firstResult != TtsSpeakResult.UNAVAILABLE_OR_ERROR && firstPlay) {
                                        lastTtsPlayedQuestionNoteId = note.id
                                    }
                                    if (firstResult == TtsSpeakResult.COMPLETED &&
                                        firstPlay &&
                                        activity.isAtLeastResumed() &&
                                        !repeatCoordinator.isPostponedNow() &&
                                        !TtsSpeaker.isSpeakingAnnouncement()
                                    ) {
                                        TtsSpeaker.speakAndAwaitCompletionResult(
                                            questionText,
                                            speedUp = settingsStateModel.speedUpPlayback.value,
                                            localeTag = note.questionLocale,
                                        )
                                    } else {
                                        firstResult
                                    }
                                } else {
                                    TtsSpeakResult.UNAVAILABLE_OR_ERROR
                                }
                                if (ttsResult == TtsSpeakResult.UNAVAILABLE_OR_ERROR &&
                                    !note.question.isNullOrBlank()
                                ) {
                                    val firstPlay =
                                        audioPlayer.suspendPlayReturningTrueIfLoadedFileChanged(
                                            note.question
                                        )
                                    if (firstPlay && !repeatCoordinator.isPostponedNow()) {
                                        // Play twice without a break the first time.
                                        audioPlayer.suspendPlayReturningTrueIfLoadedFileChanged(
                                            note.question
                                        )
                                    }
                                }
                                if (note.aiSuggestionStatus == AbstractNote.AI_STATUS_PENDING &&
                                    GeminiConfigStore.isImprovementChimeEnabled(context) &&
                                    chimedNoteIdsThisSession.add(note.id)
                                ) {
                                    activity.improvementChimeTone()
                                }
                            }
                            enableProceedJob.cancel()
                            practiceModeViewModel.hasPlayedCurrentNotePartOrIgnoredAProceed.value =
                                true

                            // Preload in parallel while the delay occurs.
                            activity.lifecycleScope.launch(mainDispatcher) {
                                deckInfo.revisionQueue.preload()
                            }
                            awaitBeforeNextRepeat(SystemClock.uptimeMillis())
                        }
                    })
                }.collect {}
            }
        }

        activity.lifecycleScope.launch {
            focusedQueueStateModel.deck.collect {
                val deck = it ?: return@collect
                originalSize = deck.revisionQueue.getSize()
                lastNoteList.clear()
                // Let's just load up the learn question also to get it ready.
                setupQuestionMode()
            }
        }
    }

    fun undo() {
        val noteState = currentNotePartManager.noteStateFlow.value ?: return
        if (noteState.notePart.partIsAnswer) {
            undoFromAnswerToQuestion()
        } else {
            undoFromQuestionToAnswerMode()
        }
    }

    // Used to indicate an answer was not remembered or proceed for a question.
    fun secondaryAction() {
        handlePracticeNoteState(noFocusedNoteHandler = {
            TtsSpeaker.speak("single tap to proceed")
        }, focusedNoteExistsHandler = { noteState ->
            if (shouldProceed()) return@handlePracticeNoteState
            if (noteState.notePart.partIsAnswer) {
                TtsSpeaker.speak("bad bad")
                updateScoreAndMoveToNext(1, noteState.currentNote)
            } else {
                setupAnswerMode()
            }
        })
    }

    /**
     * Returns whether the currently displayed practice note is already marked for AI review.
     */
    fun isCurrentNoteMarkedForReview(): Boolean =
        currentNotePartManager.noteStateFlow.value?.currentNote?.isMarkedForReview == true

    /**
     * Toggles the "Mark for review" flag on the currently displayed practice note so Antigravity
     * can pick it up in the cumulative review report. Stays on the current card without restarting audio.
     * Returns true if now marked, false if now unmarked, or null if no note is focused.
     */
    fun toggleMarkCurrentNoteForReview(): Boolean? {
        postponePlaybackRepeat()
        val noteState = currentNotePartManager.noteStateFlow.value ?: return null
        val currentNote = noteState.currentNote
        val newMarkedAt = if (currentNote.isMarkedForReview) 0L else System.currentTimeMillis()
        val updated = currentNote.clone().apply {
            markedForReviewAt = newMarkedAt
        }
        DbNoteEditor.instance?.updateMarkedForReviewAt(updated.id, newMarkedAt)
        currentNotePartManager.refreshCurrentNoteIfMatches(updated)
        deckLoadManager.updateNote(updated, keepQueueLocation = true)
        AiSuggestionEvents.notifyDbChanged()
        return newMarkedAt > 0L
    }

    /**
     * Marks the current note for review with an "[Ambiguous]" tag so Antigravity knows the prompt
     * is too open-ended and needs clarifying context, contrast, or a mnemonic/phonetic cue.
     */
    fun markCurrentNoteAmbiguous(): Boolean {
        postponePlaybackRepeat()
        val noteState = currentNotePartManager.noteStateFlow.value ?: return false
        val currentNote = noteState.currentNote
        val nowMs = System.currentTimeMillis()
        val mergedFeedback = mergeAmbiguousFeedback(currentNote.aiFeedback)
        val updated = currentNote.clone().apply {
            markedForReviewAt = nowMs
            aiFeedback = mergedFeedback
        }
        DbNoteEditor.instance?.updateMarkWithFeedback(updated.id, nowMs, mergedFeedback)
        currentNotePartManager.refreshCurrentNoteIfMatches(updated)
        deckLoadManager.updateNote(updated, keepQueueLocation = true)
        AiSuggestionEvents.notifyDbChanged()
        return true
    }

    /**
     * Attaches a recorded voice feedback .m4a clip to the current note and marks it for Antigravity
     * sync/transcription so the note can be improved later without altering its Q/A audio.
     */
    fun saveFeedbackAudioForCurrentNote(audioFilename: String): Boolean {
        postponePlaybackRepeat()
        val noteState = currentNotePartManager.noteStateFlow.value ?: return false
        val currentNote = noteState.currentNote
        val oldFeedbackAudio = currentNote.aiFeedbackAudio
        if (!oldFeedbackAudio.isNullOrBlank() && oldFeedbackAudio != audioFilename) {
            AudioRecorder.deleteFile(oldFeedbackAudio)
        }
        val nowMs = System.currentTimeMillis()
        val updated = currentNote.clone().apply {
            markedForReviewAt = nowMs
            aiFeedbackAudio = audioFilename
            aiFeedbackAudioTranscript = ""
        }
        DbNoteEditor.instance?.updateFeedbackAudio(updated.id, nowMs, audioFilename)
        currentNotePartManager.refreshCurrentNoteIfMatches(updated)
        deckLoadManager.updateNote(updated, keepQueueLocation = true)
        AiSuggestionEvents.notifyDbChanged()
        return true
    }

    /**
     * Returns whether the currently focused note part is the Answer side (false on Question or empty).
     */
    fun isCurrentPartAnswer(): Boolean =
        currentNotePartManager.noteStateFlow.value?.notePart?.partIsAnswer == true

    /**
     * Returns the highest progressive hint step used on [noteId] during its Question phase, or 0.
     */
    fun hintStepUsedForNote(noteId: Int): Int {
        val used = practiceModeViewModel.activeNoteHintUsedStepFlow.value
        return if (used != null && used.noteId == noteId) used.step else 0
    }

    /**
     * Advances and displays the next progressive initials-based hint step for the current note's
     * answer, postponing Q/A auto-repeat so requesting a hint never overlaps replay.
     *
     * When [speakHint] is true (e.g. triggered eyes-free from the click menu in Question mode),
     * speaks the progressive NATO/letter hint via TTS.
     */
    fun revealNextHintStepForCurrentNote(speakHint: Boolean = false): String? {
        postponePlaybackRepeat()
        val noteState = currentNotePartManager.noteStateFlow.value ?: return null
        if (noteState.notePart.partIsAnswer) return null
        val note = noteState.currentNote
        val answerText = NoteTtsText.forAnswer(note).textForProgressiveHint
        val maxSteps = ProgressiveAnswerHint.maxSteps(answerText)
        if (maxSteps <= 0) {
            if (speakHint) {
                TtsSpeaker.speak("no hint available")
            }
            return null
        }
        val current = practiceModeViewModel.hintRevealStateFlow.value
        val nextStep = if (current != null && current.noteId == note.id) {
            (current.step + 1).coerceAtMost(maxSteps)
        } else {
            1
        }
        val newState = PracticeModeViewModel.HintRevealState(noteId = note.id, step = nextStep)
        practiceModeViewModel.hintRevealStateFlow.value = newState
        val prevUsed = practiceModeViewModel.activeNoteHintUsedStepFlow.value
        val maxUsedStep = if (prevUsed != null && prevUsed.noteId == note.id) {
            maxOf(prevUsed.step, nextStep)
        } else {
            nextStep
        }
        practiceModeViewModel.activeNoteHintUsedStepFlow.value =
            PracticeModeViewModel.HintRevealState(noteId = note.id, step = maxUsedStep)
        if (speakHint) {
            val spoken = ProgressiveAnswerHint.spokenHintForStep(answerText, nextStep)
            if (!spoken.isNullOrBlank()) {
                TtsSpeaker.speak(spoken)
            }
        }
        return ProgressiveAnswerHint.hintForStep(answerText, nextStep)
    }

    companion object {
        const val AMBIGUOUS_TAG = "[Ambiguous]"

        fun mergeAmbiguousFeedback(existing: String?): String {
            val trimmed = existing?.trim().orEmpty()
            return when {
                trimmed.isEmpty() -> AMBIGUOUS_TAG
                trimmed.contains(AMBIGUOUS_TAG, ignoreCase = true) -> trimmed
                else -> "$AMBIGUOUS_TAG $trimmed"
            }
        }
    }

    /** Moves this note to the end of the queue.  */
    fun postponeNote(shouldQueue: Boolean) {
        handlePracticeNoteState(noFocusedNoteHandler = {
            // Do nothing.
        }, focusedNoteExistsHandler = { noteState ->
            val currentNote = noteState.currentNote
            val nowMs = System.currentTimeMillis()
            currentNote.postponedAt = nowMs
            DbNoteEditor.instance?.updatePostponedAt(currentNote.id, nowMs)
            if (shouldQueue) {
                // Place at end of queue.
                deckLoadManager.updateNote(currentNote, keepQueueLocation = false)
            } else {
                val editor = DbNoteEditor.instance
                if (editor != null) {
                    currentNote.decreasePriority()
                    editor.updateScheduling(currentNote)
                    deckLoadManager.updateNote(currentNote, keepQueueLocation = true)
                } else {
                    TtsSpeaker.speak("Error decreasing priority")
                }
                checkNotNull(focusedQueueStateModel.deck.value).revisionQueue.hardPostpone(currentNote)
            }
            // Prepare the next note in the queue.
            setupQuestionMode()
        })
    }

    fun practiceNoteNow(note: Note) {
        val decks = deckLoadManager.decks.value
        val deck = decks?.firstOrNull { it.id == note.categoryAkaDeckId }
            ?: focusedQueueStateModel.deck.value
            ?: decks?.firstOrNull()
            ?: return
        deck.revisionQueue.removeNote(note.id)
        deck.revisionQueue.addToFront(note)
        focusedQueueStateModel.deck.value = deck
        CategorySingleton.getInstance().setDeckInfo(deck)
        practiceModeViewModel.practiceStateFlow.value = PracticeMode.Practicing
        currentNotePartManager.changeCurrentNotePart(note, partIsAnswer = false)
        modeFlowProvider.modeModel.value = Mode.Practice
    }

    private fun handlePracticeNoteState(
        noFocusedNoteHandler: () -> Unit = {},
        focusedNoteExistsHandler: (noteState: CurrentNotePartManager.NoteState) -> Unit
    ) {
        val noteState = currentNotePartManager.noteStateFlow.value
        if (noteState == null) {
            noFocusedNoteHandler()
            return
        }

        focusedNoteExistsHandler(noteState)
    }

    /**
     * Proceed with an FSRS-style grade.
     * Grade mapping to Note.java:
     *   1 = Again (failed recall)
     *   2 = Hard (difficult recall)
     *   4 = Good (normal recall)
     *   5 = Easy (effortless recall)
     *
     * On questions: flips to the answer (grade is not applied).
     * On answers: applies hint-aware FSRS capping (light hint caps Good/Easy -> Hard;
     * heavy hint >=50% or full reveal caps -> Again) and moves to the next note.
     */
    fun proceedWithGrade(grade: Int, onResolvedAnnouncement: ((String?) -> Unit)? = null) {
        activity.lifecycleScope.launch {
            val focusedDeck = focusedQueueStateModel.deck.value
            val noteState = currentNotePartManager.noteStateFlow.value
            // Note state is null after a delete.
            if (focusedDeck != null && !focusedDeck.revisionQueue.isEmpty() && noteState != null) {
                handlePracticeNoteState(noFocusedNoteHandler = {
                    setupFirstReviewableDeckInQuestionMode()
                }, focusedNoteExistsHandler = { state ->
                    if (shouldProceed()) return@handlePracticeNoteState
                    if (state.notePart.partIsAnswer) {
                        val usedStep = hintStepUsedForNote(state.currentNote.id)
                        val resolved = ProgressiveAnswerHint.resolveGradeForHint(
                            requestedGrade = grade,
                            answerText = NoteTtsText.forAnswer(state.currentNote).textForProgressiveHint,
                            hintStep = usedStep,
                        )
                        val announcement = when {
                            resolved.wasCapped && resolved.reason == ProgressiveAnswerHint.HintGradeCapReason.CAPPED_AGAIN_HEAVY_HINT ->
                                "again, heavy hint"
                            resolved.wasCapped && resolved.reason == ProgressiveAnswerHint.HintGradeCapReason.CAPPED_HARD_LIGHT_HINT ->
                                "hard, hint used"
                            else -> null
                        }
                        if (onResolvedAnnouncement != null) {
                            onResolvedAnnouncement(announcement)
                        } else if (announcement != null) {
                            TtsSpeaker.speak(announcement)
                        }
                        updateScoreAndMoveToNext(resolved.effectiveGrade, state.currentNote)
                    } else {
                        setupAnswerMode()
                    }
                })
            } else {
                loadTheDefaultDeck(focusedDeck)
            }
        }
    }

    fun proceed() {
        proceedWithGrade(4)
    }

    private fun loadTheDefaultDeck(focusedDeck: DeckInfo?) {
        val nonEmptyDeck = if (focusedDeck == null || focusedDeck.revisionQueue.isEmpty()) {
            val decks = deckLoadManager.decks.value ?: return

            val nonEmptyDeckLocal = decks.firstOrNull { deck ->
                deck.isActive && !deck.revisionQueue.isEmpty()
            }
            if (nonEmptyDeckLocal == null) {
                TtsSpeaker.speak("All decks done.")
                return
            }

            // Only announce a switch to a new deck. Announcing the first deck is overly spammy.
            if (nonEmptyDeckLocal != decks.firstOrNull()) {
                TtsSpeaker.speak("Loading deck " + nonEmptyDeckLocal.name + " items to study " + nonEmptyDeckLocal.revisionQueue.getSize())
            }

            nonEmptyDeckLocal
        } else {
            focusedDeck
        }

        val metrics = practiceModeViewModel.metricsFlow.value
        practiceModeViewModel.metricsFlow.value = metrics.copy(
            remainingInQueue = nonEmptyDeck.revisionQueue.getSize()
        )
        val note = nonEmptyDeck.revisionQueue.peekQueue()
        focusedQueueStateModel.deck.value = nonEmptyDeck
        CategorySingleton.getInstance().setDeckInfo(nonEmptyDeck)
        currentNotePartManager.changeCurrentNotePart(note, partIsAnswer = false)
    }

    private fun shouldProceed(): Boolean {
        if (!practiceModeViewModel.hasPlayedCurrentNotePartOrIgnoredAProceed.value) {
            // Only ignore a single proceed request. To allow the user to override the proceed block
            // or a really long note.
            practiceModeViewModel.hasPlayedCurrentNotePartOrIgnoredAProceed.value = true
            return true
        }
        return false
    }

    private fun setupQuestionMode(
        shouldUpdateQuestion: Boolean = true
    ) {
        handlePracticeNoteState(noFocusedNoteHandler = {
            setupFirstReviewableDeckInQuestionMode()
        }) {
            if (shouldUpdateQuestion) {
                updateStartingInQuestionMode()
            }
            currentNotePartManager.changeToQuestionForCurrent()
        }
    }

    private val lastOrNull: Note?
        get() = if (!lastNoteList.isEmpty()) lastNoteList.last else null

    private fun setupAnswerMode() {
        currentNotePartManager.changeToAnswerForCurrent()
    }

    private fun updateStartingInQuestionMode() {
        val focusedDeck = focusedQueueStateModel.deck.value
        if (focusedDeck == null) {
            TtsSpeaker.error("updateStartingInQuestionMode null focused deck")
            return
        }

        val currentNote = focusedDeck.revisionQueue.peekQueue()
        currentNotePartManager.changeCurrentNotePart(currentNote, partIsAnswer = false)
        if (currentNote != null) {
            val metrics = practiceModeViewModel.metricsFlow.value
            practiceModeViewModel.metricsFlow.value = metrics.copy(
                notesPracticed = metrics.notesPracticed + 1,
                remainingInQueue = focusedDeck.revisionQueue.getSize()
            )
        }
    }

    private fun updateScoreAndMoveToNext(newGrade: Int, currentNote: Note) {
        applyGradeStatic(newGrade, currentNote)

        setupQuestionMode()
    }

    private fun applyGradeStatic(
        newGrade: Int, currentNote: Note
    ) {
        val noteEditor = DbNoteEditor.instance
        if (lastNoteRep != null && lastOrNull != null) {
            val repEditor = DbRepEditor.getInstance()
            repEditor.insert(lastNoteRep)
        }
        // It seems unwise to create a clone, which not just update the current one.
        lastNoteList.addLast(currentNote.clone())
        // Create the rep info before updating the note with the new internal.
        lastNoteRep = AbstractRep(
            currentNote.id,
            currentNote.interval, newGrade, System.currentTimeMillis()
        )
        // Use FSRS for migrated cards, SM-2 fallback for unmigrated ones
        // Calculate intervals
        val newInterval: Int
        var sm2Interval = -1

        if (currentNote.isFsrsMigrated) {
            // Visualize what SM-2 would have done
            try {
                val clone = currentNote.clone()
                sm2Interval = clone.process_answer(newGrade)
            } catch (e: CloneNotSupportedException) {
                e.printStackTrace()
            }
            newInterval = currentNote.processFsrsAnswer(newGrade)
        } else {
            newInterval = currentNote.process_answer(newGrade)
        }

        ToastSingleton.getInstance()
            .msg(
                "Easiness: " + currentNote.easiness + " Interval: " + newInterval +
                        if (sm2Interval != -1) " (SM-2: $sm2Interval)" else ""
            )
        noteEditor!!.updateScheduling(currentNote)
        val deck = checkNotNull(focusedQueueStateModel.deck.value)

        // If you scored too low review it again, at the end.
        // For FSRS: re-queue if in Learning or Relearning state.
        // For SM-2 fallback: re-queue if grade < 2 (acquisition phase).
        val shouldRequeue = if (currentNote.isFsrsMigrated) {
            val fsrsState = com.md.fsrs.FsrsScheduler.CardState.fromInt(currentNote.fsrsState)
            fsrsState == com.md.fsrs.FsrsScheduler.CardState.Learning
                    || fsrsState == com.md.fsrs.FsrsScheduler.CardState.Relearning
        } else {
            currentNote.is_due_for_acquisition_rep
        }

        if (shouldRequeue) {
            // Re-insert ~10 cards ahead for intra-session relearning instead of burying at the
            // tail of a multi-thousand-card backlog.
            deck.revisionQueue.requeueForRelearning(currentNote)
            missCounter++
        } else {
            deck.revisionQueue.removeNote(currentNote.id)
        }
        practiceModeViewModel.hintRevealStateFlow.value = null
        practiceModeViewModel.activeNoteHintUsedStepFlow.value = null
    }

    fun deleteNote() {
        handlePracticeNoteState { noteState ->
            val noteEditor = DbNoteEditor.instance
            val note = noteState.currentNote
            val deck = checkNotNull(focusedQueueStateModel.deck.value)
            noteEditor!!.deleteNote(note)
            deck.revisionQueue.removeNote(note.id)
            currentNotePartManager.onDelete()
            setupQuestionMode()
        }
    }

    private fun setupFirstReviewableDeckInQuestionMode() {
        // focused note being null typically means there's nothing left in the deck.
        // Proceeding should go to the next reviewable deck with note that are wanting ready
        // to review.
        activity.lifecycleScope.launch {
            deckLoadManager.refreshDeckListAndFocusFirstActiveNonemptyQueue()
        }
    }

    private fun undoFromQuestionToAnswerMode() {
        if (lastNoteList.isEmpty()) {
            TtsSpeaker.speak("Nothing to undo")
            return
        }
        val currentNote = lastNoteList.removeLast()
        currentNotePartManager.changeCurrentNotePart(currentNote, partIsAnswer = true)

        val metrics = practiceModeViewModel.metricsFlow.value
        practiceModeViewModel.metricsFlow.value = metrics.copy(
            notesPracticed = metrics.notesPracticed - 1,
            remainingInQueue = focusedQueueStateModel.deck.value?.revisionQueue?.getSize() ?: 0
        )

        val noteEditor = DbNoteEditor.instance
        noteEditor!!.updateScheduling(currentNote)
        deckLoadManager.updateNote(currentNote, keepQueueLocation = false)
        val focusedQueue = focusedQueueStateModel.deck.value?.revisionQueue
        if (focusedQueue != null) {
            // In case the grade was bad take it out of revision queue.
            focusedQueue.removeNote(currentNote.id)
            focusedQueue.addToFront(currentNote)
        } else {
            TtsSpeaker.speak("Focused queue was empty in undo")
        }

        setupAnswerMode()
    }

    private fun undoFromAnswerToQuestion() {
        setupQuestionMode(false)
    }

}