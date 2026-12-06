package com.rakazo.notifications.cover

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * Speech to text on the phone itself. The on-device recognizer keeps audio on the phone and
 * streams partial words; where it lacks the language, its pack is requested and this attempt
 * falls back to the phone's default recognizer, which prefers offline too. Main thread only.
 */
internal class CoverSpeech(private val context: Context, private val listener: Listener) {
  interface Listener {
    fun onPartial(text: String)
    /** How loud the voice is, 0 to 1. */
    fun onLevel(level: Float)
    fun onFinal(text: String)
    /** Nothing usable was heard, or the recognizer failed; [permission] when the microphone is off. */
    fun onNothing(permission: Boolean)
  }

  private var recognizer: SpeechRecognizer? = null
  private var language = ""
  private var fellBack = false

  val available: Boolean
    get() = SpeechRecognizer.isRecognitionAvailable(context) || onDeviceAvailable()

  fun start(languageTag: String) {
    language = languageTag
    fellBack = false
    listen(onDevice = onDeviceAvailable())
  }

  /** Stops listening and lets the words heard so far arrive as the final result. */
  fun stop() {
    recognizer?.stopListening()
  }

  fun cancel() {
    recognizer?.cancel()
    release()
  }

  private fun onDeviceAvailable() =
    Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

  private fun listen(onDevice: Boolean) {
    release()
    val next =
      if (onDevice && Build.VERSION.SDK_INT >= 31) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
      else SpeechRecognizer.createSpeechRecognizer(context)
    recognizer = next
    next.setRecognitionListener(Callbacks(onDevice))
    next.startListening(intent())
  }

  private fun intent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
    .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)

  private fun release() {
    recognizer?.destroy()
    recognizer = null
  }

  private inner class Callbacks(private val onDevice: Boolean) : RecognitionListener {
    override fun onResults(results: Bundle?) {
      val text = best(results)
      release()
      if (text.isBlank()) listener.onNothing(permission = false) else listener.onFinal(text)
    }

    override fun onPartialResults(partialResults: Bundle?) {
      best(partialResults).takeIf(String::isNotBlank)?.let(listener::onPartial)
    }

    override fun onError(error: Int) {
      val missingLanguage = error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
        error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
      if (onDevice && missingLanguage && !fellBack) {
        fellBack = true
        // Fetches the language pack for next time; this attempt uses the default recognizer.
        if (Build.VERSION.SDK_INT >= 33) runCatching { recognizer?.triggerModelDownload(intent()) }
        listen(onDevice = false)
        return
      }
      release()
      listener.onNothing(permission = error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
    }

    override fun onReadyForSpeech(params: Bundle?) {}
    override fun onBeginningOfSpeech() {}
    override fun onRmsChanged(rmsdB: Float) {
      // Recognizers report roughly -2 dB in silence and 10 dB for clear speech.
      listener.onLevel(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
    }

    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {}
    override fun onEvent(eventType: Int, params: Bundle?) {}
  }

  private fun best(results: Bundle?): String =
    results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
}
