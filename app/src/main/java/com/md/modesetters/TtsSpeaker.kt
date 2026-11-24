package com.md.modesetters

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeech.QUEUE_FLUSH
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

enum class TtsSpeakResult {
    COMPLETED,
    INTERRUPTED,
    UNAVAILABLE_OR_ERROR,
}

object TtsSpeaker : TextToSpeech.OnInitListener {
    internal const val DEFAULT_SPEECH_RATE = 1.2f
    internal const val SPEED_UP_SPEECH_RATE = 1.68f

    internal fun speechRateFor(speedUp: Boolean): Float =
        if (speedUp) SPEED_UP_SPEECH_RATE else DEFAULT_SPEECH_RATE

    private var tts: TextToSpeech? = null
    private var statusResult: Int? = null
    private val utteranceCounter = AtomicLong(0L)
    private val pendingCallbacks = ConcurrentHashMap<String, (TtsSpeakResult) -> Unit>()
    private val currentUtteranceId = AtomicReference<String?>(null)
    private val activeAnnouncement = AtomicReference<Pair<String, CompletableDeferred<Unit>>?>(null)

    fun setup(context: Context) {
        tts = TextToSpeech(context, this)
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
        val engine = tts ?: return
        if (statusResult != TextToSpeech.SUCCESS) return

        val params = Bundle()
        if (lowVolume) {
            params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 0.05f)
        }

        val utteranceId = "tts_fire_and_forget_${utteranceCounter.incrementAndGet()}"
        val deferred = CompletableDeferred<Unit>()
        activeAnnouncement.getAndSet(utteranceId to deferred)?.second?.complete(Unit)
        currentUtteranceId.set(utteranceId)

        engine.setSpeechRate(DEFAULT_SPEECH_RATE)
        val code = engine.speak(message, QUEUE_FLUSH, params, utteranceId)
        if (code != TextToSpeech.SUCCESS) {
            deferred.complete(Unit)
            activeAnnouncement.compareAndSet(utteranceId to deferred, null)
            currentUtteranceId.compareAndSet(utteranceId, null)
        }
    }

    /** Returns true while a fire-and-forget announcement (e.g. menu tap TTS) is still speaking. */
    fun isSpeakingAnnouncement(): Boolean = activeAnnouncement.get()?.second?.isActive == true

    /**
     * Suspends briefly until any currently speaking fire-and-forget announcement completes
     * (bounded by [maxWaitMs]), so card playback doesn't cut off short menu confirmations.
     */
    suspend fun awaitActiveAnnouncement(maxWaitMs: Long = 2_500L) {
        val current = activeAnnouncement.get() ?: return
        if (!current.second.isActive) return
        val completed = withTimeoutOrNull(maxWaitMs) {
            current.second.await()
            true
        }
        if (completed == null) {
            current.second.complete(Unit)
            activeAnnouncement.compareAndSet(current, null)
        }
    }

    /**
     * Speaks [message] via on-device Android TextToSpeech and suspends until the utterance finishes,
     * distinguishing clean completion from interruption (e.g. by a menu click announcement) vs.
     * TTS unavailability/error.
     */
    suspend fun speakAndAwaitCompletionResult(
        message: String,
        speedUp: Boolean = false
    ): TtsSpeakResult {
        val engine = tts ?: return TtsSpeakResult.UNAVAILABLE_OR_ERROR
        if (statusResult != TextToSpeech.SUCCESS || message.isBlank()) {
            return TtsSpeakResult.UNAVAILABLE_OR_ERROR
        }

        val utteranceId = "tts_await_${utteranceCounter.incrementAndGet()}"
        // Estimate a generous timeout based on character count (at least 15s, up to 90s).
        val timeoutMs = (message.length * 120L).coerceIn(15_000L, 90_000L)

        val result = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<TtsSpeakResult> { cont ->
                pendingCallbacks[utteranceId] = { res ->
                    if (cont.isActive) cont.resume(res)
                }
                cont.invokeOnCancellation {
                    pendingCallbacks.remove(utteranceId)
                    // Only stop the TTS engine if this utterance is still the active one;
                    // otherwise a newer menu confirmation (e.g. "bad", "marked") is playing.
                    if (currentUtteranceId.compareAndSet(utteranceId, null)) {
                        try {
                            engine.stop()
                        } catch (_: Exception) {
                        }
                    }
                }
                try {
                    currentUtteranceId.set(utteranceId)
                    engine.setSpeechRate(speechRateFor(speedUp))
                    val code = engine.speak(message, QUEUE_FLUSH, Bundle(), utteranceId)
                    if (code == TextToSpeech.ERROR) {
                        pendingCallbacks.remove(utteranceId)
                        currentUtteranceId.compareAndSet(utteranceId, null)
                        if (cont.isActive) cont.resume(TtsSpeakResult.UNAVAILABLE_OR_ERROR)
                    }
                } catch (e: Exception) {
                    pendingCallbacks.remove(utteranceId)
                    currentUtteranceId.compareAndSet(utteranceId, null)
                    if (cont.isActive) cont.resume(TtsSpeakResult.UNAVAILABLE_OR_ERROR)
                }
            }
        }
        pendingCallbacks.remove(utteranceId)
        currentUtteranceId.compareAndSet(utteranceId, null)
        return result ?: TtsSpeakResult.UNAVAILABLE_OR_ERROR
    }

    /**
     * Speaks [message] via on-device Android TextToSpeech and suspends until the utterance finishes.
     * Returns true if spoken to completion, or false if TTS is unavailable, errored, or interrupted.
     */
    suspend fun speakAndAwaitCompletion(message: String, speedUp: Boolean = false): Boolean {
        return speakAndAwaitCompletionResult(message, speedUp) == TtsSpeakResult.COMPLETED
    }

    fun stop() {
        currentUtteranceId.set(null)
        activeAnnouncement.getAndSet(null)?.second?.complete(Unit)
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        drainPendingCallbacks(TtsSpeakResult.INTERRUPTED)
    }

    internal fun drainPendingCallbacks(result: TtsSpeakResult) {
        for (utteranceId in pendingCallbacks.keys.toList()) {
            pendingCallbacks.remove(utteranceId)?.invoke(result)
        }
    }

    internal fun registerPendingCallbackForTest(
        utteranceId: String,
        callback: (TtsSpeakResult) -> Unit,
    ) {
        pendingCallbacks[utteranceId] = callback
    }

    internal fun pendingCallbackCountForTest(): Int = pendingCallbacks.size

    private fun finishAnnouncementIfMatches(utteranceId: String?) {
        if (utteranceId == null) return
        val active = activeAnnouncement.get()
        if (active != null && active.first == utteranceId) {
            active.second.complete(Unit)
            activeAnnouncement.compareAndSet(active, null)
        }
    }

    override fun onInit(status: Int) {
        statusResult = status
        if (status == TextToSpeech.SUCCESS) {
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}

                override fun onDone(utteranceId: String?) {
                    if (utteranceId != null) {
                        currentUtteranceId.compareAndSet(utteranceId, null)
                        finishAnnouncementIfMatches(utteranceId)
                        pendingCallbacks.remove(utteranceId)?.invoke(TtsSpeakResult.COMPLETED)
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId != null) {
                        currentUtteranceId.compareAndSet(utteranceId, null)
                        finishAnnouncementIfMatches(utteranceId)
                        pendingCallbacks.remove(utteranceId)?.invoke(TtsSpeakResult.UNAVAILABLE_OR_ERROR)
                    }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    if (utteranceId != null) {
                        currentUtteranceId.compareAndSet(utteranceId, null)
                        finishAnnouncementIfMatches(utteranceId)
                        pendingCallbacks.remove(utteranceId)?.invoke(TtsSpeakResult.UNAVAILABLE_OR_ERROR)
                    }
                }

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    if (utteranceId != null) {
                        currentUtteranceId.compareAndSet(utteranceId, null)
                        finishAnnouncementIfMatches(utteranceId)
                        pendingCallbacks.remove(utteranceId)?.invoke(TtsSpeakResult.INTERRUPTED)
                    }
                }
            })
        }
    }
}
