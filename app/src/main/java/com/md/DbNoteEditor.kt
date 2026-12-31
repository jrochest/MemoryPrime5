package com.md

import android.app.Activity
import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.md.provider.AbstractDeck
import com.md.provider.AbstractNote
import com.md.provider.Deck
import com.md.provider.Note
import com.md.provider.Note.DEFAULT_PRIORITY
import com.md.utils.ToastSingleton
import java.util.*

data class TranscriptionStats(
    val totalNotes: Int,
    val totalAudioQuestions: Int,
    val totalAudioAnswers: Int,
    val transcribedQuestions: Int,
    val transcribedAnswers: Int,
    val averageQuestionConfidence: Float,
    val averageAnswerConfidence: Float,
    val failedQuestions: Int = 0,
    val failedAnswers: Int = 0
)

/**
 * A generic activity for editing a note in a database. This can be used either
 * to simply view a note [Intent.ACTION_VIEW], view and edit a note
 * [Intent.ACTION_EDIT], or create a new note [Intent.ACTION_INSERT]
 * .
 */
class DbNoteEditor {
    // TODO: This global out of context note ID should be refactored away eventually.
    private var currentNoteId: String? = null

    /**
     * Using a passed at the time of need activity instead of this one that is provided at
     * activity creation time causes a failure like this.
     * android.content.Context.getContentResolver()' on a null object reference
     */
    private lateinit var contextForDbAccess: Activity

    fun setContext(context: Activity?) {
        this.contextForDbAccess = checkNotNull(context)

        // TODO Do this to init the database.
        getOverdue(0)
    }

    private val listeners = Vector<NoteEditorListener>()
    fun addListener(listener: NoteEditorListener) {
        listeners.add(listener)
    }

    fun update(note: AbstractNote) {
        val values = ContentValues()

        // Bump the modification time to now.
        noteToContentValues(note, values)

        updateValuesForNoteId(note.id, values)
    }

    /**
     * Updates only scheduling, priority, and marked columns so grading/undo/postpone
     * never clobbers transcripts or AI fields written concurrently by background workers.
     */
    fun updateScheduling(note: AbstractNote) {
        val values = ContentValues().apply {
            put(AbstractNote.GRADE, note.grade)
            put(AbstractNote.EASINESS, note.easiness)
            put(AbstractNote.ACQ_REPS, note.acq_reps)
            put(AbstractNote.RET_REPS, note.ret_reps)
            put(AbstractNote.ACQ_REPS_SINCE_LAPSE, note.acq_reps_since_lapse)
            put(AbstractNote.RET_REPS_SINCE_LAPSE, note.ret_reps_since_lapse)
            put(AbstractNote.LAPSES, note.lapses)
            put(AbstractNote.LAST_REP, note.last_rep)
            put(AbstractNote.NEXT_REP, note.next_rep)
            put(AbstractNote.UNSEEN, note.isUnseen)
            put(AbstractNote.MARKED, note.isMarked)
            put(AbstractNote.PRIORITY, note.priority)
            put(AbstractNote.FSRS_STABILITY, note.fsrsStability)
            put(AbstractNote.FSRS_DIFFICULTY, note.fsrsDifficulty)
            put(AbstractNote.FSRS_STATE, note.fsrsState)
        }
        updateValuesForNoteId(note.id, values)
    }

    fun updatePostponedAt(noteId: Int, postponedAtMs: Long) {
        val values = ContentValues().apply {
            put(AbstractNote.POSTPONED_AT, postponedAtMs)
        }
        updateValuesForNoteId(noteId, values)
    }

    fun updateMarkedForReviewAt(noteId: Int, markedAtMs: Long) {
        val values = ContentValues().apply {
            put(AbstractNote.MARKED_FOR_REVIEW_AT, markedAtMs)
        }
        updateValuesForNoteId(noteId, values)
    }

    fun updateMarkWithFeedback(noteId: Int, markedAtMs: Long, feedback: String?) {
        val values = ContentValues().apply {
            put(AbstractNote.MARKED_FOR_REVIEW_AT, markedAtMs)
            put(AbstractNote.AI_FEEDBACK, feedback)
        }
        updateValuesForNoteId(noteId, values)
    }

    fun updateFeedbackAudio(noteId: Int, markedAtMs: Long, feedbackAudioFile: String?) {
        val values = ContentValues().apply {
            put(AbstractNote.MARKED_FOR_REVIEW_AT, markedAtMs)
            put(AbstractNote.AI_FEEDBACK_AUDIO, feedbackAudioFile)
            // Clear any stale transcript from a previously recorded voice feedback memo.
            put(AbstractNote.AI_FEEDBACK_AUDIO_TRANSCRIPT, "")
        }
        updateValuesForNoteId(noteId, values)
    }

    /**
     * Updates only the re-recorded audio part (clearing stale transcript/AI text/locale on that
     * side only) and resets ai_reviewed_at so Gemini/nightly sync re-evaluates it without
     * disturbing the untouched side's TTS or approved AI text.
     */
    fun updateAudioPart(note: AbstractNote, partIsAnswer: Boolean) {
        val values = ContentValues().apply {
            if (partIsAnswer) {
                put(AbstractNote.ANSWER, note.answer)
                put(AbstractNote.ANSWER_AUDIO_UPDATED_AT, note.answerAudioUpdatedAt)
                put(AbstractNote.USE_TTS_FOR_ANSWER, if (note.isUseTtsForAnswer) 1 else 0)
                putNull(AbstractNote.ANSWER_TRANSCRIPT)
                put(AbstractNote.ANSWER_TRANSCRIPT_CONFIDENCE, 0f)
                put(AbstractNote.ANSWER_TRANSCRIPT_ATTEMPTED, 0L)
                put(AbstractNote.ANSWER_TRANSCRIPT_FAIL_COUNT, 0)
                put(AbstractNote.ANSWER_TRANSCRIPT_GENERATED_AT, 0L)
                putNull(AbstractNote.ANSWER_TRANSCRIPT_MODEL)
                putNull(AbstractNote.AI_SUGGESTED_ANSWER)
                put(AbstractNote.ANSWER_LOCALE, "")
                put(AbstractNote.ANSWER_TTS_TEXT, "")
            } else {
                put(AbstractNote.QUESTION, note.question)
                put(AbstractNote.QUESTION_AUDIO_UPDATED_AT, note.questionAudioUpdatedAt)
                put(AbstractNote.USE_TTS_FOR_QUESTION, if (note.isUseTtsForQuestion) 1 else 0)
                putNull(AbstractNote.QUESTION_TRANSCRIPT)
                put(AbstractNote.QUESTION_TRANSCRIPT_CONFIDENCE, 0f)
                put(AbstractNote.QUESTION_TRANSCRIPT_ATTEMPTED, 0L)
                put(AbstractNote.QUESTION_TRANSCRIPT_FAIL_COUNT, 0)
                put(AbstractNote.QUESTION_TRANSCRIPT_GENERATED_AT, 0L)
                putNull(AbstractNote.QUESTION_TRANSCRIPT_MODEL)
                putNull(AbstractNote.AI_SUGGESTED_QUESTION)
                put(AbstractNote.QUESTION_LOCALE, "")
                put(AbstractNote.QUESTION_TTS_TEXT, "")
            }
            put(AbstractNote.AI_SUGGESTION_STATUS, note.aiSuggestionStatus)
            put(AbstractNote.AI_REVIEWED_AT, note.aiReviewedAt)
        }
        updateValuesForNoteId(note.id, values)
    }

    fun updateAiReview(note: AbstractNote) {
        val values = ContentValues().apply {
            put(AbstractNote.AI_IS_DUBIOUS, if (note.isAiIsDubious) 1 else 0)
            put(AbstractNote.AI_DUBIOUS_REASON, note.aiDubiousReason)
            put(AbstractNote.AI_SUGGESTED_QUESTION, note.aiSuggestedQuestion)
            put(AbstractNote.AI_SUGGESTED_ANSWER, note.aiSuggestedAnswer)
            put(AbstractNote.AI_SUGGESTION_STATUS, note.aiSuggestionStatus)
            put(AbstractNote.USE_TTS_FOR_QUESTION, if (note.isUseTtsForQuestion) 1 else 0)
            put(AbstractNote.USE_TTS_FOR_ANSWER, if (note.isUseTtsForAnswer) 1 else 0)
            put(AbstractNote.AI_REVIEWED_AT, note.aiReviewedAt)
            put(AbstractNote.AI_REVIEW_MODEL, note.aiReviewModel)
            // User decision + feedback. The AI's original suggestion columns are deliberately
            // NOT written here so user edits can always be compared against the AI version.
            put(AbstractNote.AI_FEEDBACK, note.aiFeedback)
            put(AbstractNote.AI_DECIDED_AT, note.aiDecidedAt)
            put(AbstractNote.MARKED_FOR_REVIEW_AT, note.markedForReviewAt)
            put(AbstractNote.AI_HINT, note.aiHint)
            put(AbstractNote.AI_FEEDBACK_AUDIO, note.aiFeedbackAudio)
            put(AbstractNote.AI_FEEDBACK_AUDIO_TRANSCRIPT, note.aiFeedbackAudioTranscript)
            put(AbstractNote.QUESTION_LOCALE, note.questionLocale)
            put(AbstractNote.ANSWER_LOCALE, note.answerLocale)
            put(AbstractNote.QUESTION_TTS_TEXT, note.questionTtsText)
            put(AbstractNote.ANSWER_TTS_TEXT, note.answerTtsText)
        }
        updateValuesForNoteId(note.id, values)
    }

    private fun updateValuesForNoteId(noteId: Int, values: ContentValues) {
        try {
            contextForDbAccess.contentResolver.update(
                AbstractNote.CONTENT_URI,
                values,
                "${Note._ID} = ?",
                arrayOf(noteId.toString())
            )
        } catch (e: Exception) {
            val message = e.message
            println(message)
        }
    }

    fun insert(note: AbstractNote): AbstractNote {
        val values = ContentValues()

        // Bump the modification time to now.
        noteToContentValues(note, values)
        try {
            val uri = contextForDbAccess.contentResolver.insert(
                    AbstractNote.CONTENT_URI, values)
            val noteId = uri!!.pathSegments[1]
            note.id = noteId.toInt()
        } catch (e: Exception) {
            val message = e.message
            println(message)
            throw e
        }
        return note
    }

    private fun noteToContentValues(note: AbstractNote, values: ContentValues) {
        values.put(AbstractNote.GRADE, note.grade)
        values.put(AbstractNote.QUESTION, note.question)
        values.put(AbstractNote.ANSWER, note.answer)
        values.put(AbstractNote.QUESTION_TRANSCRIPT, note.questionTranscript)
        values.put(AbstractNote.ANSWER_TRANSCRIPT, note.answerTranscript)
        values.put(AbstractNote.QUESTION_TRANSCRIPT_CONFIDENCE, note.questionTranscriptConfidence)
        values.put(AbstractNote.ANSWER_TRANSCRIPT_CONFIDENCE, note.answerTranscriptConfidence)
        values.put(AbstractNote.QUESTION_TRANSCRIPT_ATTEMPTED, note.questionTranscriptAttempted)
        values.put(AbstractNote.ANSWER_TRANSCRIPT_ATTEMPTED, note.answerTranscriptAttempted)
        values.put(AbstractNote.QUESTION_TRANSCRIPT_FAIL_COUNT, note.questionTranscriptFailCount)
        values.put(AbstractNote.ANSWER_TRANSCRIPT_FAIL_COUNT, note.answerTranscriptFailCount)
        values.put(AbstractNote.QUESTION_TRANSCRIPT_GENERATED_AT, note.questionTranscriptGeneratedAt)
        values.put(AbstractNote.ANSWER_TRANSCRIPT_GENERATED_AT, note.answerTranscriptGeneratedAt)
        values.put(AbstractNote.QUESTION_TRANSCRIPT_MODEL, note.questionTranscriptModel)
        values.put(AbstractNote.ANSWER_TRANSCRIPT_MODEL, note.answerTranscriptModel)
        values.put(AbstractNote.QUESTION_AUDIO_UPDATED_AT, note.questionAudioUpdatedAt)
        values.put(AbstractNote.ANSWER_AUDIO_UPDATED_AT, note.answerAudioUpdatedAt)
        values.put(AbstractNote.AI_IS_DUBIOUS, if (note.isAiIsDubious) 1 else 0)
        values.put(AbstractNote.AI_DUBIOUS_REASON, note.aiDubiousReason)
        values.put(AbstractNote.AI_SUGGESTED_QUESTION, note.aiSuggestedQuestion)
        values.put(AbstractNote.AI_SUGGESTED_ANSWER, note.aiSuggestedAnswer)
        values.put(AbstractNote.AI_SUGGESTION_STATUS, note.aiSuggestionStatus)
        values.put(AbstractNote.USE_TTS_FOR_QUESTION, if (note.isUseTtsForQuestion) 1 else 0)
        values.put(AbstractNote.USE_TTS_FOR_ANSWER, if (note.isUseTtsForAnswer) 1 else 0)
        values.put(AbstractNote.AI_REVIEWED_AT, note.aiReviewedAt)
        values.put(AbstractNote.AI_REVIEW_MODEL, note.aiReviewModel)
        values.put(AbstractNote.POSTPONED_AT, note.postponedAt)
        values.put(AbstractNote.AI_FEEDBACK, note.aiFeedback)
        values.put(AbstractNote.AI_ORIGINAL_SUGGESTED_QUESTION, note.aiOriginalSuggestedQuestion)
        values.put(AbstractNote.AI_ORIGINAL_SUGGESTED_ANSWER, note.aiOriginalSuggestedAnswer)
        values.put(AbstractNote.AI_DECIDED_AT, note.aiDecidedAt)
        values.put(AbstractNote.MARKED_FOR_REVIEW_AT, note.markedForReviewAt)
        values.put(AbstractNote.AI_HINT, note.aiHint)
        values.put(AbstractNote.AI_FEEDBACK_AUDIO, note.aiFeedbackAudio)
        values.put(AbstractNote.AI_FEEDBACK_AUDIO_TRANSCRIPT, note.aiFeedbackAudioTranscript)
        values.put(AbstractNote.QUESTION_LOCALE, note.questionLocale)
        values.put(AbstractNote.ANSWER_LOCALE, note.answerLocale)
        values.put(AbstractNote.QUESTION_TTS_TEXT, note.questionTtsText)
        values.put(AbstractNote.ANSWER_TTS_TEXT, note.answerTtsText)
        values.put(AbstractNote.CATEGORY, note.categoryAkaDeckId)
        values.put(AbstractNote.EASINESS, note.easiness)
        values.put(AbstractNote.ACQ_REPS, note.acq_reps)
        values.put(AbstractNote.RET_REPS, note.ret_reps)
        values.put(AbstractNote.ACQ_REPS_SINCE_LAPSE, note
                .acq_reps_since_lapse)
        values.put(AbstractNote.RET_REPS_SINCE_LAPSE, note
                .ret_reps_since_lapse)
        values.put(AbstractNote.LAPSES, note.lapses)
        values.put(AbstractNote.LAST_REP, note.last_rep)
        values.put(AbstractNote.NEXT_REP, note.next_rep)
        values.put(AbstractNote.UNSEEN, note.isUnseen)
        values.put(AbstractNote.MARKED, note.isMarked)
        values.put(AbstractNote.PRIORITY, note.priority)
        values.put(AbstractNote.FSRS_STABILITY, note.fsrsStability)
        values.put(AbstractNote.FSRS_DIFFICULTY, note.fsrsDifficulty)
        values.put(AbstractNote.FSRS_STATE, note.fsrsState)
    }

    fun queryDeck(): List<Deck> {
        val activateList = ArrayList<Deck>()
        val inactivateList = ArrayList<Deck>()
        val result = rawQuery("SELECT * FROM "
                + NotesProvider.DECKS_TABLE_NAME) ?: return activateList
        val query = result.cursor
        var keyword = ""
        while (query.moveToNext()) {
            keyword += "\n"
            val id = query.getInt(query.getColumnIndex("_id"))
            val name = query.getString(query
                    .getColumnIndex(AbstractDeck.NAME))
            println("name: $name")

            val deck = Deck(id, name)

            if (name.contains("inactive")) {
                inactivateList.add(deck)
            } else {
                activateList.add(deck)
            }
        }
        result.cursor.close()
        result.database.close()
        activateList.addAll(inactivateList)
        return activateList
    }

    class DatabaseResult(val cursor: Cursor, val database: SQLiteDatabase)

    fun rawQuery(queryString: String?): DatabaseResult? {
        var openDatabase: SQLiteDatabase? = null
        var query: Cursor? = null
        try {
            openDatabase = SQLiteDatabase
                    .openDatabase(DbContants.getDatabasePath(), null,
                            SQLiteDatabase.OPEN_READWRITE)
            query = openDatabase.rawQuery(queryString, null)
        } catch (e: Exception) {
            ToastSingleton.getInstance().error(e.message)
            return null
        }

        return DatabaseResult(query, openDatabase)
    }

    fun getOverdue(category: Int): Vector<Note> {

        // TODO make this look for ones that actually need to be reviewed.
        var query: Cursor? = null
        val catSingleton = CategorySingleton.getInstance()

        // If it's not a note that we just failed on.
        var selection = (Note.GRADE + " >= " + 2 // The right category name
                + " AND " + categoryCriteria(category) // Normal overdue
                + " AND ((" + catSingleton.daysSinceStart + " > " + Note.NEXT_REP + ") ")
        // Note this needs an end paren.
        selection += if (catSingleton.lookAheadDays == 0) {
            // End paren
            ")"
        } else {
            val oldNoteDays = 20
            val overDueDate = catSingleton.daysSinceStart + catSingleton.lookAheadDays
            // Over due with look ahead.
            (" OR (" + overDueDate + " > " + Note.NEXT_REP // Is mature.
                    + " AND " + Note.NEXT_REP + " - " + Note.LAST_REP + " > " + oldNoteDays + ")" // End paran
                    + ")")
        }
        try {
            query = contextForDbAccess.contentResolver.query(
                    AbstractNote.CONTENT_URI, null, selection, null,
                    AbstractNote.DEFAULT_SORT_ORDER)
        } catch (e: Exception) {
            val getMsg = e.message
            println(getMsg)
        }
        val notes = Vector<Note>()
        while (query != null && query.moveToNext()) {
            notes.add(queryGetOneNote(query))
        }
        query?.close()
        return notes
    }

    var note: Note? = null
        private set
    var isMarkedMode = false

    private fun loadDataCurrentId(): Note? {
        if (currentNoteId != null) {
            note = loadNote(currentNoteId!!.toInt())
        } else {
            // The listener need to be able to handle null notes.
            note = null
        }
        for (listener in listeners) {
            listener.onNoteUpdate(note)
        }
        return note
    }

    private fun loadNote(currentId: Int): Note? {
        val query: Cursor?
        query = contextForDbAccess.contentResolver.query(AbstractNote.CONTENT_URI,
                null, Note._ID + " = " + currentId, null,
                AbstractNote.DEFAULT_SORT_ORDER)
        if (query!!.moveToNext()) {
            note = queryGetOneNote(query)
        } else {
            note = null
        }
        if (query != null) {
            query.close()
        }
        return note
    }

    fun getNoteById(noteId: Int): Note? {
        var loaded: Note? = null
        try {
            val cursor = contextForDbAccess.contentResolver.query(
                AbstractNote.CONTENT_URI,
                null,
                "${Note._ID} = ?",
                arrayOf(noteId.toString()),
                null
            )
            cursor?.use {
                if (it.moveToNext()) {
                    loaded = queryGetOneNote(it)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return loaded
    }

    private fun queryGetOneNote(query: Cursor?): Note {
        val question = query!!.getString(query.getColumnIndex(Note.QUESTION))
        val answer = query.getString(query.getColumnIndex(Note.ANSWER))
        val category = query.getString(query.getColumnIndex(Note.CATEGORY))
        val loadedNote = Note(question, answer, category.toInt())
        val id = query.getInt(query.getColumnIndex(Note._ID))
        loadedNote.id = id
        val grade = query.getInt(query.getColumnIndex(Note.GRADE))
        loadedNote.grade = grade

        val questionTranscriptIndex = query.getColumnIndex(Note.QUESTION_TRANSCRIPT)
        if (questionTranscriptIndex != -1) {
            loadedNote.questionTranscript = query.getString(questionTranscriptIndex)
        }
        val answerTranscriptIndex = query.getColumnIndex(Note.ANSWER_TRANSCRIPT)
        if (answerTranscriptIndex != -1) {
            loadedNote.answerTranscript = query.getString(answerTranscriptIndex)
        }

        val questionTranscriptConfIndex = query.getColumnIndex(Note.QUESTION_TRANSCRIPT_CONFIDENCE)
        if (questionTranscriptConfIndex != -1) {
            loadedNote.questionTranscriptConfidence = query.getFloat(questionTranscriptConfIndex)
        }
        val answerTranscriptConfIndex = query.getColumnIndex(Note.ANSWER_TRANSCRIPT_CONFIDENCE)
        if (answerTranscriptConfIndex != -1) {
            loadedNote.answerTranscriptConfidence = query.getFloat(answerTranscriptConfIndex)
        }

        val questionTranscriptAttemptedIndex = query.getColumnIndex(Note.QUESTION_TRANSCRIPT_ATTEMPTED)
        if (questionTranscriptAttemptedIndex != -1) {
            loadedNote.questionTranscriptAttempted = query.getLong(questionTranscriptAttemptedIndex)
        }
        val answerTranscriptAttemptedIndex = query.getColumnIndex(Note.ANSWER_TRANSCRIPT_ATTEMPTED)
        if (answerTranscriptAttemptedIndex != -1) {
            loadedNote.answerTranscriptAttempted = query.getLong(answerTranscriptAttemptedIndex)
        }

        val questionTranscriptFailCountIndex = query.getColumnIndex(Note.QUESTION_TRANSCRIPT_FAIL_COUNT)
        if (questionTranscriptFailCountIndex != -1) {
            loadedNote.questionTranscriptFailCount = query.getInt(questionTranscriptFailCountIndex)
        }
        val answerTranscriptFailCountIndex = query.getColumnIndex(Note.ANSWER_TRANSCRIPT_FAIL_COUNT)
        if (answerTranscriptFailCountIndex != -1) {
            loadedNote.answerTranscriptFailCount = query.getInt(answerTranscriptFailCountIndex)
        }

        val questionTranscriptGeneratedAtIndex = query.getColumnIndex(Note.QUESTION_TRANSCRIPT_GENERATED_AT)
        if (questionTranscriptGeneratedAtIndex != -1) {
            loadedNote.questionTranscriptGeneratedAt = query.getLong(questionTranscriptGeneratedAtIndex)
        }
        val answerTranscriptGeneratedAtIndex = query.getColumnIndex(Note.ANSWER_TRANSCRIPT_GENERATED_AT)
        if (answerTranscriptGeneratedAtIndex != -1) {
            loadedNote.answerTranscriptGeneratedAt = query.getLong(answerTranscriptGeneratedAtIndex)
        }
        val questionTranscriptModelIndex = query.getColumnIndex(Note.QUESTION_TRANSCRIPT_MODEL)
        if (questionTranscriptModelIndex != -1) {
            loadedNote.questionTranscriptModel = query.getString(questionTranscriptModelIndex)
        }
        val answerTranscriptModelIndex = query.getColumnIndex(Note.ANSWER_TRANSCRIPT_MODEL)
        if (answerTranscriptModelIndex != -1) {
            loadedNote.answerTranscriptModel = query.getString(answerTranscriptModelIndex)
        }
        val questionAudioUpdatedAtIndex = query.getColumnIndex(Note.QUESTION_AUDIO_UPDATED_AT)
        if (questionAudioUpdatedAtIndex != -1) {
            loadedNote.questionAudioUpdatedAt = query.getLong(questionAudioUpdatedAtIndex)
        }
        val answerAudioUpdatedAtIndex = query.getColumnIndex(Note.ANSWER_AUDIO_UPDATED_AT)
        if (answerAudioUpdatedAtIndex != -1) {
            loadedNote.answerAudioUpdatedAt = query.getLong(answerAudioUpdatedAtIndex)
        }
        val aiIsDubiousIndex = query.getColumnIndex(Note.AI_IS_DUBIOUS)
        if (aiIsDubiousIndex != -1) {
            loadedNote.isAiIsDubious = query.getInt(aiIsDubiousIndex) != 0
        }
        val aiDubiousReasonIndex = query.getColumnIndex(Note.AI_DUBIOUS_REASON)
        if (aiDubiousReasonIndex != -1) {
            loadedNote.aiDubiousReason = query.getString(aiDubiousReasonIndex)
        }
        val aiSuggestedQuestionIndex = query.getColumnIndex(Note.AI_SUGGESTED_QUESTION)
        if (aiSuggestedQuestionIndex != -1) {
            loadedNote.aiSuggestedQuestion = query.getString(aiSuggestedQuestionIndex)
        }
        val aiSuggestedAnswerIndex = query.getColumnIndex(Note.AI_SUGGESTED_ANSWER)
        if (aiSuggestedAnswerIndex != -1) {
            loadedNote.aiSuggestedAnswer = query.getString(aiSuggestedAnswerIndex)
        }
        val aiSuggestionStatusIndex = query.getColumnIndex(Note.AI_SUGGESTION_STATUS)
        if (aiSuggestionStatusIndex != -1) {
            loadedNote.aiSuggestionStatus = query.getInt(aiSuggestionStatusIndex)
        }
        val useTtsForQuestionIndex = query.getColumnIndex(Note.USE_TTS_FOR_QUESTION)
        if (useTtsForQuestionIndex != -1) {
            loadedNote.isUseTtsForQuestion = query.getInt(useTtsForQuestionIndex) != 0
        }
        val useTtsForAnswerIndex = query.getColumnIndex(Note.USE_TTS_FOR_ANSWER)
        if (useTtsForAnswerIndex != -1) {
            loadedNote.isUseTtsForAnswer = query.getInt(useTtsForAnswerIndex) != 0
        }
        val aiReviewedAtIndex = query.getColumnIndex(Note.AI_REVIEWED_AT)
        if (aiReviewedAtIndex != -1) {
            loadedNote.aiReviewedAt = query.getLong(aiReviewedAtIndex)
        }
        val aiReviewModelIndex = query.getColumnIndex(Note.AI_REVIEW_MODEL)
        if (aiReviewModelIndex != -1) {
            loadedNote.aiReviewModel = query.getString(aiReviewModelIndex)
        }
        val postponedAtIndex = query.getColumnIndex(Note.POSTPONED_AT)
        if (postponedAtIndex != -1) {
            loadedNote.postponedAt = query.getLong(postponedAtIndex)
        }
        val aiFeedbackIndex = query.getColumnIndex(Note.AI_FEEDBACK)
        if (aiFeedbackIndex != -1) {
            loadedNote.aiFeedback = query.getString(aiFeedbackIndex)
        }
        val aiOrigQIndex = query.getColumnIndex(Note.AI_ORIGINAL_SUGGESTED_QUESTION)
        if (aiOrigQIndex != -1) {
            loadedNote.aiOriginalSuggestedQuestion = query.getString(aiOrigQIndex)
        }
        val aiOrigAIndex = query.getColumnIndex(Note.AI_ORIGINAL_SUGGESTED_ANSWER)
        if (aiOrigAIndex != -1) {
            loadedNote.aiOriginalSuggestedAnswer = query.getString(aiOrigAIndex)
        }
        val aiDecidedAtIndex = query.getColumnIndex(Note.AI_DECIDED_AT)
        if (aiDecidedAtIndex != -1) {
            loadedNote.aiDecidedAt = query.getLong(aiDecidedAtIndex)
        }
        val markedForReviewAtIndex = query.getColumnIndex(Note.MARKED_FOR_REVIEW_AT)
        if (markedForReviewAtIndex != -1) {
            loadedNote.markedForReviewAt = query.getLong(markedForReviewAtIndex)
        }
        val aiHintIndex = query.getColumnIndex(Note.AI_HINT)
        if (aiHintIndex != -1) {
            loadedNote.aiHint = query.getString(aiHintIndex)
        }
        val aiFeedbackAudioIndex = query.getColumnIndex(Note.AI_FEEDBACK_AUDIO)
        if (aiFeedbackAudioIndex != -1) {
            loadedNote.aiFeedbackAudio = query.getString(aiFeedbackAudioIndex)
        }
        val aiFeedbackAudioTranscriptIndex = query.getColumnIndex(Note.AI_FEEDBACK_AUDIO_TRANSCRIPT)
        if (aiFeedbackAudioTranscriptIndex != -1) {
            loadedNote.aiFeedbackAudioTranscript = query.getString(aiFeedbackAudioTranscriptIndex)
        }
        val questionLocaleIndex = query.getColumnIndex(Note.QUESTION_LOCALE)
        if (questionLocaleIndex != -1) {
            loadedNote.questionLocale = query.getString(questionLocaleIndex)
        }
        val answerLocaleIndex = query.getColumnIndex(Note.ANSWER_LOCALE)
        if (answerLocaleIndex != -1) {
            loadedNote.answerLocale = query.getString(answerLocaleIndex)
        }
        val questionTtsTextIndex = query.getColumnIndex(Note.QUESTION_TTS_TEXT)
        if (questionTtsTextIndex != -1) {
            loadedNote.questionTtsText = query.getString(questionTtsTextIndex)
        }
        val answerTtsTextIndex = query.getColumnIndex(Note.ANSWER_TTS_TEXT)
        if (answerTtsTextIndex != -1) {
            loadedNote.answerTtsText = query.getString(answerTtsTextIndex)
        }

        val unseenString = query
                .getString(query.getColumnIndex(Note.UNSEEN))
        var unseen = false
        if (unseenString == "1") {
            unseen = true
        }
        loadedNote.isUnseen = unseen
        val markedString = query
                .getString(query.getColumnIndex(Note.MARKED))
        var marked = false
        if (markedString != null && markedString == "1") {
            marked = true
        }
        loadedNote.isMarked = marked
        val easiness = query.getFloat(query.getColumnIndex(Note.EASINESS))
        loadedNote.easiness = easiness
        val acq_reps = query.getInt(query.getColumnIndex(Note.ACQ_REPS))
        loadedNote.acq_reps = acq_reps
        val ret_reps = query.getInt(query.getColumnIndex(Note.RET_REPS))
        loadedNote.ret_reps = ret_reps
        val lapses = query.getInt(query.getColumnIndex(Note.LAPSES))
        loadedNote.lapses = lapses
        val acq_reps_since_lapse = query.getInt(query
                .getColumnIndex(Note.ACQ_REPS_SINCE_LAPSE))
        loadedNote.acq_reps_since_lapse = acq_reps_since_lapse
        val ret_reps_since_lapse = query.getInt(query
                .getColumnIndex(Note.RET_REPS_SINCE_LAPSE))
        loadedNote.ret_reps_since_lapse = ret_reps_since_lapse
        val next_rep = query.getInt(query.getColumnIndex(Note.NEXT_REP))
        loadedNote.next_rep = next_rep
        val last_rep = query.getInt(query.getColumnIndex(Note.LAST_REP))
        loadedNote.last_rep = last_rep
        val priorityColumnIndex = query.getColumnIndex(Note.PRIORITY)
        if (priorityColumnIndex == -1) {
            loadedNote.priority = DEFAULT_PRIORITY
        } else {
            loadedNote.priority = query.getInt(priorityColumnIndex)
        }
        val fsrsStabilityIndex = query.getColumnIndex(Note.FSRS_STABILITY)
        if (fsrsStabilityIndex != -1) {
            loadedNote.fsrsStability = query.getFloat(fsrsStabilityIndex)
        }
        val fsrsDifficultyIndex = query.getColumnIndex(Note.FSRS_DIFFICULTY)
        if (fsrsDifficultyIndex != -1) {
            loadedNote.fsrsDifficulty = query.getFloat(fsrsDifficultyIndex)
        }
        val fsrsStateIndex = query.getColumnIndex(Note.FSRS_STATE)
        if (fsrsStateIndex != -1) {
            loadedNote.fsrsState = query.getInt(fsrsStateIndex)
        }
        return loadedNote
    }

    val last: Note?
        get() = getLast(0)

    fun getLast(howFarToGo: Int): Note? {
        var returnVal: Note? = null
        if (currentNoteId == null) {
            return null
        }
        var queryString = ("SELECT MAX(" + Note._ID + ") FROM "
                + NotesProvider.NOTES_TABLE_NAME + " WHERE " + Note._ID + " < "
                + (currentNoteId!!.toInt() - howFarToGo) + " AND "
                + categoryCriteria())
        if (isMarkedMode) {
            queryString += " AND " + Note.MARKED + " = 1"
        }
        val query = rawQuery(queryString) ?: return null
        val cursory = query.cursor
        // If we found nothing just go to the max.
        if (!cursory.moveToFirst() || cursory.getInt(0) == 0) {
            queryString = ("SELECT MIN(" + Note._ID + ") FROM "
                    + NotesProvider.NOTES_TABLE_NAME + " WHERE "
                    + categoryCriteria())
            if (isMarkedMode) {
                queryString += " AND " + Note.MARKED + " = 1"
            }
            val query2 = rawQuery(queryString) ?: return null
            val cursor2 = query2.cursor
            if (cursor2.moveToFirst()) {
                if (cursor2.getInt(0) != 0) {
                    currentNoteId = "" + cursor2.getInt(0)
                    returnVal = loadDataCurrentId()
                }
            }
            cursor2.close()
            query2.database.close()
        }

        cursory.close()
        query.database.close()

        return returnVal
    }

    private fun categoryCriteria(category: Int = CategorySingleton.getInstance()
            .currentDeck): String {
        return " " + Note.CATEGORY + " = '" + category + "' "
    }

    fun deleteNote(note: Note) {
        contextForDbAccess.contentResolver.delete(AbstractNote.CONTENT_URI,
                Note._ID + " = " + note.id, null)

        if (!AudioRecorder.deleteFile(note.answer)) {
            Log.e(this.javaClass.toString(), "Couldn't answer question "
                    + note.answer)
        }
        if (!AudioRecorder.deleteFile(note.question)) {
            Log.e(this.javaClass.toString(), "Couldn't delete question "
                    + note.question)
        }
        if (note.hasAiFeedbackAudio() && !AudioRecorder.deleteFile(note.aiFeedbackAudio)) {
            Log.e(this.javaClass.toString(), "Couldn't delete feedback audio "
                    + note.aiFeedbackAudio)
        }
    }

    fun getAquisitionReps(category: Int): Vector<Note> {

        // TODO make this look for ones that actually need to be reviewed.
        val query: Cursor?
        val selection = (Note.GRADE + " < " + 2 + " AND "
                + categoryCriteria(category))
        query = contextForDbAccess.contentResolver.query(AbstractNote.CONTENT_URI,
                null, selection, null, AbstractNote.DEFAULT_SORT_ORDER)
        val notes = Vector<Note>()
        while (query != null && query.moveToNext()) {
            notes.add(queryGetOneNote(query))
        }
        query?.close()
        return notes
    }

    fun setNullNote() {
        currentNoteId = null
        loadDataCurrentId()
    }

    fun getTranscriptionStats(): TranscriptionStats {
        var totalNotes = 0
        var totalAudioQuestions = 0
        var totalAudioAnswers = 0
        var transcribedQuestions = 0
        var transcribedAnswers = 0
        var qConfSum = 0f
        var qConfCount = 0
        var aConfSum = 0f
        var aConfCount = 0
        var failedQuestions = 0
        var failedAnswers = 0

        val queryString = "SELECT ${Note.QUESTION}, ${Note.ANSWER}, ${Note.QUESTION_TRANSCRIPT}, ${Note.ANSWER_TRANSCRIPT}, ${Note.QUESTION_TRANSCRIPT_CONFIDENCE}, ${Note.ANSWER_TRANSCRIPT_CONFIDENCE}, ${Note.QUESTION_TRANSCRIPT_FAIL_COUNT}, ${Note.ANSWER_TRANSCRIPT_FAIL_COUNT} FROM ${NotesProvider.NOTES_TABLE_NAME}"
        val result = rawQuery(queryString) ?: return TranscriptionStats(0, 0, 0, 0, 0, 0f, 0f)
        val query = result.cursor

        val qIdx = query.getColumnIndex(Note.QUESTION)
        val aIdx = query.getColumnIndex(Note.ANSWER)
        val qtIdx = query.getColumnIndex(Note.QUESTION_TRANSCRIPT)
        val atIdx = query.getColumnIndex(Note.ANSWER_TRANSCRIPT)
        val qtcIdx = query.getColumnIndex(Note.QUESTION_TRANSCRIPT_CONFIDENCE)
        val atcIdx = query.getColumnIndex(Note.ANSWER_TRANSCRIPT_CONFIDENCE)
        val qfcIdx = query.getColumnIndex(Note.QUESTION_TRANSCRIPT_FAIL_COUNT)
        val afcIdx = query.getColumnIndex(Note.ANSWER_TRANSCRIPT_FAIL_COUNT)

        while (query.moveToNext()) {
            totalNotes++
            val q = if (qIdx != -1) query.getString(qIdx) else null
            val a = if (aIdx != -1) query.getString(aIdx) else null
            
            val hasQAudio = !q.isNullOrBlank()
            val hasAAudio = !a.isNullOrBlank()

            if (hasQAudio) totalAudioQuestions++
            if (hasAAudio) totalAudioAnswers++

            val qTrans = if (qtIdx != -1) query.getString(qtIdx) else null
            val aTrans = if (atIdx != -1) query.getString(atIdx) else null

            if (hasQAudio && !qTrans.isNullOrBlank()) transcribedQuestions++
            if (hasAAudio && !aTrans.isNullOrBlank()) transcribedAnswers++

            if (qfcIdx != -1 && hasQAudio) {
                val qfc = query.getInt(qfcIdx)
                if (qfc >= 3) failedQuestions++
            }
            if (afcIdx != -1 && hasAAudio) {
                val afc = query.getInt(afcIdx)
                if (afc >= 3) failedAnswers++
            }

            if (qtcIdx != -1) {
                val qConf = query.getFloat(qtcIdx)
                if (qConf > 0f) {
                    qConfSum += qConf
                    qConfCount++
                }
            }

            if (atcIdx != -1) {
                val aConf = query.getFloat(atcIdx)
                if (aConf > 0f) {
                    aConfSum += aConf
                    aConfCount++
                }
            }
        }

        query.close()
        result.database.close()

        val avgQConf = if (qConfCount > 0) qConfSum / qConfCount else 0f
        val avgAConf = if (aConfCount > 0) aConfSum / aConfCount else 0f

        return TranscriptionStats(
            totalNotes = totalNotes,
            totalAudioQuestions = totalAudioQuestions,
            totalAudioAnswers = totalAudioAnswers,
            transcribedQuestions = transcribedQuestions,
            transcribedAnswers = transcribedAnswers,
            averageQuestionConfidence = avgQConf,
            averageAnswerConfidence = avgAConf,
            failedQuestions = failedQuestions,
            failedAnswers = failedAnswers
        )
    }

    fun insertDeck(deck: Deck?) {
        val values = ContentValues()

        // Bump the modification time to now.
        DeckDb.deckToContentValues(deck, values)
        try {
            SQLiteDatabase.openDatabase(
                    DbContants.getDatabasePath(), null,
                    SQLiteDatabase.OPEN_READWRITE).use { checkDB -> checkDB.insertOrThrow(NotesProvider.DECKS_TABLE_NAME, null, values) }
        } catch (e: Exception) {
            ToastSingleton.getInstance().error(e.message)
        }
    }

    fun deleteDeck(deck: Deck) {
        try {
            SQLiteDatabase.openDatabase(
                    DbContants.getDatabasePath(), null,
                    SQLiteDatabase.OPEN_READWRITE).use { checkDB ->
                val cause = Deck._ID + " = " + deck.id
                checkDB.delete(NotesProvider.DECKS_TABLE_NAME, cause, null)
            }
        } catch (e: Exception) {
            println(e.message)
            ToastSingleton.getInstance().error(e.message)
        }
    }

    fun updateDeck(deck: Deck) {
        val values = ContentValues()

        // Bump the modification time to now.
        DeckDb.deckToContentValues(deck, values)
        try {
            SQLiteDatabase.openDatabase(
                    DbContants.getDatabasePath(), null,
                    SQLiteDatabase.OPEN_READWRITE).use { checkDB ->
                val cause = Deck._ID + " = " + deck.id
                checkDB.update(NotesProvider.DECKS_TABLE_NAME, values, cause, null)
            }
        } catch (e: Exception) {
            println(e.message)
            ToastSingleton.getInstance().error(e.message)
        }
    }

    fun getDeckCount(id: Int): Int {
        var deckCount = 0
        val COUNT_COLUMN = "MyCount"
        val queryString = ("SELECT COUNT(" + Note._ID + ") AS "
                + COUNT_COLUMN + " FROM " + NotesProvider.NOTES_TABLE_NAME
                + " WHERE " + Note.CATEGORY + " = '" + id + "'")

        val result = rawQuery(queryString) ?: return 0
        val query = result.cursor

        // If we found nothing just go to the max.
        if (query.moveToFirst()) {
            deckCount = query.getInt(query.getColumnIndex(COUNT_COLUMN))
        }

        query.close()
        result.database.close()
        return deckCount
    }

    fun getPendingAiReviewCount(): Int = getAiNoteCountByStatus(AbstractNote.AI_STATUS_PENDING)

    fun getMarkedForReviewCount(): Int {
        return try {
            val cursor = contextForDbAccess.contentResolver.query(
                AbstractNote.CONTENT_URI,
                arrayOf(Note._ID),
                "${AbstractNote.MARKED_FOR_REVIEW_AT} > 0",
                null,
                null
            )
            val count = cursor?.count ?: 0
            cursor?.close()
            count
        } catch (e: Exception) {
            e.printStackTrace()
            0
        }
    }

    fun getMarkedForReviewNotes(limit: Int = 200): List<Note> {
        val notes = ArrayList<Note>()
        try {
            val cursor = contextForDbAccess.contentResolver.query(
                AbstractNote.CONTENT_URI,
                null,
                "${AbstractNote.MARKED_FOR_REVIEW_AT} > 0",
                null,
                "${AbstractNote.MARKED_FOR_REVIEW_AT} DESC, ${Note._ID} DESC LIMIT $limit"
            )
            while (cursor != null && cursor.moveToNext()) {
                notes.add(queryGetOneNote(cursor))
            }
            cursor?.close()
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return notes
    }

    /**
     * Converts any legacy PENDING suggestions to APPROVED + TTS in one batch.
     * Leaves ai_decided_at untouched (0) so future Antigravity passes can still refine if marked.
     */
    fun approveAllPendingWithTts(): Int {
        val pending = getAiNotesByStatus(AbstractNote.AI_STATUS_PENDING, 2000)
        var count = 0
        for (note in pending) {
            val hasQ = !note.aiSuggestedQuestion.isNullOrBlank()
            val hasA = !note.aiSuggestedAnswer.isNullOrBlank()
            val values = ContentValues().apply {
                put(AbstractNote.AI_SUGGESTION_STATUS, AbstractNote.AI_STATUS_APPROVED)
                put(AbstractNote.USE_TTS_FOR_QUESTION, if (hasQ) 1 else 0)
                put(AbstractNote.USE_TTS_FOR_ANSWER, if (hasA) 1 else 0)
            }
            updateValuesForNoteId(note.id, values)
            count++
        }
        return count
    }

    fun getAiNoteCountByStatus(status: Int): Int {
        return try {
            val cursor = contextForDbAccess.contentResolver.query(
                AbstractNote.CONTENT_URI,
                arrayOf(Note._ID),
                "${AbstractNote.AI_SUGGESTION_STATUS} = ?",
                arrayOf(status.toString()),
                null
            )
            val count = cursor?.count ?: 0
            cursor?.close()
            count
        } catch (e: Exception) {
            e.printStackTrace()
            0
        }
    }

    fun getPendingAiReviewNotes(limit: Int = 50): List<Note> =
        getAiNotesByStatus(AbstractNote.AI_STATUS_PENDING, limit)

    fun getAiNotesByStatus(status: Int, limit: Int = 200): List<Note> {
        val notes = ArrayList<Note>()
        try {
            val cursor = contextForDbAccess.contentResolver.query(
                AbstractNote.CONTENT_URI,
                null,
                "${AbstractNote.AI_SUGGESTION_STATUS} = ?",
                arrayOf(status.toString()),
                "${AbstractNote.AI_REVIEWED_AT} DESC, ${Note._ID} DESC LIMIT $limit"
            )
            while (cursor != null && cursor.moveToNext()) {
                notes.add(queryGetOneNote(cursor))
            }
            cursor?.close()
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return notes
    }

    fun getRecentlyPostponedNotes(withinDays: Int = 14, limit: Int = 200): List<Note> {
        val notes = ArrayList<Note>()
        val cutoffMs = System.currentTimeMillis() - withinDays * 86_400_000L
        try {
            val cursor = contextForDbAccess.contentResolver.query(
                AbstractNote.CONTENT_URI,
                null,
                "${AbstractNote.POSTPONED_AT} >= ?",
                arrayOf(cutoffMs.toString()),
                "${AbstractNote.POSTPONED_AT} DESC LIMIT $limit"
            )
            while (cursor != null && cursor.moveToNext()) {
                notes.add(queryGetOneNote(cursor))
            }
            cursor?.close()
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return notes
    }

    fun clearPostponedAt(noteId: Int) {
        updatePostponedAt(noteId, 0L)
    }

    fun getDeckIdToNameMap(): Map<Int, String> = queryDeck().associate { it.id to (it.name ?: "Deck #${it.id}") }

    fun getNotesByIds(ids: Collection<Int>): Map<Int, Note> {
        if (ids.isEmpty()) return emptyMap()
        val result = HashMap<Int, Note>(ids.size)
        val idList = ids.toList()
        for (chunk in idList.chunked(400)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = chunk.map { it.toString() }.toTypedArray()
            try {
                val cursor = contextForDbAccess.contentResolver.query(
                    AbstractNote.CONTENT_URI,
                    null,
                    "${Note._ID} IN ($placeholders)",
                    args,
                    null
                )
                cursor?.use { c ->
                    while (c.moveToNext()) {
                        val n = queryGetOneNote(c)
                        result[n.id] = n
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return result
    }

    companion object {
        // TODO make the DbNoteEditor not use a TextView to update BrowseMode
        // Make it a callback!!!
		@JvmStatic
		var instance: DbNoteEditor? = null
            get() {
                if (field == null) {
                    field = DbNoteEditor()
                }
                return field
            }
            private set
    }
}