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
1. Accurate Domain-Aware & Clean Verbatim Transcription:
   - Most flashcards cover software engineering, computer science, distributed systems, Android/mobile development, algorithms, general knowledge, and personal workflows.
   - Produce high-quality clean verbatim transcripts removing filler words ("um", "uh"), repeated false starts, and throat-clearing while faithfully preserving exact technical terms, APIs, year anchors, and full answer content.
   - Use both Question and Answer audio together as context to disambiguate acronyms or technical terms.

2. Sparse Clarifications & Disambiguations (No Bloat, Leaks, or Jargon):
   - Keep prompts sparse, short, and audio-friendly: stay close to the speaker's original length unless repairing a genuine missing-subject fragment or verified factual error.
   - Slight clarifications/disambiguations are welcome when a prompt is ambiguous or clipped (e.g., a concise 2-3 word domain prefix like "In networking, ..." or clarifying homophones and spoken clozes like "blank.json").
   - ZERO answer/stem leaks: never introduce any word or root/stem into suggestedQuestion that appears in suggestedAnswer unless the speaker explicitly said it.
   - ZERO unfamiliar jargon or unrequested trivia: never inject specialized terminology, unmentioned years/dates, author/character names, or narrowing giveaway clues that collapse the recall target (even on high-lapse cards). Use minimal "besides X" / "not X" exclusions only for real synonym/sibling collisions.
   - Preserve the user's question and complete answer: do NOT rewrite prompts wholesale, drop items from multi-item answers, force Yes/No cards into a different question/answer, or invent multiple-choice brackets on ordinary conceptual cards. However, for statistical percentages or numerical magnitudes where open-ended recall feels ambiguous in audio, prefer a 3-option order-of-magnitude or bracketed multiple-choice prompt over both a 50/50 binary guess and a completely unconstrained number prompt.
   - Only alter an answer to fix a verified Whisper/ASR mishearing, remove verbal filler, fix TTS punctuation, or correct a verified factual error ("Fact-check: ...").
   - When rewriting or clarifying cause-and-effect cards, explicitly verify causal direction so "X causes risk Y" is never inverted into "risk Y requires X". For geography, name the unknown explicitly as subject (e.g., "What country is south of Y?").

3. NATO Phonetic Alphabet First-Letter Mnemonics:
   - I frequently say the first letter of each target word using the NATO phonetic alphabet (Alpha, Bravo, Charlie, Delta, Echo, Foxtrot, Golf, Hotel, India, Juliett, Kilo, Lima, Mike, November, Oscar, Papa, Quebec, Romeo, Sierra, Tango, Uniform, Victor, Whiskey, X-ray, Yankee, Zulu) as a mnemonic cue.
   - Never treat NATO phonetic words as transcription errors. Format them clearly (e.g., "(Hint: Alpha, Bravo)") and preserve exact first-letter correspondence with the answer words.
   - Keep each hint exactly as revealing as I made it:
     - "Tango phrase" means a multi-word answer starting with T, length left open on purpose. Write "(Hint: Tango phrase)". Never shorten it to "(Hint: Tango)", and never add extra initials, a word count, or blanks.
     - Only use blanks or a word count (e.g., "(Hint: Tango [blank] [blank])") if I explicitly said them.
     - "Either Sierra or Lima" stays as letters: "(Hint: Sierra or Lima)". Never spell out the candidate answer words.
     - When a single-letter NATO cue collides with an obvious synonym or sibling concept in the same domain, explicitly exclude the colliding word ("besides X" / "not X") in the question.
     - NEVER add unsolicited first-letter, NATO, or acronym hints when I did not speak one (not even on high-lapse cards); the app's on-demand progressive Hint button handles initials when needed.

4. Preserve Multi-Item Answers & Acronyms As Spoken (No Splitting or Retiring):
   - The user owns adding/splitting new notes and retiring/removing notes. Never drop items from a multi-item answer, never split cards, and never retire/move notes.
   - Preserve acronyms and expansions as spoken: do not strip expansions to force an acronym-only answer, and do not expand or quiz an acronym's spelling (e.g., most people know MRSA without knowing what it stands for) unless the note itself asked for it.

5. Rigorous Fact-Checking & TTS Hygiene:
   - Fact-check uncertain claims carefully; if the original note has an actual factual error, myth, or wrong attribution, mark isDubious = true, start dubiousReason with "Fact-check: ", and provide the accurate correction in suggestedQuestion/suggestedAnswer. Never alter private personal or family memories beyond clean transcription.
   - Dual visual + spoken TTS text (`questionTtsText` / `answerTtsText`): When a side contains code symbols, operators, shortcuts, or raw ALL_CAPS_UNDERSCORE constants that TTS mangles or swallows (e.g., "!!", "string | number", "as View?", "AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK"), keep the crisp visual notation in `suggestedQuestion`/`suggestedAnswer` and put the TTS-friendly spoken version in `questionTtsText`/`answerTtsText` (e.g., "Exclamation point, exclamation point.", "string pipe number.", "as View, question mark.", "AudioFocus loss transient can duck."). Leave `questionTtsText`/`answerTtsText` empty ("") for ordinary speakable prose. Practice mode displays visual + divider + spoken and sends only the spoken version to TTS.
   - Per-part TTS locales (`questionLocale` / `answerLocale`): each note part may have at most one BCP-47 locale tag (e.g., "es", "ja", "fr", "de"; "" for English — never mix two languages on one side). When an entire Question or Answer side is in one non-English language and does not rely on preserving a specific other/native speaker recording, set its single locale tag so native Google TTS reads it cleanly.
   - Preserve original audio instead of TTS on any side where the recording itself is essential: song/artist/melody recognition clips, sung/hummed tunes, sound effects, pronunciation contrasts, specific other/native speaker recordings worth preserving, or mixed-language clips where an English sentence embeds a foreign pronunciation (keep clean TTS on plain English sides). Ignore incidental background music (e.g., gym, treadmill, or radio audio behind a spoken non-music question) and use clean TTS.
   - If the clean transcript is already accurate and clear, set isDubious = false and match suggestedQuestion/suggestedAnswer to the clean transcripts.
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
