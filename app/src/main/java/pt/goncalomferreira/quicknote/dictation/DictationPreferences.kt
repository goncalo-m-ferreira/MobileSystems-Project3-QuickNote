package pt.goncalomferreira.quicknote.dictation

import android.content.Context

internal class DictationPreferences(context: Context, preferenceName: String = "quicknote_dictation") {
    private val preferences =
        context.applicationContext.getSharedPreferences(preferenceName, Context.MODE_PRIVATE)

    var language: DictationLanguage
        get() {
            val languageTag = try {
                preferences.getString(KEY_LANGUAGE_TAG, null)
            } catch (_: ClassCastException) {
                null
            }
            return DictationLanguage.fromLanguageTag(languageTag)
        }
        set(value) {
            preferences.edit().putString(KEY_LANGUAGE_TAG, value.languageTag).apply()
        }

    private companion object {
        const val KEY_LANGUAGE_TAG = "language_tag"
    }
}
