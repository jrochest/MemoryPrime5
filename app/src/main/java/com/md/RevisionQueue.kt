package com.md

import android.content.Context
import android.util.Log
import com.md.fsrs.QueueOrderOptimizer
import com.md.modesetters.DeckInfo
import com.md.provider.Note
import dagger.hilt.android.qualifiers.ActivityContext
import dagger.hilt.android.scopes.ActivityScoped
import kotlinx.coroutines.flow.MutableStateFlow
import javax.inject.Inject


class RevisionQueue
@Inject constructor(
    @ActivityContext val context: Context,
    private val audioPlayer: AudioPlayer,
) {
    companion object {
        /**
         * Number of cards ahead to re-insert a failed (Learning/Relearning) card so it
         * is re-tested within the same session (~2–5 min) instead of buried at the tail
         * of a multi-thousand-card backlog.
         */
        const val RELEARN_INSERT_OFFSET = 10

        fun insertForRelearning(
            queue: MutableList<Note>,
            note: Note,
            offset: Int = RELEARN_INSERT_OFFSET,
        ) {
            queue.removeIf { it.id == note.id }
            val targetIdx = if (queue.isEmpty()) 0 else minOf(maxOf(1, offset), queue.size)
            queue.add(targetIdx, note)
        }
    }

    private var notesToReview = mutableListOf<Note>()
    fun populate(noteEditor: DbNoteEditor, category: Int) {
        notesToReview.clear()
        val seenIds = HashSet<Int>()
        for (note in noteEditor.getOverdue(category)) {
            if (note.is_overdue && seenIds.add(note.id)) {
                notesToReview.add(note)
            } else if (!note.is_overdue) {
                Log.wtf(this.javaClass.toString(),
                        "The overdue function is screwed up")
            }
        }

        for (note in noteEditor.getAquisitionReps(category)) {
            if (note.is_due_for_acquisition_rep && seenIds.add(note.id)) {
                notesToReview.add(note)
            } else if (!note.is_due_for_acquisition_rep) {
                Log.wtf(this.javaClass.toString(),
                        "The overdue function is screwed up")
            }
        }

        // Order by FSRS-6 Descending Retrievability + Hard-Repel spoiler dispersion
        // + Soft Mini-Clustering within each retrievability band.
        val daysSinceStart = CategorySingleton.getInstance().daysSinceStart
        notesToReview = QueueOrderOptimizer.orderQueue(notesToReview, daysSinceStart)
    }

    fun add(newVal: Note) {
        notesToReview.add(newVal)
    }

    fun addToFront(newVal: Note) {
        notesToReview.add(0, newVal)
    }

    fun peekQueue(): Note? {
        return notesToReview.firstOrNull()
    }

    fun popQueue(): Note? {
        return notesToReview.removeFirstOrNull()
     }

    fun getSize(): Int = notesToReview.size

    fun isEmpty(): Boolean = notesToReview.isEmpty()

    fun updateNote(currentNote: Note, keepQueueLocation: Boolean) {
        if (keepQueueLocation) {
            val originalIndex = notesToReview.indexOfFirst { it.id == currentNote.id }
            if (originalIndex < 0) return
            notesToReview.removeAt(originalIndex)
            notesToReview.add(originalIndex, currentNote)
        } else {
            notesToReview.removeIf { it.id == currentNote.id }
            notesToReview.add(currentNote)
        }
    }

    /**
     * Re-inserts a lapsed/relearning card a short distance ahead in the active queue so it
     * gets an intra-session consolidation review rather than disappearing behind a backlog.
     */
    fun requeueForRelearning(currentNote: Note, offset: Int = RELEARN_INSERT_OFFSET) {
        insertForRelearning(notesToReview, currentNote, offset)
    }

    fun removeNote(id: Int) {
        notesToReview.removeIf { it.id == id }
    }

    fun hardPostpone(note: Note) {
        removeNote(note.id)

    }

    fun getAllNoteIds(): List<Int> = notesToReview.map { it.id }

    fun refreshAiFieldsFrom(freshById: Map<Int, Note>) {
        for (note in notesToReview) {
            val fresh = freshById[note.id] ?: continue
            note.questionTranscript = fresh.questionTranscript
            note.answerTranscript = fresh.answerTranscript
            note.questionTranscriptConfidence = fresh.questionTranscriptConfidence
            note.answerTranscriptConfidence = fresh.answerTranscriptConfidence
            note.questionTranscriptGeneratedAt = fresh.questionTranscriptGeneratedAt
            note.answerTranscriptGeneratedAt = fresh.answerTranscriptGeneratedAt
            note.questionTranscriptModel = fresh.questionTranscriptModel
            note.answerTranscriptModel = fresh.answerTranscriptModel
            note.isAiIsDubious = fresh.isAiIsDubious
            note.aiDubiousReason = fresh.aiDubiousReason
            note.aiSuggestedQuestion = fresh.aiSuggestedQuestion
            note.aiSuggestedAnswer = fresh.aiSuggestedAnswer
            note.aiSuggestionStatus = fresh.aiSuggestionStatus
            note.isUseTtsForQuestion = fresh.isUseTtsForQuestion
            note.isUseTtsForAnswer = fresh.isUseTtsForAnswer
            note.aiReviewedAt = fresh.aiReviewedAt
            note.aiReviewModel = fresh.aiReviewModel
            note.postponedAt = fresh.postponedAt
            note.aiFeedback = fresh.aiFeedback
            note.aiOriginalSuggestedQuestion = fresh.aiOriginalSuggestedQuestion
            note.aiOriginalSuggestedAnswer = fresh.aiOriginalSuggestedAnswer
            note.aiDecidedAt = fresh.aiDecidedAt
            note.markedForReviewAt = fresh.markedForReviewAt
            note.aiHint = fresh.aiHint
            note.aiFeedbackAudio = fresh.aiFeedbackAudio
            note.aiFeedbackAudioTranscript = fresh.aiFeedbackAudioTranscript
            note.questionLocale = fresh.questionLocale
            note.answerLocale = fresh.answerLocale
            note.questionTtsText = fresh.questionTtsText
            note.answerTtsText = fresh.answerTtsText
        }
    }


    suspend fun preload() {
        val preloadAble = notesToReview.getOrNull(1) ?: return
        try {
            if (!preloadAble.isUseTtsForQuestion && !preloadAble.question.isNullOrBlank()) {
                audioPlayer.preload(preloadAble.question)
            }
            if (!preloadAble.isUseTtsForAnswer && !preloadAble.answer.isNullOrBlank()) {
                audioPlayer.preload(preloadAble.answer)
            }
        } catch (e: Exception) {
            // Preloading is best-effort; a corrupt file is reported when it is played.
            e.printStackTrace()
        }
    }
}

@ActivityScoped
class FocusedQueueStateModel
    @Inject constructor() {

    val deck: MutableStateFlow<DeckInfo?> = MutableStateFlow(null)
}