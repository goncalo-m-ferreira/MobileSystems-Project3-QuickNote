package pt.goncalomferreira.quicknote.dictation

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.StringRes
import pt.goncalomferreira.quicknote.R

internal interface DictationRecognizer {
    fun start(intent: Intent, onReady: () -> Unit, onResult: (String?) -> Unit, onError: (Int) -> Unit)
    fun cancel()
    fun destroy()
}

internal class AndroidDictationRecognizer(context: Context) : DictationRecognizer {
    private val recognizer = SpeechRecognizer.createSpeechRecognizer(context)

    override fun start(intent: Intent, onReady: () -> Unit, onResult: (String?) -> Unit, onError: (Int) -> Unit) {
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = onReady()
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) = onError.invoke(error)
            override fun onResults(results: Bundle?) {
                onResult(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull())
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        recognizer.startListening(intent)
    }

    override fun cancel() = recognizer.cancel()
    override fun destroy() = recognizer.destroy()
}

internal fun dictationIntent(language: DictationLanguage): Intent =
    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language.languageTag)

@StringRes
internal fun dictationErrorMessage(error: Int): Int = when (error) {
    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> R.string.speech_language_not_supported
    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> R.string.speech_language_unavailable
    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> R.string.microphone_permission_required
    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> R.string.speech_no_match
    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> R.string.speech_network_error
    else -> R.string.speech_recognition_error
}
