package com.md.modesetters

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeech.QUEUE_FLUSH
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

internal interface TtsEngineListener {
    fun onStart(utteranceId: String)
    fun onDone(utteranceId: String)
    fun onError(utteranceId: String)
    fun onStop(utteranceId: String, interrupted: Boolean)
}

internal interface TtsEngineHandle {
    val isReady: Boolean
    suspend fun awaitReady(timeoutMs: Long): Boolean
    fun availableLocales(): Set<Locale>?
    fun setLanguage(locale: Locale): Int
    fun setSpeechRate(rate: Float)
    fun speak(text: String, queueMode: Int, params: Bundle?, utteranceId: String): Int
    fun stop()
    fun shutdown()
}

internal typealias TtsEngineFactory = (slot: TtsSlotKind, listener: TtsEngineListener) -> TtsEngineHandle

private class AndroidTtsEngineHandle(
    private val appContext: Context,
    private val listener: TtsEngineListener,
) : TtsEngineHandle {
    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var ready: Boolean = false

    private val initDeferred = CompletableDeferred<Boolean>()

    override val isReady: Boolean
        get() = ready

    fun start() {
        val created = TextToSpeech(appContext) { status ->
            val ok = status == TextToSpeech.SUCCESS
            ready = ok
            if (ok) {
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        if (utteranceId != null) listener.onStart(utteranceId)
                    }

                    override fun onDone(utteranceId: String?) {
                        if (utteranceId != null) listener.onDone(utteranceId)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (utteranceId != null) listener.onError(utteranceId)
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        if (utteranceId != null) listener.onError(utteranceId)
                    }

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        if (utteranceId != null) listener.onStop(utteranceId, interrupted)
                    }
                })
            }
            initDeferred.complete(ok)
        }
        tts = created
        // If onInit somehow fired synchronously before assignment, attach listener now.
        if (ready) {
            created.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    if (utteranceId != null) listener.onStart(utteranceId)
                }

                override fun onDone(utteranceId: String?) {
                    if (utteranceId != null) listener.onDone(utteranceId)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId != null) listener.onError(utteranceId)
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    if (utteranceId != null) listener.onError(utteranceId)
                }

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    if (utteranceId != null) listener.onStop(utteranceId, interrupted)
                }
            })
        }
    }

    override suspend fun awaitReady(timeoutMs: Long): Boolean {
        if (ready) return true
        return withTimeoutOrNull(timeoutMs) { initDeferred.await() } == true
    }

    override fun availableLocales(): Set<Locale>? {
        return try {
            tts?.availableLanguages
        } catch (_: Exception) {
            null
        }
    }

    override fun setLanguage(locale: Locale): Int {
        return try {
            tts?.setLanguage(locale) ?: TextToSpeech.LANG_NOT_SUPPORTED
        } catch (_: Exception) {
            TextToSpeech.LANG_NOT_SUPPORTED
        }
    }

    override fun setSpeechRate(rate: Float) {
        try {
            tts?.setSpeechRate(rate)
        } catch (_: Exception) {
        }
    }

    override fun speak(text: String, queueMode: Int, params: Bundle?, utteranceId: String): Int {
        return try {
            tts?.speak(text, queueMode, params, utteranceId) ?: TextToSpeech.ERROR
        } catch (_: Exception) {
            TextToSpeech.ERROR
        }
    }

    override fun stop() {
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
    }

    override fun shutdown() {
        ready = false
        initDeferred.complete(false)
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
    }
}

/**
 * Manages the baked-in 3-slot multi-locale TTS pool:
 * 1. [TtsSlotKind.DEFAULT] — English/device locale, eagerly warmed at app startup.
 * 2. [TtsSlotKind.SPANISH] — Sticky lazy backup engine for Spanish (`es` / `es-*`), loaded on first
 *    Spanish note part and kept resident for fast subsequent playback.
 * 3. [TtsSlotKind.EPHEMERAL] — Single lazy slot for any other locale (`ja`, `fr`, `de`, ...),
 *    automatically shut down when replaced by another locale, after [ephemeralIdleTimeoutMs] of
 *    inactivity, or when [releaseEphemeral] is called (e.g. on Activity stop).
 */
internal class TtsLocalePool(
    private val engineFactory: TtsEngineFactory,
    private val initTimeoutMs: Long = DEFAULT_INIT_TIMEOUT_MS,
    private val ephemeralIdleTimeoutMs: Long = DEFAULT_EPHEMERAL_IDLE_TIMEOUT_MS,
    idleDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    companion object {
        private const val TAG = "TtsLocalePool"
        const val DEFAULT_INIT_TIMEOUT_MS = 5_000L
        const val DEFAULT_EPHEMERAL_IDLE_TIMEOUT_MS = 60_000L

        fun forAndroidContext(context: Context): TtsLocalePool {
            val appContext = context.applicationContext
            return TtsLocalePool(
                engineFactory = { _, listener ->
                    AndroidTtsEngineHandle(appContext, listener).also { it.start() }
                }
            )
        }
    }

    private class SlotHolder(
        val slot: TtsSlotKind,
        val engine: TtsEngineHandle,
        @Volatile var configuredTag: String? = null,
        @Volatile var languageSupported: Boolean = false,
    )

    private val slotMutex = Mutex()
    private val idleScope = CoroutineScope(SupervisorJob() + idleDispatcher)

    @Volatile
    private var defaultHolder: SlotHolder? = null

    @Volatile
    private var spanishHolder: SlotHolder? = null

    private val ephemeralHolderRef = AtomicReference<SlotHolder?>(null)

    @Volatile
    private var ephemeralIdleJob: Job? = null

    private val ephemeralInUseCount = AtomicInteger(0)

    private val utteranceCounter = AtomicLong(0L)
    private val pendingCallbacks = ConcurrentHashMap<String, (TtsSpeakResult) -> Unit>()
    private val currentUtteranceId = AtomicReference<String?>(null)
    private val activeAnnouncement = AtomicReference<Pair<String, CompletableDeferred<Unit>>?>(null)

    private val sharedListener = object : TtsEngineListener {
        override fun onStart(utteranceId: String) {}

        override fun onDone(utteranceId: String) {
            currentUtteranceId.compareAndSet(utteranceId, null)
            finishAnnouncementIfMatches(utteranceId)
            pendingCallbacks.remove(utteranceId)?.invoke(TtsSpeakResult.COMPLETED)
        }

        override fun onError(utteranceId: String) {
            currentUtteranceId.compareAndSet(utteranceId, null)
            finishAnnouncementIfMatches(utteranceId)
            pendingCallbacks.remove(utteranceId)?.invoke(TtsSpeakResult.UNAVAILABLE_OR_ERROR)
        }

        override fun onStop(utteranceId: String, interrupted: Boolean) {
            currentUtteranceId.compareAndSet(utteranceId, null)
            finishAnnouncementIfMatches(utteranceId)
            pendingCallbacks.remove(utteranceId)?.invoke(TtsSpeakResult.INTERRUPTED)
        }
    }

    /** Eagerly warms Slot 1 (Default English/device TTS). Idempotent. */
    fun warmDefault() {
        if (defaultHolder == null) {
            synchronized(this) {
                if (defaultHolder == null) {
                    defaultHolder = SlotHolder(
                        slot = TtsSlotKind.DEFAULT,
                        engine = engineFactory(TtsSlotKind.DEFAULT, sharedListener),
                        configuredTag = "",
                        languageSupported = true,
                    )
                }
            }
        }
    }

    /** Fire-and-forget UI announcement on the Default (English) slot. */
    fun speakAnnouncement(message: String, lowVolume: Boolean = false) {
        val holder = defaultHolder ?: return
        if (!holder.engine.isReady || message.isBlank()) return

        val params = if (lowVolume) {
            Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 0.05f) }
        } else {
            null
        }

        val utteranceId = "tts_fire_and_forget_${utteranceCounter.incrementAndGet()}"
        val deferred = CompletableDeferred<Unit>()
        activeAnnouncement.getAndSet(utteranceId to deferred)?.second?.complete(Unit)

        // Stop any foreign-locale card playback before announcing on Default so engines never overlap.
        val previousUtterance = currentUtteranceId.getAndSet(utteranceId)
        stopOtherSlots(except = TtsSlotKind.DEFAULT)
        if (previousUtterance != null && previousUtterance != utteranceId) {
            pendingCallbacks.remove(previousUtterance)?.invoke(TtsSpeakResult.INTERRUPTED)
        }

        holder.engine.setSpeechRate(TtsSpeaker.DEFAULT_SPEECH_RATE)
        val code = holder.engine.speak(message, QUEUE_FLUSH, params, utteranceId)
        if (code != TextToSpeech.SUCCESS) {
            deferred.complete(Unit)
            activeAnnouncement.compareAndSet(utteranceId to deferred, null)
            currentUtteranceId.compareAndSet(utteranceId, null)
        }
    }

    fun isSpeakingAnnouncement(): Boolean = activeAnnouncement.get()?.second?.isActive == true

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
     * Speaks [message] on the appropriate slot for [localeTag] (Default English, lazy sticky
     * Spanish, or lazy ephemeral 3rd locale) and suspends until finished or interrupted.
     */
    suspend fun speakAndAwaitCompletionResult(
        message: String,
        speedUp: Boolean = false,
        localeTag: String? = null,
    ): TtsSpeakResult {
        if (message.isBlank()) return TtsSpeakResult.UNAVAILABLE_OR_ERROR

        val normalizedTag = NoteLocale.normalize(localeTag)
        val requestedSlot = NoteLocale.slotFor(normalizedTag)
        val usingEphemeral = requestedSlot == TtsSlotKind.EPHEMERAL

        if (usingEphemeral) {
            ephemeralIdleJob?.cancel()
            ephemeralIdleJob = null
            ephemeralInUseCount.incrementAndGet()
        }

        try {
            val targetHolder = resolveHolderFor(normalizedTag, requestedSlot)
                ?: return TtsSpeakResult.UNAVAILABLE_OR_ERROR
            return speakOnHolder(targetHolder, message, speedUp)
        } finally {
            if (usingEphemeral) {
                val remaining = ephemeralInUseCount.decrementAndGet().coerceAtLeast(0)
                if (remaining == 0 && ephemeralHolderRef.get() != null) {
                    scheduleEphemeralIdleShutdown()
                }
            }
        }
    }

    private suspend fun resolveHolderFor(
        normalizedTag: String,
        requestedSlot: TtsSlotKind,
    ): SlotHolder? {
        return when (requestedSlot) {
            TtsSlotKind.DEFAULT -> awaitReadyDefaultHolder()
            TtsSlotKind.SPANISH -> resolveSpanishHolder(normalizedTag) ?: awaitReadyDefaultHolder()
            TtsSlotKind.EPHEMERAL -> resolveEphemeralHolder(normalizedTag) ?: awaitReadyDefaultHolder()
        }
    }

    private suspend fun awaitReadyDefaultHolder(): SlotHolder? {
        val holder = defaultHolder ?: return null
        return if (holder.engine.awaitReady(initTimeoutMs)) holder else null
    }

    private suspend fun resolveSpanishHolder(normalizedTag: String): SlotHolder? {
        val holder = slotMutex.withLock {
            val existing = spanishHolder
            if (existing != null) {
                existing
            } else {
                val created = SlotHolder(
                    slot = TtsSlotKind.SPANISH,
                    engine = engineFactory(TtsSlotKind.SPANISH, sharedListener),
                )
                spanishHolder = created
                created
            }
        }

        val ready = holder.engine.awaitReady(initTimeoutMs)
        return slotMutex.withLock {
            if (!ready) {
                if (spanishHolder === holder) {
                    spanishHolder = null
                    holder.engine.shutdown()
                }
                safeLogWarn("Spanish TTS engine failed to initialize; falling back to default TTS.")
                return@withLock null
            }
            if (holder.configuredTag != normalizedTag || !holder.languageSupported) {
                val ok = configureLanguage(holder.engine, normalizedTag)
                holder.configuredTag = normalizedTag
                holder.languageSupported = ok
                if (!ok) {
                    safeLogWarn("Spanish locale '$normalizedTag' unavailable on device; falling back to default TTS.")
                }
            }
            if (holder.languageSupported) holder else null
        }
    }

    private suspend fun resolveEphemeralHolder(normalizedTag: String): SlotHolder? {
        val holder = slotMutex.withLock {
            ephemeralIdleJob?.cancel()
            ephemeralIdleJob = null
            val existing = ephemeralHolderRef.get()
            if (existing != null && existing.configuredTag == normalizedTag && existing.languageSupported && existing.engine.isReady) {
                return@withLock existing
            }
            if (existing != null && existing.configuredTag != null && existing.configuredTag != normalizedTag) {
                // Swap out the previous ephemeral locale cleanly so at most one 3rd engine lives at a time.
                if (ephemeralHolderRef.compareAndSet(existing, null)) {
                    existing.engine.shutdown()
                }
            }
            val current = ephemeralHolderRef.get()
            if (current != null && (current.configuredTag == null || current.configuredTag == normalizedTag)) {
                current
            } else {
                val created = SlotHolder(
                    slot = TtsSlotKind.EPHEMERAL,
                    engine = engineFactory(TtsSlotKind.EPHEMERAL, sharedListener),
                    configuredTag = normalizedTag,
                )
                ephemeralHolderRef.set(created)
                created
            }
        }

        val ready = holder.engine.awaitReady(initTimeoutMs)
        return slotMutex.withLock {
            if (ephemeralHolderRef.get() !== holder) {
                // Another locale replaced or released this holder while we were initializing.
                if (!ready) holder.engine.shutdown()
                return@withLock null
            }
            if (!ready) {
                if (ephemeralHolderRef.compareAndSet(holder, null)) {
                    holder.engine.shutdown()
                }
                safeLogWarn("Ephemeral TTS engine for '$normalizedTag' failed to initialize; falling back to default TTS.")
                return@withLock null
            }
            if (!holder.languageSupported || holder.configuredTag != normalizedTag) {
                val ok = configureLanguage(holder.engine, normalizedTag)
                holder.configuredTag = normalizedTag
                holder.languageSupported = ok
                if (!ok) {
                    if (ephemeralHolderRef.compareAndSet(holder, null)) {
                        holder.engine.shutdown()
                    }
                    safeLogWarn("Locale '$normalizedTag' unavailable on device; falling back to default TTS.")
                    return@withLock null
                }
            }
            holder
        }
    }

    private fun configureLanguage(engine: TtsEngineHandle, normalizedTag: String): Boolean {
        val candidates = NoteLocale.candidateLocalesFor(normalizedTag, engine.availableLocales())
        for (candidate in candidates) {
            val res = engine.setLanguage(candidate)
            if (res >= TextToSpeech.LANG_AVAILABLE) {
                return true
            }
        }
        return false
    }

    private suspend fun speakOnHolder(
        holder: SlotHolder,
        message: String,
        speedUp: Boolean,
    ): TtsSpeakResult {
        val engine = holder.engine
        if (!engine.isReady) return TtsSpeakResult.UNAVAILABLE_OR_ERROR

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
                    // Only stop this TTS engine if this utterance is still the active one;
                    // otherwise a newer menu confirmation (e.g. "bad", "marked") is playing.
                    if (currentUtteranceId.compareAndSet(utteranceId, null)) {
                        engine.stop()
                    }
                }
                try {
                    val previousUtterance = currentUtteranceId.getAndSet(utteranceId)
                    stopOtherSlots(except = holder.slot)
                    if (previousUtterance != null && previousUtterance != utteranceId) {
                        pendingCallbacks.remove(previousUtterance)?.invoke(TtsSpeakResult.INTERRUPTED)
                    }
                    engine.setSpeechRate(TtsSpeaker.speechRateFor(speedUp))
                    val code = engine.speak(message, QUEUE_FLUSH, null, utteranceId)
                    if (code != TextToSpeech.SUCCESS) {
                        pendingCallbacks.remove(utteranceId)
                        currentUtteranceId.compareAndSet(utteranceId, null)
                        if (cont.isActive) cont.resume(TtsSpeakResult.UNAVAILABLE_OR_ERROR)
                    }
                } catch (_: Exception) {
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

    private fun scheduleEphemeralIdleShutdown() {
        ephemeralIdleJob?.cancel()
        ephemeralIdleJob = idleScope.launch {
            delay(ephemeralIdleTimeoutMs)
            slotMutex.withLock {
                if (ephemeralInUseCount.get() == 0) {
                    ephemeralHolderRef.getAndSet(null)?.engine?.shutdown()
                }
            }
        }
    }

    private fun stopOtherSlots(except: TtsSlotKind) {
        if (except != TtsSlotKind.DEFAULT) defaultHolder?.engine?.stop()
        if (except != TtsSlotKind.SPANISH) spanishHolder?.engine?.stop()
        if (except != TtsSlotKind.EPHEMERAL) ephemeralHolderRef.get()?.engine?.stop()
    }

    /** Stops speech across all loaded TTS slots and interrupts pending awaiters. */
    fun stopAll() {
        currentUtteranceId.set(null)
        activeAnnouncement.getAndSet(null)?.second?.complete(Unit)
        defaultHolder?.engine?.stop()
        spanishHolder?.engine?.stop()
        ephemeralHolderRef.get()?.engine?.stop()
        drainPendingCallbacks(TtsSpeakResult.INTERRUPTED)
    }

    /**
     * Releases the ephemeral 3rd-locale TTS engine immediately (e.g. when Activity stops),
     * leaving Default (English) and sticky Spanish backup untouched.
     */
    fun releaseEphemeral() {
        ephemeralIdleJob?.cancel()
        ephemeralIdleJob = null
        ephemeralHolderRef.getAndSet(null)?.engine?.shutdown()
    }

    fun shutdownAll() {
        ephemeralIdleJob?.cancel()
        ephemeralIdleJob = null
        stopAll()
        defaultHolder?.engine?.shutdown()
        defaultHolder = null
        spanishHolder?.engine?.shutdown()
        spanishHolder = null
        ephemeralHolderRef.getAndSet(null)?.engine?.shutdown()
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

    internal fun isSlotLoadedForTest(slot: TtsSlotKind): Boolean = when (slot) {
        TtsSlotKind.DEFAULT -> defaultHolder != null
        TtsSlotKind.SPANISH -> spanishHolder != null
        TtsSlotKind.EPHEMERAL -> ephemeralHolderRef.get() != null
    }

    internal fun ephemeralLocaleTagForTest(): String? = ephemeralHolderRef.get()?.configuredTag

    private fun finishAnnouncementIfMatches(utteranceId: String?) {
        if (utteranceId == null) return
        val active = activeAnnouncement.get()
        if (active != null && active.first == utteranceId) {
            active.second.complete(Unit)
            activeAnnouncement.compareAndSet(active, null)
        }
    }

    private fun safeLogWarn(msg: String) {
        try {
            Log.w(TAG, msg)
        } catch (_: Throwable) {
            // Android Log may not be mocked in pure JVM unit tests.
        }
    }
}
