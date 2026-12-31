package com.md.receivers

import android.content.BroadcastReceiver
import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import android.widget.Toast
import com.md.DbContants
import com.md.NotesProvider
import com.md.modesetters.NoteLocale
import com.md.modesetters.NoteTtsText
import com.md.provider.AbstractDeck
import com.md.provider.AbstractNote
import com.md.provider.Deck
import com.md.provider.Note
import com.md.workers.AiSuggestionEvents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File

class TranscriptImportReceiver : BroadcastReceiver() {
    companion object {
        const val TAG = "TranscriptImport"

        /**
         * Guards deck moves so a retirement batch never moves cards out of an unintended
         * (e.g. personal/inactive) deck or writes redundant updates.
         */
        @JvmStatic
        fun shouldApplyDeckMove(
            currentCategory: Int?,
            targetDeckId: Int,
            onlyFromCategory: Int?
        ): Boolean {
            if (targetDeckId <= 0) return false
            if (currentCategory == targetDeckId) return false
            if (onlyFromCategory != null && onlyFromCategory > 0 && currentCategory != onlyFromCategory) {
                return false
            }
            return true
        }
    }

    private data class ExistingNoteState(
        val aiSuggestionStatus: Int,
        val aiReviewedAt: Long,
        val aiDecidedAt: Long,
        val markedForReviewAt: Long,
        val questionTranscriptModel: String?,
        val answerTranscriptModel: String?,
        val category: Int?
    )

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.md.IMPORT_TRANSCRIPTS") return

        val filePath = intent.getStringExtra("filePath")
        if (filePath.isNullOrEmpty()) {
            Log.e(TAG, "No filePath provided in intent")
            return
        }

        val file = File(filePath)
        if (!file.exists()) {
            Log.e(TAG, "File does not exist: $filePath")
            return
        }

        Log.i(TAG, "Importing transcripts from $filePath in background...")
        val pendingResult = goAsync()
        val appContext = context.applicationContext

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val jsonString = file.readText()
                val array = JSONArray(jsonString)
                val allIds = ArrayList<Int>(array.length())
                val sourceNoteIds = ArrayList<Int>()
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    if (obj.optBoolean("createNew", false)) {
                        val srcId = obj.optInt("sourceNoteId", 0)
                        if (srcId > 0) sourceNoteIds.add(srcId)
                    } else if (obj.has("id")) {
                        allIds.add(obj.getInt("id"))
                    }
                }

                val existingMap = queryExistingNotes(appContext, allIds)
                val sourceCategoryMap = queryNoteCategories(appContext, sourceNoteIds)
                val deckIdByNameCache = HashMap<String, Int>()
                var updatedCount = 0
                var movedCount = 0
                var lastMovedDeckName = ""
                var newlyPendingCount = 0
                var newlyAppliedCount = 0
                val insertedIds = ArrayList<Int>()
                var skippedDuplicateCreates = 0
                val nowMs = System.currentTimeMillis()

                val operations = ArrayList<ContentProviderOperation>()
                val authority = AbstractNote.CONTENT_URI.authority ?: "com.jrochest.mp.debug"

                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    if (obj.optBoolean("createNew", false)) {
                        val qText = obj.optString("aiSuggestedQuestion", "")
                            .ifBlank { obj.optString("questionTranscript", "") }
                            .ifBlank { obj.optString("question", "") }
                            .trim()
                        val aText = obj.optString("aiSuggestedAnswer", "")
                            .ifBlank { obj.optString("answerTranscript", "") }
                            .ifBlank { obj.optString("answer", "") }
                            .trim()
                        if (qText.isBlank() || aText.isBlank()) {
                            Log.w(TAG, "Skipping createNew entry #$i: missing question or answer text")
                            continue
                        }
                        val srcId = obj.optInt("sourceNoteId", 0)
                        val category = when {
                            obj.has("category") && obj.optInt("category", -1) > 0 -> obj.optInt("category")
                            srcId > 0 && sourceCategoryMap.containsKey(srcId) -> sourceCategoryMap[srcId]!!
                            else -> 1
                        }
                        if (hasExistingDuplicateSplit(appContext, category, qText, aText)) {
                            skippedDuplicateCreates++
                            continue
                        }
                        val incomingModel = obj.optString("aiReviewModel", "")
                            .ifBlank { "antigravity-gemini-4-neon" }
                        val incomingReviewedAt = obj.optLong("aiReviewedAt", nowMs).let {
                            if (it > 0L) it else nowMs
                        }
                        val reason = obj.optString("aiDubiousReason", "")
                            .ifBlank { obj.optString("reason", "") }
                            .trim()
                        val incomingHint = obj.optString("aiHint", "")
                            .ifBlank { obj.optString("hint", "") }
                            .trim()
                        val incomingQuestionLocale = NoteLocale.normalize(
                            if (obj.isNull("questionLocale")) "" else obj.optString("questionLocale", "")
                        )
                        val incomingAnswerLocale = NoteLocale.normalize(
                            if (obj.isNull("answerLocale")) "" else obj.optString("answerLocale", "")
                        )
                        val incomingQuestionTtsText = NoteTtsText.normalizeOverride(
                            qText,
                            if (obj.isNull("questionTtsText")) "" else obj.optString("questionTtsText", "")
                        )
                        val incomingAnswerTtsText = NoteTtsText.normalizeOverride(
                            aText,
                            if (obj.isNull("answerTtsText")) "" else obj.optString("answerTtsText", "")
                        )
                        val insertValues = ContentValues().apply {
                            put(AbstractNote.CATEGORY, category)
                            put(AbstractNote.QUESTION, "")
                            put(AbstractNote.ANSWER, "")
                            put(AbstractNote.GRADE, 0)
                            put(AbstractNote.EASINESS, 2.5f)
                            put(AbstractNote.ACQ_REPS, 0)
                            put(AbstractNote.RET_REPS, 0)
                            put(AbstractNote.LAPSES, 0)
                            put(AbstractNote.ACQ_REPS_SINCE_LAPSE, 0)
                            put(AbstractNote.RET_REPS_SINCE_LAPSE, 0)
                            put(AbstractNote.LAST_REP, 0)
                            put(AbstractNote.NEXT_REP, 0)
                            put(AbstractNote.UNSEEN, 1)
                            put(AbstractNote.MARKED, 0)
                            put(AbstractNote.PRIORITY, Note.DEFAULT_PRIORITY)
                            put(AbstractNote.FSRS_STABILITY, -1f)
                            put(AbstractNote.FSRS_DIFFICULTY, -1f)
                            put(AbstractNote.FSRS_STATE, 0)
                            put(AbstractNote.QUESTION_TRANSCRIPT, qText)
                            put(AbstractNote.ANSWER_TRANSCRIPT, aText)
                            put(AbstractNote.QUESTION_TRANSCRIPT_CONFIDENCE, 1.0f)
                            put(AbstractNote.ANSWER_TRANSCRIPT_CONFIDENCE, 1.0f)
                            put(AbstractNote.QUESTION_TRANSCRIPT_MODEL, incomingModel)
                            put(AbstractNote.ANSWER_TRANSCRIPT_MODEL, incomingModel)
                            put(AbstractNote.QUESTION_TRANSCRIPT_GENERATED_AT, nowMs)
                            put(AbstractNote.ANSWER_TRANSCRIPT_GENERATED_AT, nowMs)
                            put(AbstractNote.AI_IS_DUBIOUS, 0)
                            put(AbstractNote.AI_DUBIOUS_REASON, reason)
                            put(AbstractNote.AI_SUGGESTED_QUESTION, qText)
                            put(AbstractNote.AI_SUGGESTED_ANSWER, aText)
                            put(AbstractNote.AI_ORIGINAL_SUGGESTED_QUESTION, qText)
                            put(AbstractNote.AI_ORIGINAL_SUGGESTED_ANSWER, aText)
                            put(AbstractNote.AI_SUGGESTION_STATUS, AbstractNote.AI_STATUS_APPROVED)
                            put(AbstractNote.USE_TTS_FOR_QUESTION, 1)
                            put(AbstractNote.USE_TTS_FOR_ANSWER, 1)
                            put(AbstractNote.AI_REVIEWED_AT, incomingReviewedAt)
                            put(AbstractNote.AI_REVIEW_MODEL, incomingModel)
                            put(AbstractNote.MARKED_FOR_REVIEW_AT, 0L)
                            if (incomingHint.isNotEmpty()) {
                                put(AbstractNote.AI_HINT, incomingHint)
                            }
                            if (incomingQuestionLocale.isNotEmpty()) {
                                put(AbstractNote.QUESTION_LOCALE, incomingQuestionLocale)
                            }
                            if (incomingAnswerLocale.isNotEmpty()) {
                                put(AbstractNote.ANSWER_LOCALE, incomingAnswerLocale)
                            }
                            if (incomingQuestionTtsText.isNotEmpty()) {
                                put(AbstractNote.QUESTION_TTS_TEXT, incomingQuestionTtsText)
                            }
                            if (incomingAnswerTtsText.isNotEmpty()) {
                                put(AbstractNote.ANSWER_TTS_TEXT, incomingAnswerTtsText)
                            }
                        }
                        val uri = appContext.contentResolver.insert(AbstractNote.CONTENT_URI, insertValues)
                        val newId = uri?.lastPathSegment?.toIntOrNull()
                        if (newId != null) {
                            insertedIds.add(newId)
                        }
                        continue
                    }

                    if (!obj.has("id")) continue
                    val id = obj.getInt("id")
                    val existing = existingMap[id]
                    val values = ContentValues()

                    if (obj.has("questionTranscript")) {
                        val incomingQModel = obj.optString("questionTranscriptModel", "")
                        val existingQModel = existing?.questionTranscriptModel.orEmpty()
                        val protectGemini = existingQModel.startsWith("gemini-", ignoreCase = true) &&
                            !incomingQModel.startsWith("gemini-", ignoreCase = true)
                        if (!protectGemini) {
                            values.put(AbstractNote.QUESTION_TRANSCRIPT, obj.getString("questionTranscript"))
                            values.put(
                                AbstractNote.QUESTION_TRANSCRIPT_CONFIDENCE,
                                obj.optDouble("questionTranscriptConfidence", 1.0).toFloat()
                            )
                            values.put(AbstractNote.QUESTION_TRANSCRIPT_MODEL, incomingQModel)
                            values.put(
                                AbstractNote.QUESTION_TRANSCRIPT_GENERATED_AT,
                                obj.optLong("questionTranscriptGeneratedAt", nowMs)
                            )
                        }
                    }

                    if (obj.has("answerTranscript")) {
                        val incomingAModel = obj.optString("answerTranscriptModel", "")
                        val existingAModel = existing?.answerTranscriptModel.orEmpty()
                        val protectGemini = existingAModel.startsWith("gemini-", ignoreCase = true) &&
                            !incomingAModel.startsWith("gemini-", ignoreCase = true)
                        if (!protectGemini) {
                            values.put(AbstractNote.ANSWER_TRANSCRIPT, obj.getString("answerTranscript"))
                            values.put(
                                AbstractNote.ANSWER_TRANSCRIPT_CONFIDENCE,
                                obj.optDouble("answerTranscriptConfidence", 1.0).toFloat()
                            )
                            values.put(AbstractNote.ANSWER_TRANSCRIPT_MODEL, incomingAModel)
                            values.put(
                                AbstractNote.ANSWER_TRANSCRIPT_GENERATED_AT,
                                obj.optLong("answerTranscriptGeneratedAt", nowMs)
                            )
                        }
                    }

                    if (obj.has("aiFeedbackAudioTranscript")) {
                        values.put(
                            AbstractNote.AI_FEEDBACK_AUDIO_TRANSCRIPT,
                            obj.optString("aiFeedbackAudioTranscript", "").trim()
                        )
                    }
                    if (obj.optBoolean("clearFeedbackAudio", false)) {
                        values.put(AbstractNote.AI_FEEDBACK_AUDIO, "")
                        values.put(AbstractNote.AI_FEEDBACK_AUDIO_TRANSCRIPT, "")
                    }

                    val hasHintField = obj.has("aiHint") || obj.has("hint")
                    val incomingHintVal = when {
                        obj.has("aiHint") -> obj.optString("aiHint", "").trim()
                        obj.has("hint") -> obj.optString("hint", "").trim()
                        else -> null
                    }
                    val hasQuestionLocaleField = obj.has("questionLocale")
                    val incomingQuestionLocaleVal = if (hasQuestionLocaleField) {
                        NoteLocale.normalize(if (obj.isNull("questionLocale")) "" else obj.optString("questionLocale", ""))
                    } else {
                        null
                    }
                    val hasAnswerLocaleField = obj.has("answerLocale")
                    val incomingAnswerLocaleVal = if (hasAnswerLocaleField) {
                        NoteLocale.normalize(if (obj.isNull("answerLocale")) "" else obj.optString("answerLocale", ""))
                    } else {
                        null
                    }
                    val hasQuestionTtsField = obj.has("questionTtsText")
                    val incomingQuestionTtsRaw = if (hasQuestionTtsField) {
                        if (obj.isNull("questionTtsText")) "" else obj.optString("questionTtsText", "").trim()
                    } else {
                        null
                    }
                    val hasAnswerTtsField = obj.has("answerTtsText")
                    val incomingAnswerTtsRaw = if (hasAnswerTtsField) {
                        if (obj.isNull("answerTtsText")) "" else obj.optString("answerTtsText", "").trim()
                    } else {
                        null
                    }

                    val hasAiFields = obj.has("aiIsDubious") ||
                        obj.has("aiDubiousReason") ||
                        obj.has("aiSuggestedQuestion") ||
                        obj.has("aiSuggestedAnswer") ||
                        obj.has("aiSuggestionStatus")

                    if (!hasAiFields && hasHintField && incomingHintVal != null) {
                        values.put(AbstractNote.AI_HINT, incomingHintVal)
                    }
                    if (!hasAiFields && (hasQuestionLocaleField || hasAnswerLocaleField || hasQuestionTtsField || hasAnswerTtsField)) {
                        if (incomingQuestionLocaleVal != null) {
                            values.put(AbstractNote.QUESTION_LOCALE, incomingQuestionLocaleVal)
                        }
                        if (incomingAnswerLocaleVal != null) {
                            values.put(AbstractNote.ANSWER_LOCALE, incomingAnswerLocaleVal)
                        }
                        if (incomingQuestionTtsRaw != null) {
                            values.put(AbstractNote.QUESTION_TTS_TEXT, incomingQuestionTtsRaw)
                        }
                        if (incomingAnswerTtsRaw != null) {
                            values.put(AbstractNote.ANSWER_TTS_TEXT, incomingAnswerTtsRaw)
                        }
                        if (obj.has("useTtsForQuestion")) {
                            values.put(
                                AbstractNote.USE_TTS_FOR_QUESTION,
                                if (obj.optBoolean("useTtsForQuestion", false)) 1 else 0
                            )
                        }
                        if (obj.has("useTtsForAnswer")) {
                            values.put(
                                AbstractNote.USE_TTS_FOR_ANSWER,
                                if (obj.optBoolean("useTtsForAnswer", false)) 1 else 0
                            )
                        }
                        if (obj.optBoolean("clearMarkedForReview", false)) {
                            values.put(AbstractNote.MARKED_FOR_REVIEW_AT, 0L)
                        }
                    }

                    if (hasAiFields) {
                        val incomingReviewedAt = obj.optLong("aiReviewedAt", nowMs).let {
                            if (it > 0L) it else nowMs
                        }
                        val incomingModel = obj.optString("aiReviewModel", "")
                            .ifBlank { "antigravity-gemini-4-neon" }

                        val userManuallyLocked = existing != null && (
                            (existing.aiDecidedAt > 0L ||
                                existing.aiSuggestionStatus == AbstractNote.AI_STATUS_DISMISSED) &&
                                existing.markedForReviewAt <= existing.aiDecidedAt
                        )
                        val isReReviewAfterMark = existing != null &&
                            existing.markedForReviewAt > 0L &&
                            incomingReviewedAt > existing.markedForReviewAt
                        val forceUpdate = obj.optBoolean("forceUpdate", false)

                        val skipAiOverwrite = !forceUpdate && (
                            (userManuallyLocked && !isReReviewAfterMark) ||
                                (existing?.aiReviewedAt ?: 0L) >= incomingReviewedAt
                        )

                        if (!skipAiOverwrite) {
                            val isDubious = when (val rawDubious = obj.opt("aiIsDubious")) {
                                is Boolean -> rawDubious
                                is Number -> rawDubious.toInt() != 0
                                is String -> rawDubious.equals("true", ignoreCase = true) || rawDubious == "1"
                                else -> false
                            }
                            val incomingStatus = if (obj.has("aiSuggestionStatus")) {
                                obj.optInt("aiSuggestionStatus", AbstractNote.AI_STATUS_NONE)
                            } else if (isDubious) {
                                // Auto-apply revised text + TTS; user marks notes during practice if anything needs fixing.
                                AbstractNote.AI_STATUS_APPROVED
                            } else {
                                AbstractNote.AI_STATUS_NONE
                            }

                            val stagedQ = if (obj.has("aiSuggestedQuestion")) obj.optString("aiSuggestedQuestion", "") else null
                            val stagedA = if (obj.has("aiSuggestedAnswer")) obj.optString("aiSuggestedAnswer", "") else null

                            values.put(AbstractNote.AI_IS_DUBIOUS, if (isDubious) 1 else 0)
                            if (obj.has("aiDubiousReason")) {
                                values.put(AbstractNote.AI_DUBIOUS_REASON, obj.optString("aiDubiousReason", ""))
                            }
                            if (stagedQ != null) {
                                values.put(AbstractNote.AI_SUGGESTED_QUESTION, stagedQ)
                                values.put(AbstractNote.AI_ORIGINAL_SUGGESTED_QUESTION, stagedQ)
                            }
                            if (stagedA != null) {
                                values.put(AbstractNote.AI_SUGGESTED_ANSWER, stagedA)
                                values.put(AbstractNote.AI_ORIGINAL_SUGGESTED_ANSWER, stagedA)
                            }
                            if (hasHintField && incomingHintVal != null) {
                                values.put(AbstractNote.AI_HINT, incomingHintVal)
                            }
                            val normalizedQTts = if (hasQuestionTtsField) {
                                NoteTtsText.normalizeOverride(stagedQ, incomingQuestionTtsRaw)
                            } else if (stagedQ != null) {
                                ""
                            } else {
                                null
                            }
                            val normalizedATts = if (hasAnswerTtsField) {
                                NoteTtsText.normalizeOverride(stagedA, incomingAnswerTtsRaw)
                            } else if (stagedA != null) {
                                ""
                            } else {
                                null
                            }
                            if (normalizedQTts != null) {
                                values.put(AbstractNote.QUESTION_TTS_TEXT, normalizedQTts)
                            }
                            if (normalizedATts != null) {
                                values.put(AbstractNote.ANSWER_TTS_TEXT, normalizedATts)
                            }
                            if (hasQuestionLocaleField && incomingQuestionLocaleVal != null) {
                                values.put(AbstractNote.QUESTION_LOCALE, incomingQuestionLocaleVal)
                            }
                            if (hasAnswerLocaleField && incomingAnswerLocaleVal != null) {
                                values.put(AbstractNote.ANSWER_LOCALE, incomingAnswerLocaleVal)
                            }
                            values.put(AbstractNote.AI_SUGGESTION_STATUS, incomingStatus)
                            values.put(AbstractNote.AI_REVIEWED_AT, incomingReviewedAt)
                            values.put(AbstractNote.AI_REVIEW_MODEL, incomingModel)

                            // Auto-enable TTS for auto-approved revisions (original .m4a audio is preserved),
                            // while honoring explicit per-side flags when supplied by Antigravity.
                            if (obj.has("useTtsForQuestion")) {
                                values.put(
                                    AbstractNote.USE_TTS_FOR_QUESTION,
                                    if (obj.optBoolean("useTtsForQuestion", false)) 1 else 0
                                )
                            } else if (incomingStatus == AbstractNote.AI_STATUS_APPROVED) {
                                values.put(
                                    AbstractNote.USE_TTS_FOR_QUESTION,
                                    if (!stagedQ.isNullOrBlank() || !normalizedQTts.isNullOrBlank()) 1 else 0
                                )
                            } else if (incomingStatus == AbstractNote.AI_STATUS_NONE ||
                                incomingStatus == AbstractNote.AI_STATUS_DISMISSED
                            ) {
                                values.put(AbstractNote.USE_TTS_FOR_QUESTION, 0)
                            }

                            if (obj.has("useTtsForAnswer")) {
                                values.put(
                                    AbstractNote.USE_TTS_FOR_ANSWER,
                                    if (obj.optBoolean("useTtsForAnswer", false)) 1 else 0
                                )
                            } else if (incomingStatus == AbstractNote.AI_STATUS_APPROVED) {
                                values.put(
                                    AbstractNote.USE_TTS_FOR_ANSWER,
                                    if (!stagedA.isNullOrBlank() || !normalizedATts.isNullOrBlank()) 1 else 0
                                )
                            } else if (incomingStatus == AbstractNote.AI_STATUS_NONE ||
                                incomingStatus == AbstractNote.AI_STATUS_DISMISSED
                            ) {
                                values.put(AbstractNote.USE_TTS_FOR_ANSWER, 0)
                            }

                            if (obj.optBoolean("clearMarkedForReview", false) || isReReviewAfterMark) {
                                values.put(AbstractNote.MARKED_FOR_REVIEW_AT, 0L)
                            }

                            if (incomingStatus == AbstractNote.AI_STATUS_PENDING &&
                                existing?.aiSuggestionStatus != AbstractNote.AI_STATUS_PENDING
                            ) {
                                newlyPendingCount++
                            } else if (incomingStatus == AbstractNote.AI_STATUS_APPROVED &&
                                existing?.aiSuggestionStatus != AbstractNote.AI_STATUS_APPROVED
                            ) {
                                newlyAppliedCount++
                            }
                        }
                    }

                    if (obj.has("moveToDeckName") || obj.has("moveToDeckId")) {
                        val requestedName = obj.optString("moveToDeckName", "").trim()
                        val targetDeckId = when {
                            requestedName.isNotEmpty() -> deckIdByNameCache.getOrPut(requestedName) {
                                findOrCreateDeckByName(appContext, requestedName) ?: -1
                            }
                            else -> obj.optInt("moveToDeckId", -1)
                        }
                        val onlyFromCat = if (obj.has("onlyFromCategory")) {
                            obj.optInt("onlyFromCategory", -1).takeIf { it > 0 }
                        } else {
                            null
                        }
                        if (existing != null && shouldApplyDeckMove(existing.category, targetDeckId, onlyFromCat)) {
                            values.put(AbstractNote.CATEGORY, targetDeckId.toString())
                            movedCount++
                            if (requestedName.isNotEmpty()) {
                                lastMovedDeckName = requestedName
                            }
                        }
                    }

                    if (values.size() > 0) {
                        operations.add(
                            ContentProviderOperation.newUpdate(AbstractNote.CONTENT_URI)
                                .withSelection("${Note._ID} = ?", arrayOf(id.toString()))
                                .withValues(values)
                                .build()
                        )
                        updatedCount++

                        if (operations.size >= 500) {
                            appContext.contentResolver.applyBatch(authority, operations)
                            operations.clear()
                        }
                    }
                }

                if (operations.isNotEmpty()) {
                    appContext.contentResolver.applyBatch(authority, operations)
                }

                Log.i(
                    TAG,
                    "Successfully updated $updatedCount notes (newlyApplied=$newlyAppliedCount, newlyPending=$newlyPendingCount, moved=$movedCount), created ${insertedIds.size} TTS cards (skippedDuplicates=$skippedDuplicateCreates)."
                )

                if (movedCount > 0) {
                    AiSuggestionEvents.notifyDeckMembershipChanged()
                } else if (insertedIds.isNotEmpty()) {
                    AiSuggestionEvents.notifyNotesInserted(insertedIds)
                }

                if (newlyPendingCount > 0) {
                    AiSuggestionEvents.notifyBatchLanded(newlyPendingCount)
                } else if (updatedCount > 0 || insertedIds.isNotEmpty()) {
                    AiSuggestionEvents.notifyDbChanged()
                    val toastText = when {
                        movedCount > 0 ->
                            "Moved $movedCount note${if (movedCount == 1) "" else "s"} to ${lastMovedDeckName.ifBlank { "target deck" }}!"
                        insertedIds.isNotEmpty() && newlyAppliedCount > 0 ->
                            "Applied $newlyAppliedCount AI improvements and added ${insertedIds.size} split TTS card${if (insertedIds.size == 1) "" else "s"}!"
                        insertedIds.isNotEmpty() ->
                            "Added ${insertedIds.size} new TTS split card${if (insertedIds.size == 1) "" else "s"}!"
                        newlyAppliedCount > 0 ->
                            "Applied $newlyAppliedCount AI note improvement${if (newlyAppliedCount == 1) "" else "s"} with TTS!"
                        else ->
                            "Successfully imported $updatedCount transcribed notes!"
                    }
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            appContext,
                            toastText,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error parsing or importing transcripts", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun queryExistingNotes(
        context: Context,
        ids: List<Int>
    ): Map<Int, ExistingNoteState> {
        val result = HashMap<Int, ExistingNoteState>(ids.size)
        if (ids.isEmpty()) return result
        val projection = arrayOf(
            Note._ID,
            AbstractNote.AI_SUGGESTION_STATUS,
            AbstractNote.AI_REVIEWED_AT,
            AbstractNote.AI_DECIDED_AT,
            AbstractNote.MARKED_FOR_REVIEW_AT,
            AbstractNote.QUESTION_TRANSCRIPT_MODEL,
            AbstractNote.ANSWER_TRANSCRIPT_MODEL,
            AbstractNote.CATEGORY
        )
        for (chunk in ids.distinct().chunked(500)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = chunk.map { it.toString() }.toTypedArray()
            try {
                val cursor = context.contentResolver.query(
                    AbstractNote.CONTENT_URI,
                    projection,
                    "${Note._ID} IN ($placeholders)",
                    args,
                    null
                )
                cursor?.use { c ->
                    val idIdx = c.getColumnIndex(Note._ID)
                    val statusIdx = c.getColumnIndex(AbstractNote.AI_SUGGESTION_STATUS)
                    val revIdx = c.getColumnIndex(AbstractNote.AI_REVIEWED_AT)
                    val decIdx = c.getColumnIndex(AbstractNote.AI_DECIDED_AT)
                    val markIdx = c.getColumnIndex(AbstractNote.MARKED_FOR_REVIEW_AT)
                    val qModelIdx = c.getColumnIndex(AbstractNote.QUESTION_TRANSCRIPT_MODEL)
                    val aModelIdx = c.getColumnIndex(AbstractNote.ANSWER_TRANSCRIPT_MODEL)
                    val catIdx = c.getColumnIndex(AbstractNote.CATEGORY)
                    while (c.moveToNext()) {
                        val id = c.getInt(idIdx)
                        result[id] = ExistingNoteState(
                            aiSuggestionStatus = if (statusIdx != -1) c.getInt(statusIdx) else AbstractNote.AI_STATUS_NONE,
                            aiReviewedAt = if (revIdx != -1) c.getLong(revIdx) else 0L,
                            aiDecidedAt = if (decIdx != -1) c.getLong(decIdx) else 0L,
                            markedForReviewAt = if (markIdx != -1) c.getLong(markIdx) else 0L,
                            questionTranscriptModel = if (qModelIdx != -1) c.getString(qModelIdx) else null,
                            answerTranscriptModel = if (aModelIdx != -1) c.getString(aModelIdx) else null,
                            category = if (catIdx != -1) c.getString(catIdx)?.toIntOrNull() else null
                        )
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error querying existing note state chunk", e)
            }
        }
        return result
    }

    private fun findOrCreateDeckByName(context: Context, deckName: String): Int? {
        return try {
            val dbPath = DbContants.getDatabasePath(context)
            SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.rawQuery(
                    "SELECT ${Deck._ID} FROM ${NotesProvider.DECKS_TABLE_NAME} WHERE ${AbstractDeck.NAME} = ? COLLATE NOCASE LIMIT 1",
                    arrayOf(deckName)
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        return cursor.getInt(0)
                    }
                }
                val values = ContentValues().apply {
                    put(AbstractDeck.NAME, deckName)
                }
                val rowId = db.insertOrThrow(NotesProvider.DECKS_TABLE_NAME, null, values)
                if (rowId > 0L) {
                    Log.i(TAG, "Created deck '$deckName' with id=$rowId")
                    rowId.toInt()
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to find or create deck '$deckName'", e)
            null
        }
    }

    private fun queryNoteCategories(
        context: Context,
        ids: List<Int>
    ): Map<Int, Int> {
        val result = HashMap<Int, Int>(ids.size)
        if (ids.isEmpty()) return result
        val projection = arrayOf(Note._ID, AbstractNote.CATEGORY)
        for (chunk in ids.distinct().chunked(500)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = chunk.map { it.toString() }.toTypedArray()
            try {
                val cursor = context.contentResolver.query(
                    AbstractNote.CONTENT_URI,
                    projection,
                    "${Note._ID} IN ($placeholders)",
                    args,
                    null
                )
                cursor?.use { c ->
                    val idIdx = c.getColumnIndex(Note._ID)
                    val catIdx = c.getColumnIndex(AbstractNote.CATEGORY)
                    while (c.moveToNext()) {
                        val id = c.getInt(idIdx)
                        val cat = c.getString(catIdx)?.toIntOrNull()
                        if (cat != null) result[id] = cat
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error querying source note categories", e)
            }
        }
        return result
    }

    private fun hasExistingDuplicateSplit(
        context: Context,
        category: Int,
        qText: String,
        aText: String
    ): Boolean {
        return try {
            val cursor = context.contentResolver.query(
                AbstractNote.CONTENT_URI,
                arrayOf(Note._ID),
                "${AbstractNote.CATEGORY} = ? AND ((${AbstractNote.AI_SUGGESTED_QUESTION} = ? AND ${AbstractNote.AI_SUGGESTED_ANSWER} = ?) OR (${AbstractNote.QUESTION_TRANSCRIPT} = ? AND ${AbstractNote.ANSWER_TRANSCRIPT} = ?))",
                arrayOf(category.toString(), qText, aText, qText, aText),
                null
            )
            val exists = (cursor?.count ?: 0) > 0
            cursor?.close()
            exists
        } catch (e: Exception) {
            Log.w(TAG, "Error checking duplicate split note", e)
            false
        }
    }
}
