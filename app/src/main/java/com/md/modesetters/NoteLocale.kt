package com.md.modesetters

import java.util.Locale

/**
 * Baked-in 3-slot TTS engine architecture tailored for Memory Prime:
 * - [DEFAULT]: Always-warm device/English TTS engine (UI announcements + English note parts).
 * - [SPANISH]: Lazily initialized sticky backup engine for Spanish ("es" / "es-*"), kept resident
 *   once loaded because Spanish is by far the most common non-English note locale.
 * - [EPHEMERAL]: Lazily initialized single-slot engine for any other locale ("ja", "fr", "de", ...),
 *   automatically shut down when another 3rd locale is needed, after idle timeout, or on app stop.
 */
enum class TtsSlotKind {
    DEFAULT,
    SPANISH,
    EPHEMERAL,
}

data class NoteLocalePreset(
    val tag: String,
    val shortLabel: String,
    val displayName: String,
)

/**
 * Normalization, slot routing, UI labeling, and Android TTS locale candidate resolution
 * for single-locale-per-note-part tagging (no inline mixed-language tagging within one side).
 */
object NoteLocale {
    private val LANGUAGE_REGEX = Regex("^[a-zA-Z]{2,3}$")
    private val SCRIPT_REGEX = Regex("^[a-zA-Z]{4}$")
    private val REGION_REGEX = Regex("^([a-zA-Z]{2}|[0-9]{3})$")

    private val COMMON_NAME_ALIASES = mapOf(
        "default" to "",
        "english" to "",
        "spanish" to "es",
        "espanol" to "es",
        "español" to "es",
        "japanese" to "ja",
        "french" to "fr",
        "german" to "de",
        "italian" to "it",
        "portuguese" to "pt",
        "chinese" to "zh",
        "mandarin" to "zh",
        "korean" to "ko",
        "russian" to "ru",
        "arabic" to "ar",
        "hindi" to "hi",
        "latin" to "la",
    )

    /**
     * Preferred regional TTS voices when a note part is tagged with a bare language code
     * (e.g. "es" prefers Latin American / US Spanish before Castilian on US devices).
     */
    private val PREFERRED_REGIONS_BY_LANG: Map<String, List<Locale>> = mapOf(
        "es" to listOf(Locale("es", "US"), Locale("es", "MX"), Locale("es", "ES")),
        "ja" to listOf(Locale.JAPAN),
        "fr" to listOf(Locale.FRANCE, Locale.CANADA_FRENCH),
        "de" to listOf(Locale.GERMANY),
        "it" to listOf(Locale.ITALY),
        "pt" to listOf(Locale("pt", "BR"), Locale("pt", "PT")),
        "zh" to listOf(Locale.SIMPLIFIED_CHINESE, Locale.TRADITIONAL_CHINESE),
        "ko" to listOf(Locale.KOREA),
        "ru" to listOf(Locale("ru", "RU")),
        "ar" to listOf(Locale("ar", "SA"), Locale("ar", "EG")),
        "hi" to listOf(Locale("hi", "IN")),
    )

    val COMMON_PRESETS: List<NoteLocalePreset> = listOf(
        NoteLocalePreset("", "EN", "Default (EN)"),
        NoteLocalePreset("es", "ES", "Spanish"),
        NoteLocalePreset("ja", "JA", "Japanese"),
        NoteLocalePreset("fr", "FR", "French"),
        NoteLocalePreset("de", "DE", "German"),
        NoteLocalePreset("it", "IT", "Italian"),
        NoteLocalePreset("pt", "PT", "Portuguese"),
        NoteLocalePreset("zh", "ZH", "Chinese"),
        NoteLocalePreset("ko", "KO", "Korean"),
    )

    /**
     * Normalizes a single BCP-47 locale tag for one note part.
     *
     * Returns `""` for null/blank, default English (`"en"`, `"en-US"`), or malformed/mixed
     * strings (e.g. `"en, es"`), enforcing the one-locale-per-note-part invariant.
     */
    @JvmStatic
    fun normalize(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        // Reject mixed/multi-locale inputs (comma, slash, semicolon, whitespace).
        if (trimmed.any { it.isWhitespace() || it == ',' || it == ';' || it == '/' || it == '|' }) {
            return ""
        }
        val lower = trimmed.lowercase(Locale.ROOT)
        COMMON_NAME_ALIASES[lower]?.let { return it }

        val parts = trimmed.replace('_', '-').split('-').filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.size > 3) return ""

        val lang = parts[0].lowercase(Locale.ROOT)
        if (!LANGUAGE_REGEX.matches(lang) || lang == "und") return ""

        var script: String? = null
        var region: String? = null
        for (i in 1 until parts.size) {
            val token = parts[i]
            when {
                script == null && region == null && SCRIPT_REGEX.matches(token) -> {
                    script = token.lowercase(Locale.ROOT).replaceFirstChar { it.uppercaseChar() }
                }
                region == null && REGION_REGEX.matches(token) -> {
                    region = token.uppercase(Locale.ROOT)
                }
                else -> return ""
            }
        }

        // Default English uses the primary device/English TTS engine (stored as blank).
        if (lang == "en" && script == null && (region == null || region == "US")) {
            return ""
        }

        return buildString {
            append(lang)
            if (script != null) {
                append('-')
                append(script)
            }
            if (region != null) {
                append('-')
                append(region)
            }
        }
    }

    /**
     * Routes a locale tag to its baked-in TTS engine slot:
     * - blank / default English -> [TtsSlotKind.DEFAULT]
     * - Spanish (`es`, `es-*`) -> [TtsSlotKind.SPANISH]
     * - any other locale -> [TtsSlotKind.EPHEMERAL]
     */
    @JvmStatic
    fun slotFor(localeTag: String?): TtsSlotKind {
        val norm = normalize(localeTag)
        if (norm.isEmpty()) return TtsSlotKind.DEFAULT
        val lang = norm.substringBefore('-').lowercase(Locale.ROOT)
        return when (lang) {
            "es" -> TtsSlotKind.SPANISH
            else -> TtsSlotKind.EPHEMERAL
        }
    }

    /** Compact uppercase badge for non-default locales (e.g. "ES", "JA", "ES-MX"), or null for default English. */
    @JvmStatic
    fun shortBadge(localeTag: String?): String? {
        val norm = normalize(localeTag)
        return if (norm.isEmpty()) null else norm.uppercase(Locale.ROOT)
    }

    /** Human-readable display name for UI labels. */
    @JvmStatic
    fun displayLabel(localeTag: String?): String {
        val norm = normalize(localeTag)
        if (norm.isEmpty()) return "Default (EN)"
        COMMON_PRESETS.firstOrNull { it.tag.equals(norm, ignoreCase = true) }?.let {
            return "${it.displayName} (${it.tag})"
        }
        val locale = Locale.forLanguageTag(norm)
        val name = locale.getDisplayName(Locale.ENGLISH).takeIf { it.isNotBlank() } ?: norm
        return "$name ($norm)"
    }

    /**
     * Builds an ordered list of Android [Locale] candidates to try with `TextToSpeech.setLanguage`.
     * Honors explicit regions first; for bare language tags (e.g. `"es"`), prefers common regional
     * voices present in [availableLocales] (e.g. `es-US` / `es-MX` before `es-ES`).
     */
    fun candidateLocalesFor(
        normalizedTag: String,
        availableLocales: Set<Locale>? = null,
    ): List<Locale> {
        val norm = normalize(normalizedTag)
        if (norm.isEmpty()) return listOf(Locale.US, Locale.getDefault())

        val requested = Locale.forLanguageTag(norm)
        val lang = requested.language.lowercase(Locale.ROOT)
        val preferredRegions = PREFERRED_REGIONS_BY_LANG[lang].orEmpty()
        val matchingAvailable = availableLocales
            ?.filter { it.language.equals(lang, ignoreCase = true) }
            ?.sortedBy { it.toLanguageTag() }
            .orEmpty()

        val candidates = ArrayList<Locale>()
        if (requested.country.isNotEmpty()) {
            // User/AI requested an explicit region (e.g. es-ES or es-MX) — try exact first.
            candidates.add(requested)
            candidates.add(Locale(lang))
            candidates.addAll(preferredRegions)
            candidates.addAll(matchingAvailable)
        } else {
            // Bare language code (e.g. "es", "ja"): prefer installed preferred regions first.
            if (matchingAvailable.isNotEmpty()) {
                for (pref in preferredRegions) {
                    val installed = matchingAvailable.firstOrNull {
                        it.country.equals(pref.country, ignoreCase = true)
                    }
                    if (installed != null) candidates.add(installed)
                }
                matchingAvailable.firstOrNull { it.country.isEmpty() }?.let { candidates.add(it) }
                candidates.addAll(matchingAvailable)
            }
            candidates.addAll(preferredRegions)
            candidates.add(requested)
        }
        return candidates.distinctBy { it.toLanguageTag() }
    }
}
