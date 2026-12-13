package pt.goncalomferreira.quicknote.dictation

import androidx.annotation.StringRes
import pt.goncalomferreira.quicknote.R

internal enum class DictationLanguage(val languageTag: String, @get:StringRes val displayNameRes: Int) {
    PORTUGUESE_PORTUGAL("pt-PT", R.string.dictation_language_portuguese_portugal),
    ENGLISH_UNITED_KINGDOM("en-GB", R.string.dictation_language_english_united_kingdom),
    POLISH_POLAND("pl-PL", R.string.dictation_language_polish_poland);

    companion object {
        val DEFAULT = PORTUGUESE_PORTUGAL

        fun fromLanguageTag(languageTag: String?): DictationLanguage =
            entries.firstOrNull { it.languageTag == languageTag } ?: DEFAULT
    }
}
