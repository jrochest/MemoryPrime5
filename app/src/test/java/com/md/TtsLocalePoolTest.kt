package com.md

import android.os.Bundle
import android.speech.tts.TextToSpeech
import com.md.modesetters.NoteLocale
import com.md.modesetters.TtsEngineHandle
import com.md.modesetters.TtsEngineListener
import com.md.modesetters.TtsLocalePool
import com.md.modesetters.TtsSlotKind
import com.md.modesetters.TtsSpeakResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class TtsLocalePoolTest {

    private class FakeTtsEngine(
        val slot: TtsSlotKind,
        private val listener: TtsEngineListener,
        private val supportedLanguages: Set<String> = setOf("en", "es", "ja", "fr", "de"),
        private val available: Set<Locale> = setOf(
            Locale.US,
            Locale("es", "US"),
            Locale("es", "ES"),
            Locale.JAPAN,
            Locale.FRANCE,
            Locale.GERMANY,
        ),
        private val initSucceeds: Boolean = true,
        private val autoCompleteSpeak: Boolean = true,
    ) : TtsEngineHandle {
        override var isReady: Boolean = initSucceeds
        var shutdownCount: Int = 0
        var stopCount: Int = 0
        var lastSetLocale: Locale? = null
        val spokenUtterances = mutableListOf<Pair<String, String>>()
        val speakStarted = CompletableDeferred<String>()
        var lastUtteranceId: String? = null

        override suspend fun awaitReady(timeoutMs: Long): Boolean = initSucceeds

        override fun availableLocales(): Set<Locale> = available

        override fun setLanguage(locale: Locale): Int {
            return if (locale.language.lowercase(Locale.ROOT) in supportedLanguages) {
                lastSetLocale = locale
                TextToSpeech.LANG_COUNTRY_AVAILABLE
            } else {
                TextToSpeech.LANG_NOT_SUPPORTED
            }
        }

        override fun setSpeechRate(rate: Float) {}

        override fun speak(text: String, queueMode: Int, params: Bundle?, utteranceId: String): Int {
            if (!isReady) return TextToSpeech.ERROR
            lastUtteranceId = utteranceId
            spokenUtterances.add(utteranceId to text)
            speakStarted.complete(utteranceId)
            if (autoCompleteSpeak) {
                listener.onDone(utteranceId)
            }
            return TextToSpeech.SUCCESS
        }

        override fun stop() {
            stopCount++
            val utt = lastUtteranceId
            if (!autoCompleteSpeak && utt != null) {
                lastUtteranceId = null
                listener.onStop(utt, true)
            }
        }

        override fun shutdown() {
            shutdownCount++
            isReady = false
        }
    }

    @Test
    fun noteLocale_normalizesSingleTagsAndRejectsMixedLocales() {
        assertEquals("", NoteLocale.normalize(null))
        assertEquals("", NoteLocale.normalize(""))
        assertEquals("", NoteLocale.normalize("   "))
        assertEquals("", NoteLocale.normalize("en"))
        assertEquals("", NoteLocale.normalize("en-US"))
        assertEquals("", NoteLocale.normalize("en_us"))
        assertEquals("", NoteLocale.normalize("English"))
        assertEquals("", NoteLocale.normalize("default"))

        assertEquals("es", NoteLocale.normalize("es"))
        assertEquals("es", NoteLocale.normalize("ES"))
        assertEquals("es", NoteLocale.normalize("Spanish"))
        assertEquals("es-MX", NoteLocale.normalize("es_mx"))
        assertEquals("ja", NoteLocale.normalize("ja"))
        assertEquals("ja-JP", NoteLocale.normalize("ja_JP"))
        assertEquals("zh-Hans-CN", NoteLocale.normalize("zh_hans_cn"))
        assertEquals("fr", NoteLocale.normalize("French"))

        // Reject mixed/multi-locale values — strictly one locale per note part.
        assertEquals("", NoteLocale.normalize("en, es"))
        assertEquals("", NoteLocale.normalize("es/en"))
        assertEquals("", NoteLocale.normalize("Spanish and English"))
        assertEquals("", NoteLocale.normalize("es;ja"))
        assertEquals("", NoteLocale.normalize("not-a-valid-locale-1234"))
    }

    @Test
    fun noteLocale_routesToDefaultSpanishAndEphemeralSlots() {
        assertEquals(TtsSlotKind.DEFAULT, NoteLocale.slotFor(null))
        assertEquals(TtsSlotKind.DEFAULT, NoteLocale.slotFor(""))
        assertEquals(TtsSlotKind.DEFAULT, NoteLocale.slotFor("en"))
        assertEquals(TtsSlotKind.DEFAULT, NoteLocale.slotFor("en-US"))

        assertEquals(TtsSlotKind.SPANISH, NoteLocale.slotFor("es"))
        assertEquals(TtsSlotKind.SPANISH, NoteLocale.slotFor("es-MX"))
        assertEquals(TtsSlotKind.SPANISH, NoteLocale.slotFor("es-ES"))
        assertEquals(TtsSlotKind.SPANISH, NoteLocale.slotFor("Spanish"))

        assertEquals(TtsSlotKind.EPHEMERAL, NoteLocale.slotFor("ja"))
        assertEquals(TtsSlotKind.EPHEMERAL, NoteLocale.slotFor("fr"))
        assertEquals(TtsSlotKind.EPHEMERAL, NoteLocale.slotFor("de"))
        assertEquals(TtsSlotKind.EPHEMERAL, NoteLocale.slotFor("en-GB"))

        assertNull(NoteLocale.shortBadge(""))
        assertEquals("ES", NoteLocale.shortBadge("es"))
        assertEquals("ES-MX", NoteLocale.shortBadge("es_mx"))
        assertEquals("JA", NoteLocale.shortBadge("ja"))
    }

    @Test
    fun noteLocale_candidateLocalesPreferLatinAmericanSpanishForBareEsAndHonorExplicitRegion() {
        val available = setOf(Locale.US, Locale("es", "ES"), Locale("es", "US"), Locale.JAPAN)

        val bareSpanish = NoteLocale.candidateLocalesFor("es", available)
        assertEquals("es-US", bareSpanish.first().toLanguageTag())

        val castilianSpanish = NoteLocale.candidateLocalesFor("es-ES", available)
        assertEquals("es-ES", castilianSpanish.first().toLanguageTag())

        val japanese = NoteLocale.candidateLocalesFor("ja", available)
        assertEquals("ja-JP", japanese.first().toLanguageTag())
    }

    @Test
    fun pool_warmsDefaultOnlyLoadsSpanishLazilyAndKeepsSpanishSticky() = runBlocking {
        val created = mutableListOf<FakeTtsEngine>()
        val pool = TtsLocalePool(
            engineFactory = { slot, listener ->
                FakeTtsEngine(slot, listener).also { created.add(it) }
            },
            ephemeralIdleTimeoutMs = 150L,
        )

        pool.warmDefault()
        assertEquals(1, created.size)
        assertEquals(TtsSlotKind.DEFAULT, created[0].slot)
        assertTrue(pool.isSlotLoadedForTest(TtsSlotKind.DEFAULT))
        assertFalse(pool.isSlotLoadedForTest(TtsSlotKind.SPANISH))
        assertFalse(pool.isSlotLoadedForTest(TtsSlotKind.EPHEMERAL))

        // English note uses Default slot without creating Spanish or Ephemeral engines.
        val enRes = pool.speakAndAwaitCompletionResult("What is the capital of Spain?", localeTag = null)
        assertEquals(TtsSpeakResult.COMPLETED, enRes)
        assertEquals(1, created.size)
        assertEquals(1, created[0].spokenUtterances.size)

        // First Spanish note lazily creates Slot 2 (Spanish backup).
        val esRes1 = pool.speakAndAwaitCompletionResult("Buenos días.", localeTag = "es")
        assertEquals(TtsSpeakResult.COMPLETED, esRes1)
        assertEquals(2, created.size)
        val spanishEngine = created[1]
        assertEquals(TtsSlotKind.SPANISH, spanishEngine.slot)
        assertEquals("es-US", spanishEngine.lastSetLocale?.toLanguageTag())
        assertTrue(pool.isSlotLoadedForTest(TtsSlotKind.SPANISH))

        // Second Spanish note reuses the sticky Spanish backup with zero new engines.
        val esRes2 = pool.speakAndAwaitCompletionResult("Buenas noches.", localeTag = "es")
        assertEquals(TtsSpeakResult.COMPLETED, esRes2)
        assertEquals(2, created.size)
        assertEquals(2, spanishEngine.spokenUtterances.size)

        // Even after waiting past ephemeral idle timeout, Spanish stays sticky and resident.
        delay(220L)
        assertTrue(pool.isSlotLoadedForTest(TtsSlotKind.SPANISH))
        assertEquals(0, spanishEngine.shutdownCount)

        pool.shutdownAll()
    }

    @Test
    fun pool_ephemeralThirdSlotLoadsLazilyReusesSwapsAndGoesAwayOnIdle() = runBlocking {
        val created = mutableListOf<FakeTtsEngine>()
        val pool = TtsLocalePool(
            engineFactory = { slot, listener ->
                FakeTtsEngine(slot, listener).also { created.add(it) }
            },
            ephemeralIdleTimeoutMs = 120L,
        )

        pool.warmDefault()
        // Warm Spanish too so we verify ephemeral eviction never touches Spanish.
        pool.speakAndAwaitCompletionResult("Hola.", localeTag = "es")
        val spanishEngine = created[1]

        // 1st Japanese utterance lazily loads Slot 3.
        assertEquals(
            TtsSpeakResult.COMPLETED,
            pool.speakAndAwaitCompletionResult("Arigatou.", localeTag = "ja")
        )
        assertEquals(3, created.size)
        val jaEngine = created[2]
        assertEquals(TtsSlotKind.EPHEMERAL, jaEngine.slot)
        assertEquals("ja", pool.ephemeralLocaleTagForTest())
        assertEquals("ja-JP", jaEngine.lastSetLocale?.toLanguageTag())

        // Immediate repeat reuses the warm Japanese Slot 3 engine.
        assertEquals(
            TtsSpeakResult.COMPLETED,
            pool.speakAndAwaitCompletionResult("Arigatou.", localeTag = "ja")
        )
        assertEquals(3, created.size)
        assertEquals(2, jaEngine.spokenUtterances.size)
        assertEquals(0, jaEngine.shutdownCount)

        // Switching to French swaps Slot 3: shuts down Japanese and creates French.
        assertEquals(
            TtsSpeakResult.COMPLETED,
            pool.speakAndAwaitCompletionResult("Bonjour.", localeTag = "fr")
        )
        assertEquals(4, created.size)
        val frEngine = created[3]
        assertEquals(1, jaEngine.shutdownCount)
        assertEquals("fr", pool.ephemeralLocaleTagForTest())
        assertEquals("fr-FR", frEngine.lastSetLocale?.toLanguageTag())
        assertEquals(0, spanishEngine.shutdownCount)

        // After idle timeout passes, French Slot 3 goes away automatically while Default + Spanish remain.
        delay(220L)
        assertFalse(pool.isSlotLoadedForTest(TtsSlotKind.EPHEMERAL))
        assertEquals(1, frEngine.shutdownCount)
        assertTrue(pool.isSlotLoadedForTest(TtsSlotKind.DEFAULT))
        assertTrue(pool.isSlotLoadedForTest(TtsSlotKind.SPANISH))
        assertEquals(0, spanishEngine.shutdownCount)

        pool.shutdownAll()
    }

    @Test
    fun pool_releaseEphemeralShutsDownOnlyThirdSlot() = runBlocking {
        val created = mutableListOf<FakeTtsEngine>()
        val pool = TtsLocalePool(
            engineFactory = { slot, listener ->
                FakeTtsEngine(slot, listener).also { created.add(it) }
            },
            ephemeralIdleTimeoutMs = 60_000L,
        )

        pool.warmDefault()
        pool.speakAndAwaitCompletionResult("Gracias.", localeTag = "es")
        pool.speakAndAwaitCompletionResult("Danke.", localeTag = "de")

        assertTrue(pool.isSlotLoadedForTest(TtsSlotKind.DEFAULT))
        assertTrue(pool.isSlotLoadedForTest(TtsSlotKind.SPANISH))
        assertTrue(pool.isSlotLoadedForTest(TtsSlotKind.EPHEMERAL))

        pool.releaseEphemeral()

        assertTrue(pool.isSlotLoadedForTest(TtsSlotKind.DEFAULT))
        assertTrue(pool.isSlotLoadedForTest(TtsSlotKind.SPANISH))
        assertFalse(pool.isSlotLoadedForTest(TtsSlotKind.EPHEMERAL))
        assertEquals(0, created[0].shutdownCount)
        assertEquals(0, created[1].shutdownCount)
        assertEquals(1, created[2].shutdownCount)

        pool.shutdownAll()
    }

    @Test
    fun pool_defaultAnnouncementInterruptsSpanishWithoutOverlap() = runBlocking {
        val created = mutableListOf<FakeTtsEngine>()
        val pool = TtsLocalePool(
            engineFactory = { slot, listener ->
                FakeTtsEngine(
                    slot = slot,
                    listener = listener,
                    autoCompleteSpeak = (slot == TtsSlotKind.DEFAULT),
                ).also { created.add(it) }
            },
        )

        pool.warmDefault()
        val spanishJob = async {
            pool.speakAndAwaitCompletionResult("Una frase larga en español.", localeTag = "es")
        }
        // Wait until the Spanish engine actually starts speaking.
        while (created.size < 2) {
            delay(5L)
        }
        val spanishEngine = created[1]
        spanishEngine.speakStarted.await()

        // User taps screen to grade "bad" -> English announcement must stop Spanish immediately.
        pool.speakAnnouncement("bad bad")

        assertEquals(TtsSpeakResult.INTERRUPTED, spanishJob.await())
        assertTrue(spanishEngine.stopCount >= 1)
        assertEquals("bad bad", created[0].spokenUtterances.last().second)

        pool.shutdownAll()
    }

    @Test
    fun pool_fallsBackToDefaultWhenRequestedLocaleIsUnsupported() = runBlocking {
        val created = mutableListOf<FakeTtsEngine>()
        val pool = TtsLocalePool(
            engineFactory = { slot, listener ->
                FakeTtsEngine(
                    slot = slot,
                    listener = listener,
                    supportedLanguages = setOf("en", "es"), // "ja" not installed on device
                ).also { created.add(it) }
            },
        )

        pool.warmDefault()
        val res = pool.speakAndAwaitCompletionResult("Konnichiwa.", localeTag = "ja")
        assertEquals(TtsSpeakResult.COMPLETED, res)
        // Ephemeral engine was shut down cleanly after unsupported language check, and Default spoke fallback.
        assertFalse(pool.isSlotLoadedForTest(TtsSlotKind.EPHEMERAL))
        assertEquals(1, created[1].shutdownCount)
        assertEquals(listOf("Konnichiwa."), created[0].spokenUtterances.map { it.second })

        pool.shutdownAll()
    }
}
