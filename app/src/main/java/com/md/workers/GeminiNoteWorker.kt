package com.md.workers

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.md.AudioPlayer
import com.md.modesetters.NoteLocale
import com.md.modesetters.NoteTtsText
import com.md.provider.AbstractNote
import com.md.provider.Note
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Background / on-demand worker that sends flashcard .m4a recordings (newest notes first)
 * directly to the Gemini v1 Interactions API (default `gemini-3.8-flash`), updating
 * high-accuracy transcripts and staging suggested note improvements for review.
 */
class GeminiNoteWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        private const val TAG = "GeminiNoteWorker"
        private const val INTERACTIONS_ENDPOINT = "https://generativelanguage.googleapis.com/v1/interactions"
        private const val API_REVISION = "2026-05-20"
        private const val MAX_COMBINED_AUDIO_BYTES = 14L * 1024L * 1024L
        private const val NOTIFICATION_ID = 1993
        private const val CHANNEL_ID = "gemini_note_worker"

        const val KEY_BATCH_LIMIT = "batch_limit"
        const val KEY_IGNORE_DAILY_CAP = "ignore_daily_cap"

        /**
         * Strips optional Markdown ```json / ``` fences from a model output string.
         */
        internal fun stripMarkdownJsonFences(raw: String): String {
            var trimmed = raw.trim()
            if (trimmed.startsWith("```")) {
                val firstNewline = trimmed.indexOf('\n')
                if (firstNewline != -1) {
                    trimmed = trimmed.substring(firstNewline + 1)
                } else {
                    trimmed = trimmed.removePrefix("```json").removePrefix("```")
                }
                val lastFence = trimmed.lastIndexOf("```")
                if (lastFence != -1) {
                    trimmed = trimmed.substring(0, lastFence)
                }
            }
            return trimmed.trim()
        }

        /**
         * Extracts model text from an Interactions API v1 response JSON object.
         * Supports `output_text`, `steps[].model_output.content[].text`, and legacy `outputs[]`.
         */
        internal fun extractOutputTextFromInteraction(responseJson: JSONObject): String {
            val directOutput = responseJson.optString("output_text", "")
            if (directOutput.isNotBlank()) return directOutput

            val steps = responseJson.optJSONArray("steps")
            if (steps != null) {
                val sb = StringBuilder()
                for (i in 0 until steps.length()) {
                    val step = steps.optJSONObject(i) ?: continue
                    if (step.optString("type") == "model_output") {
                        val contentArr = step.optJSONArray("content") ?: continue
                        for (j in 0 until contentArr.length()) {
                            val contentObj = contentArr.optJSONObject(j) ?: continue
                            if (contentObj.optString("type") == "text") {
                                sb.append(contentObj.optString("text", ""))
                            }
                        }
                    }
                }
                if (sb.isNotEmpty()) return sb.toString()
            }

            val outputs = responseJson.optJSONArray("outputs")
            if (outputs != null) {
                val sb = StringBuilder()
                for (i in 0 until outputs.length()) {
                    val outObj = outputs.optJSONObject(i) ?: continue
                    if (outObj.optString("type") == "text") {
                        sb.append(outObj.optString("text", ""))
                    }
                }
                if (sb.isNotEmpty()) return sb.toString()
            }

            throw IllegalStateException("No model_output text found in Gemini interaction response")
        }

        /**
         * Verifies connectivity, API key validity, and model availability with a tiny text-only request.
         */
        fun testConnection(
            apiKey: String,
            model: String,
            thinkingLevel: String
        ): Pair<Boolean, String> {
            val cleanKey = apiKey.trim()
            if (cleanKey.isBlank()) {
                return false to "No Gemini API key set."
            }
            return try {
                val generationConfig = JSONObject().put("max_output_tokens", 32)
                if (thinkingLevel in GeminiConfigStore.SUPPORTED_THINKING_LEVELS) {
                    generationConfig.put("thinking_level", thinkingLevel)
                }
                val requestBody = JSONObject()
                    .put("model", model)
                    .put("store", false)
                    .put("input", "Reply with OK")
                    .put("generation_config", generationConfig)

                val url = URL(INTERACTIONS_ENDPOINT)
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 20_000
                    readTimeout = 30_000
                    doOutput = true
                    setRequestProperty("x-goog-api-key", cleanKey)
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Api-Revision", API_REVISION)
                }

                conn.outputStream.use { os ->
                    os.write(requestBody.toString().toByteArray(Charsets.UTF_8))
                }

                val status = conn.responseCode
                if (status in 200..299) {
                    conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    true to "Connected to $model successfully"
                } else {
                    val errText = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                    false to "HTTP $status: ${errText.take(220)}"
                }
            } catch (e: Exception) {
                false to (e.message ?: e.javaClass.simpleName)
            }
        }

        internal fun resolvePostEvalFields(
            candidate: CandidateNote,
            eval: GeminiNoteEvaluation,
        ): ResolvedEvalUpdate {
            val qClearedForReRecord = candidate.questionAudioUpdatedAt > 0L &&
                candidate.existingQuestionTranscript.isNullOrBlank() &&
                candidate.existingSuggestedQuestion.isNullOrBlank() &&
                !candidate.useTtsForQuestion
            val aClearedForReRecord = candidate.answerAudioUpdatedAt > 0L &&
                candidate.existingAnswerTranscript.isNullOrBlank() &&
                candidate.existingSuggestedAnswer.isNullOrBlank() &&
                !candidate.useTtsForAnswer
            val qReRecorded = (candidate.aiReviewedAt > 0L && candidate.questionAudioUpdatedAt > candidate.aiReviewedAt) ||
                qClearedForReRecord
            val aReRecorded = (candidate.aiReviewedAt > 0L && candidate.answerAudioUpdatedAt > candidate.aiReviewedAt) ||
                aClearedForReRecord
            val anyReRecorded = qReRecorded || aReRecorded
            val maxAudioUpdatedAt = maxOf(candidate.questionAudioUpdatedAt, candidate.answerAudioUpdatedAt)

            val userManuallyLocked = if (anyReRecorded) {
                candidate.aiDecidedAt >= maxAudioUpdatedAt
            } else {
                candidate.aiDecidedAt > 0L ||
                    candidate.currentSuggestionStatus == AbstractNote.AI_STATUS_APPROVED ||
                    candidate.currentSuggestionStatus == AbstractNote.AI_STATUS_DISMISSED
            }

            if (userManuallyLocked) {
                return ResolvedEvalUpdate(
                    applyAiFields = false,
                    updateQuestionFields = false,
                    updateAnswerFields = false,
                    stagedQuestion = candidate.existingSuggestedQuestion.orEmpty(),
                    stagedAnswer = candidate.existingSuggestedAnswer.orEmpty(),
                    useTtsForQuestion = candidate.useTtsForQuestion,
                    useTtsForAnswer = candidate.useTtsForAnswer,
                    questionLocale = candidate.existingQuestionLocale,
                    answerLocale = candidate.existingAnswerLocale,
                    questionTtsText = candidate.existingQuestionTtsText,
                    answerTtsText = candidate.existingAnswerTtsText,
                    newStatus = candidate.currentSuggestionStatus,
                    newlyApplied = false,
                )
            }

            val answerHasApprovedOrTts = !candidate.existingSuggestedAnswer.isNullOrBlank() ||
                candidate.useTtsForAnswer ||
                candidate.existingAnswerTtsText.isNotEmpty()
            val questionHasApprovedOrTts = !candidate.existingSuggestedQuestion.isNullOrBlank() ||
                candidate.useTtsForQuestion ||
                candidate.existingQuestionTtsText.isNotEmpty()
            val preserveAnswer = qReRecorded && !aReRecorded && answerHasApprovedOrTts
            val preserveQuestion = aReRecorded && !qReRecorded && questionHasApprovedOrTts

            val updateQuestionFields = !preserveQuestion
            val updateAnswerFields = !preserveAnswer

            val hasMeaningfulRewrite =
                (updateQuestionFields && eval.suggestedQuestion.isNotEmpty() && eval.suggestedQuestion != eval.questionTranscript) ||
                    (updateAnswerFields && eval.suggestedAnswer.isNotEmpty() && eval.suggestedAnswer != eval.answerTranscript)
            val shouldFlagForReview = eval.isDubious || hasMeaningfulRewrite

            val stagedQuestion = if (preserveQuestion) {
                candidate.existingSuggestedQuestion?.takeIf { it.isNotBlank() }
                    ?: eval.suggestedQuestion.ifEmpty { eval.questionTranscript }
            } else {
                eval.suggestedQuestion.ifEmpty { eval.questionTranscript }
            }

            val stagedAnswer = if (preserveAnswer) {
                candidate.existingSuggestedAnswer?.takeIf { it.isNotBlank() }
                    ?: eval.suggestedAnswer.ifEmpty { eval.answerTranscript }
            } else {
                eval.suggestedAnswer.ifEmpty { eval.answerTranscript }
            }

            val questionLocale = if (preserveQuestion) {
                candidate.existingQuestionLocale
            } else {
                eval.questionLocale
            }
            val answerLocale = if (preserveAnswer) {
                candidate.existingAnswerLocale
            } else {
                eval.answerLocale
            }
            val questionTtsText = if (preserveQuestion) {
                candidate.existingQuestionTtsText
            } else {
                NoteTtsText.normalizeOverride(stagedQuestion, eval.questionTtsText)
            }
            val answerTtsText = if (preserveAnswer) {
                candidate.existingAnswerTtsText
            } else {
                NoteTtsText.normalizeOverride(stagedAnswer, eval.answerTtsText)
            }

            val sideWantsApproved = shouldFlagForReview ||
                (updateQuestionFields && (eval.questionLocale.isNotEmpty() || questionTtsText.isNotEmpty())) ||
                (updateAnswerFields && (eval.answerLocale.isNotEmpty() || answerTtsText.isNotEmpty()))
            val existingOtherSideApproved =
                (preserveAnswer && (candidate.useTtsForAnswer || !candidate.existingSuggestedAnswer.isNullOrBlank() || candidate.existingAnswerTtsText.isNotEmpty())) ||
                    (preserveQuestion && (candidate.useTtsForQuestion || !candidate.existingSuggestedQuestion.isNullOrBlank() || candidate.existingQuestionTtsText.isNotEmpty()))

            val newStatus = if (sideWantsApproved || existingOtherSideApproved) {
                AbstractNote.AI_STATUS_APPROVED
            } else {
                AbstractNote.AI_STATUS_NONE
            }

            val useTtsForQuestion = when {
                preserveQuestion -> candidate.useTtsForQuestion
                newStatus == AbstractNote.AI_STATUS_APPROVED && sideWantsApproved ->
                    stagedQuestion.isNotBlank() || questionTtsText.isNotBlank()
                else -> candidate.useTtsForQuestion
            }
            val useTtsForAnswer = when {
                preserveAnswer -> candidate.useTtsForAnswer
                newStatus == AbstractNote.AI_STATUS_APPROVED && sideWantsApproved ->
                    stagedAnswer.isNotBlank() || answerTtsText.isNotBlank()
                else -> candidate.useTtsForAnswer
            }

            val finalStatus = if (newStatus == AbstractNote.AI_STATUS_APPROVED || useTtsForQuestion || useTtsForAnswer) {
                AbstractNote.AI_STATUS_APPROVED
            } else {
                AbstractNote.AI_STATUS_NONE
            }

            return ResolvedEvalUpdate(
                applyAiFields = true,
                updateQuestionFields = updateQuestionFields,
                updateAnswerFields = updateAnswerFields,
                stagedQuestion = stagedQuestion,
                stagedAnswer = stagedAnswer,
                useTtsForQuestion = useTtsForQuestion,
                useTtsForAnswer = useTtsForAnswer,
                questionLocale = questionLocale,
                answerLocale = answerLocale,
                questionTtsText = questionTtsText,
                answerTtsText = answerTtsText,
                newStatus = finalStatus,
                newlyApplied = sideWantsApproved && finalStatus == AbstractNote.AI_STATUS_APPROVED,
            )
        }
    }

    data class CandidateNote(
        val id: Int,
        val questionFile: String?,
        val answerFile: String?,
        val existingQuestionTranscript: String?,
        val existingAnswerTranscript: String?,
        val currentSuggestionStatus: Int,
        val aiDecidedAt: Long,
        val useTtsForQuestion: Boolean,
        val useTtsForAnswer: Boolean,
        val questionAudioUpdatedAt: Long = 0L,
        val answerAudioUpdatedAt: Long = 0L,
        val aiReviewedAt: Long = 0L,
        val existingSuggestedQuestion: String? = null,
        val existingSuggestedAnswer: String? = null,
        val existingQuestionLocale: String = "",
        val existingAnswerLocale: String = "",
        val existingQuestionTtsText: String = "",
        val existingAnswerTtsText: String = "",
    )

    internal data class ResolvedEvalUpdate(
        val applyAiFields: Boolean,
        val updateQuestionFields: Boolean,
        val updateAnswerFields: Boolean,
        val stagedQuestion: String,
        val stagedAnswer: String,
        val useTtsForQuestion: Boolean,
        val useTtsForAnswer: Boolean,
        val questionLocale: String,
        val answerLocale: String,
        val questionTtsText: String = "",
        val answerTtsText: String = "",
        val newStatus: Int,
        val newlyApplied: Boolean,
    )

    data class GeminiNoteEvaluation(
        val questionTranscript: String,
        val answerTranscript: String,
        val isDubious: Boolean,
        val dubiousReason: String,
        val suggestedQuestion: String,
        val suggestedAnswer: String,
        val questionLocale: String = "",
        val answerLocale: String = "",
        val questionTtsText: String = "",
        val answerTtsText: String = "",
    )

    private sealed class AudioEvalOutcome {
        data class Success(val evaluation: GeminiNoteEvaluation) : AudioEvalOutcome()
        object MissingAudio : AudioEvalOutcome()
        data class TooLarge(val totalBytes: Long) : AudioEvalOutcome()
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val apiKey = GeminiConfigStore.getApiKey(applicationContext)
        if (apiKey.isNullOrBlank()) {
            val msg = "No Gemini API key set. Enter your API key in Settings."
            setProgress(workDataOf("statusMessage" to msg))
            return@withContext Result.failure(workDataOf("statusMessage" to msg))
        }

        val ignoreDailyCap = inputData.getBoolean(KEY_IGNORE_DAILY_CAP, false)
        val requestedLimit = inputData.getInt(
            KEY_BATCH_LIMIT,
            GeminiConfigStore.getDailyCap(applicationContext)
        ).coerceAtLeast(1)

        val remainingQuota = GeminiConfigStore.getRemainingDailyQuota(applicationContext)
        val effectiveLimit = if (ignoreDailyCap) {
            requestedLimit
        } else {
            minOf(requestedLimit, remainingQuota)
        }

        if (effectiveLimit <= 0) {
            val msg = "Daily Gemini note cap (${GeminiConfigStore.getDailyCap(applicationContext)}) reached for today."
            setProgress(workDataOf("statusMessage" to msg))
            return@withContext Result.success(workDataOf("statusMessage" to msg))
        }

        val model = GeminiConfigStore.getModel(applicationContext)
        val thinkingLevel = GeminiConfigStore.getThinkingLevel(applicationContext)
        val rules = GeminiConfigStore.getRules(applicationContext)

        val candidates = queryCandidateNotes(effectiveLimit)
        if (candidates.isEmpty()) {
            val msg = "All recent notes have already been transcribed and reviewed by Gemini!"
            setProgress(workDataOf("statusMessage" to msg, "totalCount" to 0, "processedCount" to 0))
            return@withContext Result.success(workDataOf("statusMessage" to msg))
        }

        val totalCount = candidates.size
        if (totalCount >= 20) {
            try {
                setForeground(createForegroundInfo("Reviewing $totalCount notes with $model..."))
            } catch (e: Exception) {
                Log.w(TAG, "Could not set foreground info", e)
            }
        }

        var processedCount = 0
        var dubiousCount = 0
        var newPendingCount = 0
        var failedCount = 0

        for ((index, candidate) in candidates.withIndex()) {
            if (isStopped) break

            setProgress(
                workDataOf(
                    "statusMessage" to "Processing Note #${candidate.id} (${index + 1}/$totalCount) with $model...",
                    "totalCount" to totalCount,
                    "processedCount" to processedCount,
                    "dubiousCount" to dubiousCount,
                    "failedCount" to failedCount
                )
            )

            try {
                when (val outcome = evaluateNoteWithGemini(
                    apiKey = apiKey,
                    model = model,
                    thinkingLevel = thinkingLevel,
                    rules = rules,
                    candidate = candidate
                )) {
                    is AudioEvalOutcome.Success -> {
                        val eval = outcome.evaluation
                        val newlyPending = saveEvaluationToDatabase(candidate, eval, model)
                        GeminiConfigStore.recordNoteProcessed(applicationContext)
                        processedCount++
                        if (eval.isDubious) dubiousCount++
                        if (newlyPending) newPendingCount++
                    }
                    is AudioEvalOutcome.TooLarge -> {
                        Log.w(TAG, "Skipping Note #${candidate.id}: combined audio ${outcome.totalBytes} bytes exceeds 14 MB limit")
                        markReviewedSkipped(candidate.id, "$model:skipped-too-large")
                        failedCount++
                    }
                    AudioEvalOutcome.MissingAudio -> {
                        // Missing local audio files on disk; mark reviewed so we don't spin on missing files.
                        markReviewedSkipped(candidate.id, "$model:missing-audio")
                        failedCount++
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to process note ${candidate.id}", e)
                failedCount++
                setProgress(
                    workDataOf(
                        "statusMessage" to "Error on Note #${candidate.id}: ${e.message}",
                        "totalCount" to totalCount,
                        "processedCount" to processedCount,
                        "dubiousCount" to dubiousCount,
                        "failedCount" to failedCount
                    )
                )
            }
        }

        if (newPendingCount > 0) {
            AiSuggestionEvents.notifyBatchLanded(newPendingCount)
        } else if (processedCount > 0) {
            AiSuggestionEvents.notifyDbChanged()
        }

        val summary = "Processed $processedCount/$totalCount notes ($dubiousCount flagged for review, $failedCount skipped/failed)."
        setProgress(
            workDataOf(
                "statusMessage" to summary,
                "totalCount" to totalCount,
                "processedCount" to processedCount,
                "dubiousCount" to dubiousCount,
                "failedCount" to failedCount
            )
        )
        Result.success(workDataOf("statusMessage" to summary))
    }

    private fun createForegroundInfo(contentText: String): ForegroundInfo {
        val title = "Gemini AI Note Review"
        val cancel = "Cancel"
        val intent = WorkManager.getInstance(applicationContext).createCancelPendingIntent(id)
        val notificationManager =
            applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Gemini AI Note Review",
                NotificationManager.IMPORTANCE_LOW
            )
            notificationManager.createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setContentTitle(title)
            .setTicker(title)
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_delete, cancel, intent)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun queryCandidateNotes(limit: Int): List<CandidateNote> {
        val list = ArrayList<CandidateNote>()
        val projection = arrayOf(
            Note._ID,
            AbstractNote.QUESTION,
            AbstractNote.ANSWER,
            AbstractNote.QUESTION_TRANSCRIPT,
            AbstractNote.ANSWER_TRANSCRIPT,
            AbstractNote.AI_SUGGESTION_STATUS,
            AbstractNote.AI_DECIDED_AT,
            AbstractNote.USE_TTS_FOR_QUESTION,
            AbstractNote.USE_TTS_FOR_ANSWER,
            AbstractNote.QUESTION_AUDIO_UPDATED_AT,
            AbstractNote.ANSWER_AUDIO_UPDATED_AT,
            AbstractNote.AI_REVIEWED_AT,
            AbstractNote.AI_SUGGESTED_QUESTION,
            AbstractNote.AI_SUGGESTED_ANSWER,
            AbstractNote.QUESTION_LOCALE,
            AbstractNote.ANSWER_LOCALE,
            AbstractNote.QUESTION_TTS_TEXT,
            AbstractNote.ANSWER_TTS_TEXT
        )
        val selection = """
            ((${AbstractNote.QUESTION} IS NOT NULL AND ${AbstractNote.QUESTION} != '')
             OR (${AbstractNote.ANSWER} IS NOT NULL AND ${AbstractNote.ANSWER} != ''))
            AND (${AbstractNote.AI_REVIEWED_AT} IS NULL
                 OR ${AbstractNote.AI_REVIEWED_AT} = 0
                 OR (${AbstractNote.QUESTION_AUDIO_UPDATED_AT} IS NOT NULL AND ${AbstractNote.QUESTION_AUDIO_UPDATED_AT} > ${AbstractNote.AI_REVIEWED_AT})
                 OR (${AbstractNote.ANSWER_AUDIO_UPDATED_AT} IS NOT NULL AND ${AbstractNote.ANSWER_AUDIO_UPDATED_AT} > ${AbstractNote.AI_REVIEWED_AT}))
        """.trimIndent()

        val cursor = applicationContext.contentResolver.query(
            AbstractNote.CONTENT_URI,
            projection,
            selection,
            null,
            "${Note._ID} DESC LIMIT $limit"
        )

        cursor?.use { c ->
            val idIdx = c.getColumnIndex(Note._ID)
            val qIdx = c.getColumnIndex(AbstractNote.QUESTION)
            val aIdx = c.getColumnIndex(AbstractNote.ANSWER)
            val qtIdx = c.getColumnIndex(AbstractNote.QUESTION_TRANSCRIPT)
            val atIdx = c.getColumnIndex(AbstractNote.ANSWER_TRANSCRIPT)
            val statusIdx = c.getColumnIndex(AbstractNote.AI_SUGGESTION_STATUS)
            val decidedIdx = c.getColumnIndex(AbstractNote.AI_DECIDED_AT)
            val ttsQIdx = c.getColumnIndex(AbstractNote.USE_TTS_FOR_QUESTION)
            val ttsAIdx = c.getColumnIndex(AbstractNote.USE_TTS_FOR_ANSWER)
            val qUpdIdx = c.getColumnIndex(AbstractNote.QUESTION_AUDIO_UPDATED_AT)
            val aUpdIdx = c.getColumnIndex(AbstractNote.ANSWER_AUDIO_UPDATED_AT)
            val aiRevIdx = c.getColumnIndex(AbstractNote.AI_REVIEWED_AT)
            val sugQIdx = c.getColumnIndex(AbstractNote.AI_SUGGESTED_QUESTION)
            val sugAIdx = c.getColumnIndex(AbstractNote.AI_SUGGESTED_ANSWER)
            val qLocIdx = c.getColumnIndex(AbstractNote.QUESTION_LOCALE)
            val aLocIdx = c.getColumnIndex(AbstractNote.ANSWER_LOCALE)
            val qTtsIdx = c.getColumnIndex(AbstractNote.QUESTION_TTS_TEXT)
            val aTtsIdx = c.getColumnIndex(AbstractNote.ANSWER_TTS_TEXT)

            while (c.moveToNext()) {
                list.add(
                    CandidateNote(
                        id = c.getInt(idIdx),
                        questionFile = if (qIdx != -1) c.getString(qIdx) else null,
                        answerFile = if (aIdx != -1) c.getString(aIdx) else null,
                        existingQuestionTranscript = if (qtIdx != -1) c.getString(qtIdx) else null,
                        existingAnswerTranscript = if (atIdx != -1) c.getString(atIdx) else null,
                        currentSuggestionStatus = if (statusIdx != -1) c.getInt(statusIdx) else AbstractNote.AI_STATUS_NONE,
                        aiDecidedAt = if (decidedIdx != -1) c.getLong(decidedIdx) else 0L,
                        useTtsForQuestion = ttsQIdx != -1 && c.getInt(ttsQIdx) != 0,
                        useTtsForAnswer = ttsAIdx != -1 && c.getInt(ttsAIdx) != 0,
                        questionAudioUpdatedAt = if (qUpdIdx != -1) c.getLong(qUpdIdx) else 0L,
                        answerAudioUpdatedAt = if (aUpdIdx != -1) c.getLong(aUpdIdx) else 0L,
                        aiReviewedAt = if (aiRevIdx != -1) c.getLong(aiRevIdx) else 0L,
                        existingSuggestedQuestion = if (sugQIdx != -1) c.getString(sugQIdx) else null,
                        existingSuggestedAnswer = if (sugAIdx != -1) c.getString(sugAIdx) else null,
                        existingQuestionLocale = if (qLocIdx != -1) NoteLocale.normalize(c.getString(qLocIdx)) else "",
                        existingAnswerLocale = if (aLocIdx != -1) NoteLocale.normalize(c.getString(aLocIdx)) else "",
                        existingQuestionTtsText = if (qTtsIdx != -1) (c.getString(qTtsIdx) ?: "").trim() else "",
                        existingAnswerTtsText = if (aTtsIdx != -1) (c.getString(aTtsIdx) ?: "").trim() else ""
                    )
                )
            }
        }
        return list
    }

    private fun resolveExistingAudioFile(fileName: String?): File? {
        if (fileName.isNullOrBlank()) return null
        return try {
            val fullPath = AudioPlayer.sanitizePath(fileName)
            val file = File(fullPath)
            if (file.exists() && file.length() > 0L) file else null
        } catch (e: Exception) {
            Log.w(TAG, "Could not resolve audio file $fileName", e)
            null
        }
    }

    private fun encodeFileBase64(file: File): String {
        val bytes = file.readBytes()
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    private fun evaluateNoteWithGemini(
        apiKey: String,
        model: String,
        thinkingLevel: String,
        rules: String,
        candidate: CandidateNote
    ): AudioEvalOutcome {
        val qFile = resolveExistingAudioFile(candidate.questionFile)
        val aFile = resolveExistingAudioFile(candidate.answerFile)

        if (qFile == null && aFile == null) {
            return AudioEvalOutcome.MissingAudio
        }

        val combinedBytes = (qFile?.length() ?: 0L) + (aFile?.length() ?: 0L)
        if (combinedBytes > MAX_COMBINED_AUDIO_BYTES) {
            return AudioEvalOutcome.TooLarge(combinedBytes)
        }

        val qBase64 = qFile?.let { encodeFileBase64(it) }
        val aBase64 = aFile?.let { encodeFileBase64(it) }

        val inputArray = JSONArray()
        if (qBase64 != null) {
            inputArray.put(JSONObject().put("type", "text").put("text", "Flashcard Question Audio:"))
            inputArray.put(
                JSONObject()
                    .put("type", "audio")
                    .put("data", qBase64)
                    .put("mime_type", "audio/m4a")
            )
        } else if (!candidate.existingQuestionTranscript.isNullOrBlank()) {
            inputArray.put(
                JSONObject()
                    .put("type", "text")
                    .put("text", "Flashcard Question Text (no audio file): ${candidate.existingQuestionTranscript}")
            )
        }

        if (aBase64 != null) {
            inputArray.put(JSONObject().put("type", "text").put("text", "Flashcard Answer Audio:"))
            inputArray.put(
                JSONObject()
                    .put("type", "audio")
                    .put("data", aBase64)
                    .put("mime_type", "audio/m4a")
            )
        } else if (!candidate.existingAnswerTranscript.isNullOrBlank()) {
            inputArray.put(
                JSONObject()
                    .put("type", "text")
                    .put("text", "Flashcard Answer Text (no audio file): ${candidate.existingAnswerTranscript}")
            )
        }

        inputArray.put(
            JSONObject()
                .put("type", "text")
                .put(
                    "text",
                    "Transcribe the Question and Answer accurately, then evaluate the flashcard against the encoding rules and return the JSON object."
                )
        )

        val systemInstruction = """
You are an expert software engineering flashcard transcriber and spaced-repetition editor for Memory Prime.
Follow these personal flashcard rules strictly:

$rules
""".trimIndent()

        val schema = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject()
                    .put("questionTranscript", JSONObject().put("type", "string").put("description", "Clean, accurate transcript of the question audio."))
                    .put("answerTranscript", JSONObject().put("type", "string").put("description", "Clean, accurate transcript of the answer audio."))
                    .put("isDubious", JSONObject().put("type", "boolean").put("description", "True if the note has a factual error (prefix dubiousReason with 'Fact-check: '), Whisper/audio issue, unclear wording needing slight clarification, or TTS pronunciation issue."))
                    .put("dubiousReason", JSONObject().put("type", "string").put("description", "Concise explanation of why the note was flagged or improved (empty string if not dubious)."))
                    .put("suggestedQuestion", JSONObject().put("type", "string").put("description", "Clean verbatim question transcript with at most slight clarification/disambiguation (preserving any NATO phonetic first-letter hints and original question type), or the clean questionTranscript if no change is needed."))
                    .put("suggestedAnswer", JSONObject().put("type", "string").put("description", "Clean verbatim answer transcript preserving all spoken items and acronyms as spoken (only fixing audio mishearings, verbal filler, TTS pronunciation, or verified factual errors), or the clean answerTranscript if no change is needed."))
                    .put("questionLocale", JSONObject().put("type", "string").put("description", "Single BCP-47 locale tag ONLY if the entire Question side is in one non-English language for native TTS (e.g. 'es', 'ja', 'fr', 'de'); empty string '' for English or mixed-language sides."))
                    .put("answerLocale", JSONObject().put("type", "string").put("description", "Single BCP-47 locale tag ONLY if the entire Answer side is in one non-English language for native TTS (e.g. 'es', 'ja', 'fr', 'de'); empty string '' for English or mixed-language sides."))
                    .put("questionTtsText", JSONObject().put("type", "string").put("description", "Optional TTS-friendly spoken version of suggestedQuestion ONLY when suggestedQuestion contains raw symbols, operators, shortcuts, or ALL_CAPS_UNDERSCORE identifiers that Android TTS would swallow or mangle (e.g. visual '{ a: b }' -> spoken 'curly a colon b close curly'). Empty string '' for ordinary speakable prose."))
                    .put("answerTtsText", JSONObject().put("type", "string").put("description", "Optional TTS-friendly spoken version of suggestedAnswer ONLY when suggestedAnswer contains raw symbols, operators, shortcuts, or ALL_CAPS_UNDERSCORE identifiers that Android TTS would swallow or mangle (e.g. visual '!!' -> spoken 'Exclamation point, exclamation point.', visual 'string | number' -> spoken 'string pipe number.'). Empty string '' for ordinary speakable prose."))
            )
            .put(
                "required",
                JSONArray()
                    .put("questionTranscript")
                    .put("answerTranscript")
                    .put("isDubious")
                    .put("dubiousReason")
                    .put("suggestedQuestion")
                    .put("suggestedAnswer")
                    .put("questionLocale")
                    .put("answerLocale")
                    .put("questionTtsText")
                    .put("answerTtsText")
            )

        val generationConfig = JSONObject()
            .put("max_output_tokens", 32768)
        if (thinkingLevel in GeminiConfigStore.SUPPORTED_THINKING_LEVELS) {
            generationConfig.put("thinking_level", thinkingLevel)
        }

        val requestBody = JSONObject()
            .put("model", model)
            .put("store", false)
            .put("system_instruction", systemInstruction)
            .put("input", inputArray)
            .put("generation_config", generationConfig)
            .put(
                "response_format",
                JSONObject()
                    .put("type", "text")
                    .put("mime_type", "application/json")
                    .put("schema", schema)
            )

        val url = URL(INTERACTIONS_ENDPOINT)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 30_000
            readTimeout = 120_000
            doOutput = true
            setRequestProperty("x-goog-api-key", apiKey)
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Api-Revision", API_REVISION)
        }

        val payloadBytes = requestBody.toString().toByteArray(Charsets.UTF_8)
        conn.outputStream.use { os ->
            os.write(payloadBytes)
        }

        val status = conn.responseCode
        val responseBody = if (status in 200..299) {
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } else {
            val errText = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "HTTP $status"
            throw IllegalStateException("Gemini API HTTP $status: ${errText.take(300)}")
        }

        val outputText = extractOutputTextFromInteraction(JSONObject(responseBody))
        val parsed = JSONObject(stripMarkdownJsonFences(outputText))

        val parsedSuggestedQ = if (parsed.isNull("suggestedQuestion")) "" else parsed.optString("suggestedQuestion", "").trim()
        val parsedSuggestedA = if (parsed.isNull("suggestedAnswer")) "" else parsed.optString("suggestedAnswer", "").trim()
        val parsedQTts = if (parsed.isNull("questionTtsText")) "" else parsed.optString("questionTtsText", "").trim()
        val parsedATts = if (parsed.isNull("answerTtsText")) "" else parsed.optString("answerTtsText", "").trim()

        return AudioEvalOutcome.Success(
            GeminiNoteEvaluation(
                questionTranscript = if (parsed.isNull("questionTranscript")) "" else parsed.optString("questionTranscript", "").trim(),
                answerTranscript = if (parsed.isNull("answerTranscript")) "" else parsed.optString("answerTranscript", "").trim(),
                isDubious = parsed.optBoolean("isDubious", false),
                dubiousReason = if (parsed.isNull("dubiousReason")) "" else parsed.optString("dubiousReason", "").trim(),
                suggestedQuestion = parsedSuggestedQ,
                suggestedAnswer = parsedSuggestedA,
                questionLocale = NoteLocale.normalize(if (parsed.isNull("questionLocale")) "" else parsed.optString("questionLocale", "")),
                answerLocale = NoteLocale.normalize(if (parsed.isNull("answerLocale")) "" else parsed.optString("answerLocale", "")),
                questionTtsText = NoteTtsText.normalizeOverride(parsedSuggestedQ, parsedQTts),
                answerTtsText = NoteTtsText.normalizeOverride(parsedSuggestedA, parsedATts),
            )
        )
    }

    /**
     * Saves verbatim transcripts and stages suggested rewrites without overwriting approved suggestions.
     * Returns true iff this note newly entered PENDING review status.
     */
    private fun saveEvaluationToDatabase(
        candidate: CandidateNote,
        eval: GeminiNoteEvaluation,
        model: String
    ): Boolean {
        val nowMs = System.currentTimeMillis()
        val values = ContentValues()

        val resolved = resolvePostEvalFields(candidate, eval)
        val qClearedForReRecord = candidate.questionAudioUpdatedAt > 0L &&
            candidate.existingQuestionTranscript.isNullOrBlank() &&
            candidate.existingSuggestedQuestion.isNullOrBlank() &&
            !candidate.useTtsForQuestion
        val aClearedForReRecord = candidate.answerAudioUpdatedAt > 0L &&
            candidate.existingAnswerTranscript.isNullOrBlank() &&
            candidate.existingSuggestedAnswer.isNullOrBlank() &&
            !candidate.useTtsForAnswer
        val qReRecorded = (candidate.aiReviewedAt > 0L && candidate.questionAudioUpdatedAt > candidate.aiReviewedAt) ||
            qClearedForReRecord
        val aReRecorded = (candidate.aiReviewedAt > 0L && candidate.answerAudioUpdatedAt > candidate.aiReviewedAt) ||
            aClearedForReRecord
        val updateQTranscript = !(aReRecorded && !qReRecorded && !candidate.existingQuestionTranscript.isNullOrBlank())
        val updateATranscript = !(qReRecorded && !aReRecorded && !candidate.existingAnswerTranscript.isNullOrBlank())

        if (updateQTranscript && eval.questionTranscript.isNotEmpty()) {
            values.put(AbstractNote.QUESTION_TRANSCRIPT, eval.questionTranscript)
            values.put(AbstractNote.QUESTION_TRANSCRIPT_CONFIDENCE, 1.0f)
            values.put(AbstractNote.QUESTION_TRANSCRIPT_MODEL, model)
            values.put(AbstractNote.QUESTION_TRANSCRIPT_GENERATED_AT, nowMs)
        }

        if (updateATranscript && eval.answerTranscript.isNotEmpty()) {
            values.put(AbstractNote.ANSWER_TRANSCRIPT, eval.answerTranscript)
            values.put(AbstractNote.ANSWER_TRANSCRIPT_CONFIDENCE, 1.0f)
            values.put(AbstractNote.ANSWER_TRANSCRIPT_MODEL, model)
            values.put(AbstractNote.ANSWER_TRANSCRIPT_GENERATED_AT, nowMs)
        }

        values.put(AbstractNote.AI_REVIEWED_AT, nowMs)
        values.put(AbstractNote.AI_REVIEW_MODEL, model)

        val newlyApplied = resolved.newlyApplied
        if (resolved.applyAiFields) {
            values.put(AbstractNote.AI_IS_DUBIOUS, if (eval.isDubious || resolved.newlyApplied) 1 else 0)
            values.put(AbstractNote.AI_DUBIOUS_REASON, eval.dubiousReason)
            if (resolved.updateQuestionFields) {
                values.put(AbstractNote.AI_SUGGESTED_QUESTION, resolved.stagedQuestion)
                values.put(AbstractNote.AI_ORIGINAL_SUGGESTED_QUESTION, resolved.stagedQuestion)
                if (resolved.questionLocale.isNotEmpty()) {
                    values.put(AbstractNote.QUESTION_LOCALE, resolved.questionLocale)
                }
                values.put(AbstractNote.QUESTION_TTS_TEXT, resolved.questionTtsText)
                values.put(AbstractNote.USE_TTS_FOR_QUESTION, if (resolved.useTtsForQuestion) 1 else 0)
            }
            if (resolved.updateAnswerFields) {
                values.put(AbstractNote.AI_SUGGESTED_ANSWER, resolved.stagedAnswer)
                values.put(AbstractNote.AI_ORIGINAL_SUGGESTED_ANSWER, resolved.stagedAnswer)
                if (resolved.answerLocale.isNotEmpty()) {
                    values.put(AbstractNote.ANSWER_LOCALE, resolved.answerLocale)
                }
                values.put(AbstractNote.ANSWER_TTS_TEXT, resolved.answerTtsText)
                values.put(AbstractNote.USE_TTS_FOR_ANSWER, if (resolved.useTtsForAnswer) 1 else 0)
            }
            values.put(AbstractNote.AI_SUGGESTION_STATUS, resolved.newStatus)
        }

        applicationContext.contentResolver.update(
            AbstractNote.CONTENT_URI,
            values,
            "${Note._ID} = ?",
            arrayOf(candidate.id.toString())
        )
        return newlyApplied
    }

    private fun markReviewedSkipped(noteId: Int, model: String) {
        val values = ContentValues().apply {
            put(AbstractNote.AI_REVIEWED_AT, System.currentTimeMillis())
            put(AbstractNote.AI_REVIEW_MODEL, model)
        }
        applicationContext.contentResolver.update(
            AbstractNote.CONTENT_URI,
            values,
            "${Note._ID} = ?",
            arrayOf(noteId.toString())
        )
    }
}
