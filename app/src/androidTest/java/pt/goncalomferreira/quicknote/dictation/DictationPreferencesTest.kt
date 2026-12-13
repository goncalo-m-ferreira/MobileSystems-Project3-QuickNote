package pt.goncalomferreira.quicknote.dictation

import android.content.Context
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class DictationPreferencesTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val fileName = "dictation_test_${UUID.randomUUID()}"
    private lateinit var preferences: SharedPreferences
    private lateinit var dictation: DictationPreferences

    @Before
    fun setUp() {
        preferences = context.getSharedPreferences(fileName, Context.MODE_PRIVATE)
        assertTrue(preferences.all.isEmpty())
        dictation = DictationPreferences(context, fileName)
    }

    @After
    fun tearDown() {
        // Drain pending apply() writes before deleting the test file.
        assertTrue(preferences.edit().clear().commit())
        context.deleteSharedPreferences(fileName)
    }

    @Test
    fun supportedLanguagesHaveStableTagsAndNativeNamesInOrder() {
        assertEquals(
            listOf(
                "pt-PT" to "Português (Portugal)",
                "en-GB" to "English (United Kingdom)",
                "pl-PL" to "Polski (Polska)"
            ),
            DictationLanguage.entries.map { it.languageTag to context.getString(it.displayNameRes) }
        )
    }

    @Test
    fun missingSelectionDefaultsToPortuguese() {
        assertEquals(DictationLanguage.PORTUGUESE_PORTUGAL, DictationLanguage.DEFAULT)
        assertEquals(DictationLanguage.PORTUGUESE_PORTUGAL, dictation.language)
        assertFalse(preferences.contains(LANGUAGE_KEY))
    }

    @Test
    fun allSelectionsRoundTripAcrossInstances() {
        for (language in DictationLanguage.entries) {
            dictation.language = language
            assertEquals(language, dictation.language)
            assertEquals(language.languageTag, preferences.getString(LANGUAGE_KEY, null))
            assertEquals(language, DictationPreferences(context, fileName).language)
        }
    }

    @Test
    fun unsupportedAndMalformedTagsFallBackToPortuguese() {
        for (tag in listOf("en-US", "de-DE", "pt_PT", "", " en-GB ")) {
            preferences.edit().putString(LANGUAGE_KEY, tag).apply()
            assertEquals(DictationLanguage.PORTUGUESE_PORTUGAL, dictation.language)
            assertEquals(tag, preferences.getString(LANGUAGE_KEY, null))
        }
    }

    @Test
    fun unexpectedPreferenceTypeFallsBackAndCanBeReplaced() {
        preferences.edit().putInt(LANGUAGE_KEY, 1).apply()
        assertEquals(DictationLanguage.PORTUGUESE_PORTUGAL, dictation.language)
        assertEquals(1, preferences.getInt(LANGUAGE_KEY, -1))

        dictation.language = DictationLanguage.POLISH_POLAND
        assertEquals(DictationLanguage.POLISH_POLAND, dictation.language)
        assertEquals("pl-PL", preferences.getString(LANGUAGE_KEY, null))
    }

    @Test
    fun changingLanguagePreservesUnrelatedKeys() {
        preferences.edit().putString("fixture", "keep me").apply()
        dictation.language = DictationLanguage.ENGLISH_UNITED_KINGDOM
        assertEquals("keep me", preferences.getString("fixture", null))
    }

    private companion object {
        const val LANGUAGE_KEY = "language_tag"
    }
}
