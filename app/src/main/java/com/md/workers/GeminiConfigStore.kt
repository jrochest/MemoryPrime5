package com.md.workers

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

/**
 * Manages the user's Gemini API key (encrypted at rest via Android Keystore) and
 * configuration for on-device Gemini 4 transcription and flashcard improvement.
 */
object GeminiConfigStore {
    private const val PREFS_FILE = "encrypted_gemini_config_prefs"

    private const val KEY_API_KEY = "gemini_api_key"
    private const val KEY_MODEL = "gemini_model"
    private const val KEY_THINKING_LEVEL = "gemini_thinking_level"
    private const val KEY_DAILY_CAP = "gemini_daily_cap"
    private const val KEY_AUTO_BACKGROUND = "gemini_auto_background"
    private const val KEY_IMPROVEMENT_CHIME_ENABLED = "gemini_improvement_chime_enabled"
    private const val KEY_CUSTOM_RULES = "gemini_custom_rules"
    private const val KEY_LAST_EPOCH_DAY = "gemini_last_epoch_day"
    private const val KEY_PROCESSED_TODAY = "gemini_processed_today"

    const val DEFAULT_MODEL = "gemini-3.8-flash"
    const val DEFAULT_THINKING_LEVEL = "low"
    const val DEFAULT_DAILY_CAP = 25

    const val PERIODIC_WORK_NAME = "GeminiAutoBackgroundWork"
    const val MANUAL_WORK_NAME = "GeminiManualBatchWork"

    val SUPPORTED_MODELS = listOf(
        "gemini-3.8-flash",
        "gemini-4-argon",
        "gemini-4-hydrogen",
        "gemini-4-neon",
        "gemini-4-carbon"
    )

    val SUPPORTED_THINKING_LEVELS = listOf("low", "medium", "high")
    val SUPPORTED_DAILY_CAPS = listOf(5, 10, 25, 50, 100)

    val DEFAULT_RULES = """
1. Accurate Domain-Aware & Audio-First Transcription:
   - Most flashcards cover software engineering, computer science, distributed systems, Android/mobile development, algorithms, general knowledge, and personal workflows.
   - Produce clean transcripts removing filler words ("um", "uh") and verbal stumbles while preserving exact technical terms, APIs, year anchors, and meaning.
   - Use both Question and Answer audio together as context to disambiguate acronyms or technical terms.
   - Front-load the domain/language in the first few words of rewritten questions and keep questions crisp (ideally <= 18 spoken words) for fast audio/TTS playback.

2. NATO Phonetic Alphabet First-Letter Mnemonics:
   - I frequently say the first letter of each target word using the NATO phonetic alphabet (Alpha, Bravo, Charlie, Delta, Echo, Foxtrot, Golf, Hotel, India, Juliett, Kilo, Lima, Mike, November, Oscar, Papa, Quebec, Romeo, Sierra, Tango, Uniform, Victor, Whiskey, X-ray, Yankee, Zulu) as a mnemonic cue.
   - Never treat NATO phonetic words as transcription errors. Format them clearly (e.g., "(Hint: Alpha, Bravo)") and preserve them in any suggested rewrite so the initials still match the answer words.
   - Keep each hint exactly as revealing as I made it:
     - "Tango phrase" means a multi-word answer starting with T, length left open on purpose. Write "(Hint: Tango phrase)". Never shorten it to "(Hint: Tango)", and never add the other initials, a word count, or blanks.
     - Only use blanks or a word count (e.g., "(Hint: Tango [blank] [blank])") if I explicitly said them.
     - "Either Sierra or Lima" stays as letters: "(Hint: Sierra or Lima)". Never spell out the candidate answer words.
     - If I gave every initial, keep all of them. Do not over-cue unambiguous questions with unnecessary new letter hints.

3. Focused, Active-Recall Questions & Concise Answers (1-2 Items Max):
   - Each question should target ONE specific, unambiguous answer (1 concept or at most 2 tightly paired items; never a list of 3-5+ items).
   - Prefer active recall ("what/how/which" or explicit contrast against confusable siblings) over weak Yes/No or True/False prompts.
   - For statistical percentages or numerical magnitudes where open-ended recall feels ambiguous in audio, prefer a 3-option order-of-magnitude multiple-choice prompt over both a 50/50 binary guess and an unconstrained number prompt.
   - When rewriting cause-and-effect cards, explicitly verify causal direction so "X causes risk Y" is never inverted into "risk Y requires X".
   - If a note lists 3+ items, is vague, has sibling interference, or has garbled audio, mark isDubious = true, explain why in dubiousReason, and propose a crisp suggestedQuestion and suggestedAnswer.

4. Acronyms — Answer with the Acronym & Only Expand When Needed:
   - When a concept is commonly known by a standard acronym (e.g., RBAC, CIDR, ACID), answer with JUST the acronym, not the spelled-out expansion plus the acronym.
   - Keep "recall the acronym for concept X" separate from "what does acronym X stand for?". Disambiguate the question with concise domain context and, if multiple acronyms could match, a clarifying hint like "(Hint: Alpha acronym)" or "(Hint: 4-letter Alpha acronym)".
   - Only suggest a separate "What does <ACRONYM> stand for?" expansion card when the original note explicitly asks to understand/spell out the acronym or when memorizing the full expansion is genuinely necessary; do NOT suggest expansion cards for routine acronyms where just saying the acronym is enough.

5. Sharpening Phrasing for Fast TTS Playback:
   - If there is a cleaner, more concise, or more accurate way to phrase a concept for fast spaced-repetition TTS playback, mark isDubious = true and provide the improved suggestedQuestion and suggestedAnswer.
   - Avoid raw ALL_CAPS_UNDERSCORE constants or punctuation that TTS mangles/swallows; spell out spoken symbols cleanly (e.g., "string pipe number.", "as View, question mark.").
   - Preserve original audio instead of TTS only when the sound itself is essential (song/artist/melody recognition clips, sung/hummed tunes, sound effects, pronunciation contrasts, or native foreign-language clips). Ignore incidental background music (e.g., gym, treadmill, or radio audio behind a spoken non-music question) and use clean TTS.
   - If the original card is already concise, clear, and atomic (1-2 items), set isDubious = false and set suggestedQuestion/suggestedAnswer to match the clean transcripts.

6. On-Demand Subtle Hints (separate `hint` field):
   - Populate a short, subtle retrieval hint (4-12 spoken words) in the separate `hint` field by default so it jogs tip-of-the-tongue memory when tapped WITHOUT containing any non-stopword or stem from suggestedAnswer, and complementing (never repeating) any in-question NATO cue. Leave blank only for strict 50/50 binary prompts or private numeric IDs.
   - Keep on-demand subtle hints separate from in-question disambiguation (clarifying context, contrast, or initialisms/mnemonics like SOHCAHTOA needed to make an ambiguous question unambiguous).
""".trimIndent()

    @Volatile
    private var cachedPrefs: SharedPreferences? = null

    // Opening Keystore-backed prefs is slow (tens to hundreds of ms), and some callers
    // (the practice-mode chime check) run on the main thread, so open them once.
    private fun prefs(context: Context): SharedPreferences {
        cachedPrefs?.let { return it }
        synchronized(this) {
            cachedPrefs?.let { return it }
            val masterKey = MasterKey.Builder(context.applicationContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            val created = EncryptedSharedPreferences.create(
                context.applicationContext,
                PREFS_FILE,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            cachedPrefs = created
            return created
        }
    }

    private fun currentEpochDay(): Long = System.currentTimeMillis() / 86_400_000L

    fun getApiKey(context: Context): String? {
        return try {
            prefs(context).getString(KEY_API_KEY, null)?.trim()?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    fun setApiKey(context: Context, apiKey: String): Boolean {
        return try {
            prefs(context).edit().putString(KEY_API_KEY, apiKey.trim()).apply()
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun clearApiKey(context: Context) {
        try {
            prefs(context).edit().remove(KEY_API_KEY).apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun isApiKeySet(context: Context): Boolean = getApiKey(context) != null

    fun getModel(context: Context): String {
        return try {
            prefs(context).getString(KEY_MODEL, DEFAULT_MODEL) ?: DEFAULT_MODEL
        } catch (e: Exception) {
            DEFAULT_MODEL
        }
    }

    fun setModel(context: Context, model: String) {
        try {
            prefs(context).edit().putString(KEY_MODEL, model).apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun getThinkingLevel(context: Context): String {
        return try {
            prefs(context).getString(KEY_THINKING_LEVEL, DEFAULT_THINKING_LEVEL) ?: DEFAULT_THINKING_LEVEL
        } catch (e: Exception) {
            DEFAULT_THINKING_LEVEL
        }
    }

    fun setThinkingLevel(context: Context, level: String) {
        try {
            prefs(context).edit().putString(KEY_THINKING_LEVEL, level).apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun getDailyCap(context: Context): Int {
        return try {
            prefs(context).getInt(KEY_DAILY_CAP, DEFAULT_DAILY_CAP)
        } catch (e: Exception) {
            DEFAULT_DAILY_CAP
        }
    }

    fun setDailyCap(context: Context, cap: Int) {
        try {
            prefs(context).edit().putInt(KEY_DAILY_CAP, cap).apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun isAutoBackgroundEnabled(context: Context): Boolean {
        return try {
            prefs(context).getBoolean(KEY_AUTO_BACKGROUND, false)
        } catch (e: Exception) {
            false
        }
    }

    fun setAutoBackgroundEnabled(context: Context, enabled: Boolean) {
        try {
            prefs(context).edit().putBoolean(KEY_AUTO_BACKGROUND, enabled).apply()
            syncPeriodicWorkSchedule(context, enabled)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun isImprovementChimeEnabled(context: Context): Boolean {
        return try {
            prefs(context).getBoolean(KEY_IMPROVEMENT_CHIME_ENABLED, true)
        } catch (e: Exception) {
            true
        }
    }

    fun setImprovementChimeEnabled(context: Context, enabled: Boolean) {
        try {
            prefs(context).edit().putBoolean(KEY_IMPROVEMENT_CHIME_ENABLED, enabled).apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun getRules(context: Context): String {
        return try {
            prefs(context).getString(KEY_CUSTOM_RULES, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_RULES
        } catch (e: Exception) {
            DEFAULT_RULES
        }
    }

    fun setRules(context: Context, rules: String) {
        try {
            prefs(context).edit().putString(KEY_CUSTOM_RULES, rules.trim()).apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun resetRulesToDefault(context: Context) {
        try {
            prefs(context).edit().remove(KEY_CUSTOM_RULES).apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    @Synchronized
    fun getProcessedToday(context: Context): Int {
        return try {
            val p = prefs(context)
            val today = currentEpochDay()
            val storedDay = p.getLong(KEY_LAST_EPOCH_DAY, -1L)
            if (storedDay != today) {
                p.edit()
                    .putLong(KEY_LAST_EPOCH_DAY, today)
                    .putInt(KEY_PROCESSED_TODAY, 0)
                    .apply()
                0
            } else {
                p.getInt(KEY_PROCESSED_TODAY, 0)
            }
        } catch (e: Exception) {
            0
        }
    }

    @Synchronized
    fun getRemainingDailyQuota(context: Context): Int {
        val cap = getDailyCap(context)
        val used = getProcessedToday(context)
        return (cap - used).coerceAtLeast(0)
    }

    @Synchronized
    fun recordNoteProcessed(context: Context) {
        try {
            val current = getProcessedToday(context)
            prefs(context).edit()
                .putLong(KEY_LAST_EPOCH_DAY, currentEpochDay())
                .putInt(KEY_PROCESSED_TODAY, current + 1)
                .apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    @Synchronized
    fun resetProcessedToday(context: Context) {
        try {
            prefs(context).edit()
                .putLong(KEY_LAST_EPOCH_DAY, currentEpochDay())
                .putInt(KEY_PROCESSED_TODAY, 0)
                .apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun syncPeriodicWorkSchedule(context: Context, enabled: Boolean = isAutoBackgroundEnabled(context)) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        if (enabled && isApiKeySet(context)) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresCharging(true)
                .build()
            val request = PeriodicWorkRequestBuilder<GeminiNoteWorker>(12, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            workManager.enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        } else {
            workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
        }
    }

    fun enqueueImmediateBatch(
        context: Context,
        batchLimit: Int = getDailyCap(context),
        ignoreDailyCap: Boolean = false
    ) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        val input = workDataOf(
            GeminiNoteWorker.KEY_BATCH_LIMIT to batchLimit,
            GeminiNoteWorker.KEY_IGNORE_DAILY_CAP to ignoreDailyCap
        )
        val request = OneTimeWorkRequestBuilder<GeminiNoteWorker>()
            .setInputData(input)
            .build()
        workManager.enqueueUniqueWork(
            MANUAL_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }
}
