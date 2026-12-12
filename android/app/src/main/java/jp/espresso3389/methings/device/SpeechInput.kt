package jp.espresso3389.methings.device

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal fun onDeviceAvailable(context: Context) = Build.VERSION.SDK_INT >= 31 &&
    SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

// Use a fresh recognizer for each utterance so late results cannot enter a new turn.
internal suspend fun recognize(context: Context, options: SpeechOptions, timeoutMs: Long, partial: (String) -> Unit): String {
    val recognizer = if (options.offline) {
        check(Build.VERSION.SDK_INT >= 31 && onDeviceAvailable(context)) { "on_device_unavailable" }
        SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
    } else {
        check(SpeechRecognizer.isRecognitionAvailable(context)) { "recognizer_unavailable" }
        SpeechRecognizer.createSpeechRecognizer(context)
    }
    val result = CompletableDeferred<String>()
    try {
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: Bundle?) {
                if (!result.isCompleted) partial(partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull().orEmpty())
            }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
            override fun onError(error: Int) {
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> result.complete("")
                    else -> result.completeExceptionally(IllegalStateException("recognition_error_$error"))
                }
            }
            override fun onResults(results: Bundle?) {
                result.complete(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty())
            }
        })
        recognizer.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, options.language)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, options.offline)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        })
        return withTimeoutOrNull(timeoutMs) { result.await() }.orEmpty()
    } finally {
        result.cancel()
        runCatching { recognizer.cancel() }
        recognizer.destroy()
    }
}
