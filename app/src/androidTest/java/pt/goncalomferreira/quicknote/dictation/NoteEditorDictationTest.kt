package pt.goncalomferreira.quicknote.dictation

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.View
import android.widget.EditText
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.button.MaterialButton
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import pt.goncalomferreira.quicknote.NoteEditActivity
import pt.goncalomferreira.quicknote.R
import pt.goncalomferreira.quicknote.auth.SessionManager

@RunWith(AndroidJUnit4::class)
class NoteEditorDictationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val session = SessionManager(context)
    private val preferences = context.getSharedPreferences("quicknote_dictation", Context.MODE_PRIVATE)
    private val attempts = mutableListOf<FakeRecognizer>()
    private var microphoneGranted = true
    private var permissionRequests = 0
    private var permissionRequestCode = -1

    @Before
    fun setUp() {
        check(session.getToken() == null && session.getUserEmail() == null)
        check(preferences.edit().clear().commit())
        signIn()
        instrumentation.runOnMainSync {
            NoteEditActivity.recognizerFactoryForTest = { FakeRecognizer().also(attempts::add) }
            NoteEditActivity.microphonePermissionForTest = { microphoneGranted }
            val platform = ActivityResultContracts.RequestPermission()
            // Keep the real registry path even if Gradle pre-grants the platform permission.
            NoteEditActivity.microphonePermissionContractForTest = object : ActivityResultContract<String, Boolean>() {
                override fun createIntent(context: Context, input: String): Intent =
                    platform.createIntent(context, input)

                override fun parseResult(resultCode: Int, intent: Intent?): Boolean =
                    platform.parseResult(resultCode, intent)
            }
            ActivityCompat.setPermissionCompatDelegate(object : ActivityCompat.PermissionCompatDelegate {
                override fun requestPermissions(activity: Activity, permissions: Array<String>, requestCode: Int): Boolean {
                    assertEquals(listOf(Manifest.permission.RECORD_AUDIO), permissions.toList())
                    permissionRequests++
                    permissionRequestCode = requestCode
                    return true
                }

                override fun onActivityResult(activity: Activity, requestCode: Int, resultCode: Int, data: Intent?) = false
            })
        }
    }

    @After
    fun tearDown() {
        instrumentation.runOnMainSync {
            ActivityCompat.setPermissionCompatDelegate(null)
            NoteEditActivity.microphonePermissionContractForTest = null
            NoteEditActivity.microphonePermissionForTest = null
            NoteEditActivity.recognizerFactoryForTest = null
            NoteEditActivity.recognitionTimeoutMillisForTest = null
            session.clearSession()
        }
        check(preferences.edit().clear().commit())
    }

    @Test
    fun selectorDefaultsToPortugueseAndCancellationKeepsConfirmedEnglish() = withEditor { editor ->
        editor.onActivity {
            microphoneGranted = false
            assertSelector(it, "PT", "Português (Portugal)")
        }
        openSelector()
        onView(withText(R.string.dictation_language_title)).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withText(R.string.dictation_language_portuguese_portugal)).inRoot(isDialog()).check(matches(isChecked()))
        choose(R.string.dictation_language_english_united_kingdom, confirm = true)
        editor.onActivity { assertSelector(it, "EN", "English (United Kingdom)") }

        openSelector()
        onView(withText(R.string.dictation_language_english_united_kingdom)).inRoot(isDialog()).check(matches(isChecked()))
        choose(R.string.dictation_language_polish_poland, confirm = false)
        editor.onActivity {
            assertSelector(it, "EN", "English (United Kingdom)")
            assertEquals(0, permissionRequests)
            assertTrue(attempts.isEmpty())
            // Leaving a blank editor immediately proves selection did not create an unsaved draft.
            it.findViewById<View>(R.id.buttonBack).performClick()
            assertTrue(it.isFinishing)
        }
    }

    @Test
    fun confirmedPolishSurvivesRecreationAndSignIn() {
        withEditor { editor ->
            openSelector()
            choose(R.string.dictation_language_polish_poland, confirm = true)
            editor.onActivity { assertSelector(it, "PL", "Polski (Polska)") }
            editor.recreate()
            editor.onActivity { assertSelector(it, "PL", "Polski (Polska)") }
        }
        instrumentation.runOnMainSync {
            session.clearSession()
            signIn()
        }
        withEditor { editor -> editor.onActivity { assertSelector(it, "PL", "Polski (Polska)") } }
    }

    @Test
    fun singleTapSendsEachExactLanguageAndLocksTheSelectorDuringRecognition() = withEditor { editor ->
        for (language in DictationLanguage.entries) {
            openSelector()
            choose(language.displayNameRes, confirm = true)
            editor.onActivity {
                val microphone = it.findViewById<View>(R.id.buttonDitado)
                val selector = it.findViewById<View>(R.id.buttonDictationLanguage)
                microphone.performClick()
                val attempt = attempts.last()
                assertFalse(microphone.isEnabled)
                assertFalse(selector.isEnabled)
                assertTrue(microphone.isSelected)
                assertEquals(it.getString(R.string.listening), microphone.contentDescription)
                microphone.performClick()
                selector.performClick()
                assertEquals(language.ordinal + 1, attempts.size)
                assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, attempt.intent.action)
                assertEquals(RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                    attempt.intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL))
                val expectedTag = listOf("pt-PT", "en-GB", "pl-PL")[language.ordinal]
                assertEquals(expectedTag, attempt.intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
                attempt.result(null)
                assertEquals(1, attempt.destroys)
                assertTrue(selector.isEnabled)
                assertFalse(microphone.isSelected)
                assertEquals(it.getString(R.string.note_dictate), microphone.contentDescription)
            }
        }
    }

    @Test
    fun permissionDenialAndRevokedGrantAllowAnotherTapAndPreserveAttemptLanguage() = withEditor { editor ->
        openSelector()
        choose(R.string.dictation_language_english_united_kingdom, confirm = true)
        editor.onActivity {
            microphoneGranted = false
            val microphone = it.findViewById<View>(R.id.buttonDitado)
            microphone.performClick()
            microphone.performClick()
            assertEquals(1, permissionRequests)
            assertFalse(it.findViewById<View>(R.id.buttonDictationLanguage).isEnabled)
            deliverPermission(it, granted = false)
            assertTrue(attempts.isEmpty())
            assertTrue(microphone.isEnabled)

            microphone.performClick()
            deliverPermission(it, granted = true)
            assertTrue(attempts.isEmpty())
            assertTrue(microphone.isEnabled)

            microphone.performClick()
            assertEquals(3, permissionRequests)
            DictationPreferences(context).language = DictationLanguage.POLISH_POLAND
            microphoneGranted = true
            deliverPermission(it, granted = true)
            assertEquals("en-GB", attempts.single().intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
        }
    }

    @Test
    fun permissionResultAfterRecreationDoesNotRestartDictation() = withEditor { editor ->
        editor.onActivity {
            microphoneGranted = false
            it.findViewById<View>(R.id.buttonDitado).performClick()
            assertEquals(1, permissionRequests)
        }
        editor.recreate()
        editor.onActivity {
            val microphone = it.findViewById<View>(R.id.buttonDitado)
            assertFalse(microphone.isEnabled)
            assertTrue(attempts.isEmpty())
            microphoneGranted = true
            deliverPermission(it, granted = true)
            assertTrue(attempts.isEmpty())
            assertTrue(microphone.isEnabled)
            microphone.performClick()
            assertEquals(1, attempts.size)
            assertEquals(1, permissionRequests)
        }
    }

    @Test
    fun languageErrorsCompleteTheAttemptWithoutRetryOrChangingTheSelection() = withEditor { editor ->
        openSelector()
        choose(R.string.dictation_language_polish_poland, confirm = true)
        editor.onActivity {
            val microphone = it.findViewById<View>(R.id.buttonDitado)
            val content = it.findViewById<EditText>(R.id.editTextConteudo)
            content.setText("Keep this")
            val errors = listOf(
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED to R.string.speech_language_not_supported,
                SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE to R.string.speech_language_unavailable,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT to R.string.speech_network_error,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT to R.string.speech_no_match,
                SpeechRecognizer.ERROR_CLIENT to R.string.speech_recognition_error
            )
            for ((error, message) in errors) {
                val previous = attempts.size
                microphone.performClick()
                val attempt = attempts.last()
                assertEquals(message, dictationErrorMessage(error))
                attempt.error(error)
                attempt.result("Late text")
                assertEquals(previous + 1, attempts.size)
                assertEquals(1, attempt.destroys)
                assertEquals("Keep this", content.text.toString())
                assertEquals("pl-PL", attempt.intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
                assertSelector(it, "PL", "Polski (Polska)")
                assertTrue(microphone.isEnabled)
            }
        }
    }

    @Test
    fun resultsAppendToTheLatestDraftAndDuplicateCallbacksCannotAffectAnotherAttempt() = withEditor { editor ->
        editor.onActivity {
            val microphone = it.findViewById<View>(R.id.buttonDitado)
            val content = it.findViewById<EditText>(R.id.editTextConteudo)
            content.setText("Manually typed")
            microphone.performClick()
            content.append(" while listening")
            val first = attempts.single()
            first.result("first result")
            assertEquals("Manually typed while listening first result", content.text.toString())

            content.append("\n")
            microphone.performClick()
            val second = attempts.last()
            first.result("obsolete")
            first.error(SpeechRecognizer.ERROR_CLIENT)
            assertFalse(microphone.isEnabled)
            second.result("second result")
            second.result("duplicate")
            assertEquals("Manually typed while listening first result\nsecond result", content.text.toString())
            assertEquals(content.length(), content.selectionStart)
            assertFalse(it.isFinishing)
            assertEquals(listOf(1, 1), attempts.map { attempt -> attempt.destroys })
        }
    }

    @Test
    fun backgroundRecreationAndBackCancelRecognitionAndRejectLateResults() = withEditor { editor ->
        lateinit var oldContent: EditText
        editor.onActivity {
            oldContent = it.findViewById(R.id.editTextConteudo)
            oldContent.setText("Local draft")
            it.findViewById<View>(R.id.buttonDitado).performClick()
        }
        editor.moveToState(Lifecycle.State.CREATED)
        instrumentation.runOnMainSync {
            assertCancelled(attempts.single())
            attempts.single().result("Background result")
            assertEquals("Local draft", oldContent.text.toString())
        }
        editor.moveToState(Lifecycle.State.RESUMED)
        editor.onActivity { it.findViewById<View>(R.id.buttonDitado).performClick() }
        editor.recreate()
        editor.onActivity {
            assertEquals(2, attempts.size)
            assertCancelled(attempts.last())
            attempts.last().result("After recreation")
            assertEquals("Local draft", it.findViewById<EditText>(R.id.editTextConteudo).text.toString())
            it.findViewById<View>(R.id.buttonDitado).performClick()
        }
        pressBack()
        editor.onActivity {
            assertCancelled(attempts.last())
            attempts.last().result("After leaving")
            assertEquals("Local draft", it.findViewById<EditText>(R.id.editTextConteudo).text.toString())
        }
        onView(withText(R.string.cancel)).inRoot(isDialog()).perform(click())
    }

    @Test
    fun recogniserWithoutTerminalCallbackTimesOutAndCanBeRetried() = withEditor { editor ->
        editor.onActivity {
            NoteEditActivity.recognitionTimeoutMillisForTest = 0L
            it.findViewById<EditText>(R.id.editTextConteudo).setText("Local draft")
            it.findViewById<View>(R.id.buttonDitado).performClick()
            assertFalse(it.findViewById<View>(R.id.buttonDitado).isEnabled)
            assertFalse(it.findViewById<View>(R.id.buttonDictationLanguage).isEnabled)
        }
        // Drain the timeout posted to the main looper by the first attempt.
        instrumentation.waitForIdleSync()
        editor.onActivity {
            val stalled = attempts.single()
            assertCancelled(stalled)
            val microphone = it.findViewById<View>(R.id.buttonDitado)
            assertTrue(microphone.isEnabled)
            assertTrue(it.findViewById<View>(R.id.buttonDictationLanguage).isEnabled)

            NoteEditActivity.recognitionTimeoutMillisForTest = null
            microphone.performClick()
            stalled.result("Obsolete result")
            stalled.error(SpeechRecognizer.ERROR_CLIENT)
            assertFalse(microphone.isEnabled)
            val next = attempts.last()
            next.result("new result")
            assertEquals("Local draft new result", it.findViewById<EditText>(R.id.editTextConteudo).text.toString())
            assertEquals(1, next.destroys)
            assertTrue(microphone.isEnabled)
        }
    }

    @Test
    fun sessionReplacementRejectsCallbacksBeforeTheEditorCloses() = withEditor { editor ->
        editor.onActivity {
            val content = it.findViewById<EditText>(R.id.editTextConteudo)
            content.setText("Local draft")
            it.findViewById<View>(R.id.buttonDitado).performClick()
            val attempt = attempts.single()
            session.saveToken("replacement-synthetic-token")
            attempt.result("Result for an invalid session")
            assertEquals("Local draft", content.text.toString())
            assertEquals(1, attempt.destroys)
            assertFalse(it.findViewById<View>(R.id.buttonDitado).isEnabled)
        }
    }

    private fun signIn() {
        session.saveUserEmail("dictation-editor@example.invalid")
        session.saveToken("synthetic-local-only")
    }

    private fun withEditor(block: (ActivityScenario<NoteEditActivity>) -> Unit) {
        ActivityScenario.launch(NoteEditActivity::class.java).use(block)
    }

    private fun openSelector() {
        onView(withId(R.id.buttonDictationLanguage)).perform(click())
    }

    private fun choose(language: Int, confirm: Boolean) {
        onView(withText(language)).inRoot(isDialog()).perform(click())
        onView(withText(if (confirm) android.R.string.ok else R.string.cancel)).inRoot(isDialog()).perform(click())
    }

    private fun assertSelector(activity: NoteEditActivity, code: String, description: String) {
        val selector = activity.findViewById<MaterialButton>(R.id.buttonDictationLanguage)
        assertEquals(code, selector.text.toString())
        assertTrue(selector.icon != null)
        assertEquals(MaterialButton.ICON_GRAVITY_TEXT_END, selector.iconGravity)
        assertEquals(activity.getString(R.string.dictation_language_description, description),
            selector.contentDescription.toString())
    }

    private fun deliverPermission(activity: NoteEditActivity, granted: Boolean) {
        activity.onRequestPermissionsResult(
            permissionRequestCode,
            arrayOf(Manifest.permission.RECORD_AUDIO),
            intArrayOf(if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED)
        )
    }

    private fun assertCancelled(attempt: FakeRecognizer) {
        assertEquals(1, attempt.cancels)
        assertEquals(1, attempt.destroys)
    }

    private class FakeRecognizer : DictationRecognizer {
        lateinit var intent: Intent
        private lateinit var onResult: (String?) -> Unit
        private lateinit var onError: (Int) -> Unit
        var cancels = 0
            private set
        var destroys = 0
            private set

        override fun start(intent: Intent, onReady: () -> Unit, onResult: (String?) -> Unit, onError: (Int) -> Unit) {
            this.intent = intent
            this.onResult = onResult
            this.onError = onError
        }

        fun result(text: String?) = onResult(text)
        fun error(error: Int) = onError(error)

        override fun cancel() {
            cancels++
            // Exercise a callback delivered synchronously by cancellation as well as late results.
            result("Cancelled result")
        }

        override fun destroy() {
            destroys++
        }
    }
}
