package com.md.modesetters

import android.content.Context
import java.util.concurrent.ConcurrentHashMap

enum class TtsSpeakResult {
    COMPLETED,
    INTERRUPTED,
    UNAVAILABLE_OR_ERROR,
}

object TtsSpeaker {
    internal const val DEFAULT_SPEECH_RATE = 1.2f
    internal const val SPEED_UP_SPEECH_RATE = 1.68f

    internal fun speechRateFor(speedUp: Boolean): Float =
        if (speedUp) SPEED_UP_SPEECH_RATE else DEFAULT_SPEECH_RATE

    @Volatile
    private var pool: TtsLocalePool? = null

    // Fallback test callback map used only if setup() hasn't initialized a pool yet.
    private val preSetupPendingCallbacks = ConcurrentHashMap<String, (TtsSpeakResult) -> Unit>()

    fun setup(context: Context) {
        val existing = pool
        if (existing != null) {
            existing.warmDefault()
            return
        }
        synchronized(this) {
            if (pool == null) {
                pool = TtsLocalePool.forAndroidContext(context.applicationContext).also {
                    it.warmDefault()
                }
            } else {
                pool?.warmDefault()
            }
        }
    }

    private val errors = mutableSetOf<String>()

    @JvmStatic
    fun error(message: String) {
        println(message)
        if (errors.contains(message)) return
        errors.add(message)

        speak("Error: $message")
    }

    @JvmStatic
    @JvmOverloads
    fun speak(message: String, lowVolume: Boolean = false) {
        pool?.speakAnnouncement(message, lowVolume)
    }

    /** Returns true while a fire-and-forget announcement (e.g. menu tap TTS) is still speaking. */
    fun isSpeakingAnnouncement(): Boolean = pool?.isSpeakingAnnouncement() == true

    /**
     * Suspends briefly until any currently speaking fire-and-forget announcement completes
     * (bounded by [maxWaitMs]), so card playback doesn't cut off short menu confirmations.
     */
    suspend fun awaitActiveAnnouncement(maxWaitMs: Long = 2_500L) {
        pool?.awaitActiveAnnouncement(maxWaitMs)
    }

    /**
     * Speaks [message] via on-device Android TextToSpeech using the appropriate locale slot
     * (warm English default, lazy sticky Spanish backup, or lazy ephemeral 3rd locale) and
     * suspends until the utterance finishes, distinguishing clean completion from interruption
     * (e.g. by a menu click announcement) vs. TTS unavailability/error.
     */
    suspend fun speakAndAwaitCompletionResult(
        message: String,
        speedUp: Boolean = false,
        localeTag: String? = null,
    ): TtsSpeakResult {
        val activePool = pool ?: return TtsSpeakResult.UNAVAILABLE_OR_ERROR
        return activePool.speakAndAwaitCompletionResult(
            message = message,
            speedUp = speedUp,
            localeTag = localeTag,
        )
    }

    /**
     * Speaks [message] via on-device Android TextToSpeech and suspends until the utterance finishes.
     * Returns true if spoken to completion, or false if TTS is unavailable, errored, or interrupted.
     */
    suspend fun speakAndAwaitCompletion(
        message: String,
        speedUp: Boolean = false,
        localeTag: String? = null,
    ): Boolean {
        return speakAndAwaitCompletionResult(message, speedUp, localeTag) == TtsSpeakResult.COMPLETED
    }

    fun stop() {
        pool?.stopAll()
        for (utteranceId in preSetupPendingCallbacks.keys.toList()) {
            preSetupPendingCallbacks.remove(utteranceId)?.invoke(TtsSpeakResult.INTERRUPTED)
        }
    }

    /** Releases the ephemeral 3rd-locale TTS engine while keeping English & Spanish backup warm. */
    fun releaseEphemeralEngine() {
        pool?.releaseEphemeral()
    }

    internal fun registerPendingCallbackForTest(
        utteranceId: String,
        callback: (TtsSpeakResult) -> Unit,
    ) {
        val activePool = pool
        if (activePool != null) {
            activePool.registerPendingCallbackForTest(utteranceId, callback)
        } else {
            preSetupPendingCallbacks[utteranceId] = callback
        }
    }

    internal fun pendingCallbackCountForTest(): Int {
        return (pool?.pendingCallbackCountForTest() ?: 0) + preSetupPendingCallbacks.size
    }
}
