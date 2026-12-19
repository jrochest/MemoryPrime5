package com.md.composeModes

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import com.md.DbNoteEditor
import com.md.SpacedRepeaterActivity
import com.md.modesetters.DeckLoadManager
import com.md.provider.AbstractNote
import com.md.provider.Note
import dagger.Lazy
import dagger.hilt.android.qualifiers.ActivityContext
import dagger.hilt.android.scopes.ActivityScoped
import kotlinx.coroutines.flow.MutableStateFlow
import javax.inject.Inject

@ActivityScoped
class CurrentNotePartManager @Inject constructor(
    private val deckLoadManager: Lazy<DeckLoadManager>,
    @ActivityContext val context: Context,
) {
    val activity: SpacedRepeaterActivity by lazy {
        context as SpacedRepeaterActivity
    }

    data class NoteState(
        val currentNote: Note,
        val notePart: NotePart,
        val version: Long = 0L
    )

    // TODOJ this should be the source of true!
    val noteStateFlow = MutableStateFlow<NoteState?>(null)

    val hasNote = MutableStateFlow(false)
    // Perhaps delete?
    val hasSavable = mutableStateOf(false)
    init {
        transitionToDeckStagingMode()
    }

    fun transitionToDeckStagingMode() {
        changeCurrentNotePart(null, null)
    }

    fun onDelete() {
        noteStateFlow.value?.notePart?.clearRecordings()
        noteStateFlow.value = null
        hasSavable.value = false
    }

    fun clearPending() {
        noteStateFlow.value?.notePart?.clearRecordings()
        hasSavable.value = false
    }

    fun changeToAnswerForCurrent() {
        val noteState = noteStateFlow.value ?: return
        noteStateFlow.value = noteState.copy(notePart = noteState.notePart.copy(partIsAnswer = true))
    }

    fun changeToQuestionForCurrent() {
        val noteState = noteStateFlow.value ?: return
        noteStateFlow.value = noteState.copy(notePart = noteState.notePart.copy(partIsAnswer = false))
    }

    fun changeCurrentNotePart(note: Note?, partIsAnswer: Boolean?) {
        if (note == null || partIsAnswer == null) {
            noteStateFlow.value?.notePart?.clearRecordings()
            noteStateFlow.value = null
            hasSavable.value = false
            return
        }
        // Create a note part that has all the parts already.
        noteStateFlow.value = NoteState(note, NotePart(partIsAnswer, { value: Boolean -> hasSavable.value = value }))
    }

    fun saveNewAudio() {
       val notePart = noteStateFlow.value?.notePart
       val savableRecorder = checkNotNull(checkNotNull(notePart, {"note part null"}).consumeSavableRecorder())
        updateAudioFilename(savableRecorder.generatedAudioFileNameWithExtension)
        notePart.clearRecordings()
     }

    private fun updateAudioFilename(filename: String) {
        val noteState = checkNotNull(noteStateFlow.value)
        val note = checkNotNull(noteState.currentNote)
        val partIsAnswer = checkNotNull(noteState.notePart.partIsAnswer)
        val nowMs = System.currentTimeMillis()
        if (partIsAnswer) {
            note.answer = filename
            note.answerAudioUpdatedAt = nowMs
            note.isUseTtsForAnswer = false
        } else {
            note.question = filename
            note.questionAudioUpdatedAt = nowMs
            note.isUseTtsForQuestion = false
        }
        note.aiSuggestionStatus = AbstractNote.AI_STATUS_NONE
        note.aiReviewedAt = 0L
        deckLoadManager.get().updateNote(note, keepQueueLocation = true)
        DbNoteEditor.instance!!.updateAudioPart(note, partIsAnswer)
    }

    fun refreshCurrentNoteIfMatches(updated: Note) {
        val current = noteStateFlow.value ?: return
        val old = current.currentNote
        if (old.id != updated.id) return
        val changed =
            old.questionTranscript != updated.questionTranscript ||
                old.answerTranscript != updated.answerTranscript ||
                old.aiSuggestionStatus != updated.aiSuggestionStatus ||
                old.aiSuggestedQuestion != updated.aiSuggestedQuestion ||
                old.aiSuggestedAnswer != updated.aiSuggestedAnswer ||
                old.aiDubiousReason != updated.aiDubiousReason ||
                old.isUseTtsForQuestion != updated.isUseTtsForQuestion ||
                old.isUseTtsForAnswer != updated.isUseTtsForAnswer ||
                old.aiReviewedAt != updated.aiReviewedAt ||
                old.postponedAt != updated.postponedAt ||
                old.aiFeedback != updated.aiFeedback ||
                old.aiOriginalSuggestedQuestion != updated.aiOriginalSuggestedQuestion ||
                old.aiOriginalSuggestedAnswer != updated.aiOriginalSuggestedAnswer ||
                old.aiDecidedAt != updated.aiDecidedAt ||
                old.markedForReviewAt != updated.markedForReviewAt ||
                old.aiHint != updated.aiHint ||
                old.aiFeedbackAudio != updated.aiFeedbackAudio ||
                old.aiFeedbackAudioTranscript != updated.aiFeedbackAudioTranscript ||
                old.questionLocale != updated.questionLocale ||
                old.answerLocale != updated.answerLocale
        if (changed) {
            noteStateFlow.value = current.copy(
                currentNote = updated,
                version = current.version + 1L
            )
        }
    }
}