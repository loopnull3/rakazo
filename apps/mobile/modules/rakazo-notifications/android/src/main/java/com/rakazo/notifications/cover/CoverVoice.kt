package com.rakazo.notifications.cover

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale

/** Reads replies aloud with the phone's own text-to-speech voice. */
internal class CoverVoice(context: Context, private val languageTag: String) {
  private var ready = false
  private val waiting = mutableListOf<String>()
  private var spoken = 0
  // Last: a phone without a voice answers from within the constructor.
  private val tts = TextToSpeech(context.applicationContext) { status -> started(status) }

  private fun started(status: Int) {
    if (status != TextToSpeech.SUCCESS) {
      Log.w(TAG, "No text-to-speech voice; replies stay on screen")
      waiting.clear()
      return
    }
    val language = tts.setLanguage(Locale.forLanguageTag(languageTag))
    if (language < TextToSpeech.LANG_AVAILABLE) Log.w(TAG, "No voice for $languageTag; using the default")
    tts.setAudioAttributes(
      AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build(),
    )
    ready = true
    waiting.forEach(::say)
    waiting.clear()
  }

  /** Reads [text] after whatever is still being read. */
  fun say(text: String) {
    if (text.isBlank()) return
    if (!ready) {
      waiting += text
      return
    }
    for (part in text.chunked(TextToSpeech.getMaxSpeechInputLength())) {
      tts.speak(part, TextToSpeech.QUEUE_ADD, null, "rakazo-cover-${spoken++}")
    }
  }

  /** True while a reply is being read; safe to ask from any thread. */
  val speaking: Boolean get() = tts.isSpeaking

  fun stop() {
    waiting.clear()
    if (ready) tts.stop()
  }

  fun close() {
    tts.shutdown()
  }

  private companion object {
    const val TAG = "RakazoCoverVoice"
  }
}

/**
 * Picks what to read aloud of a reply while the bot writes it: each sentence once it ends, and
 * the rest when its message lands. Text already read is found again in the message, so it is not
 * read twice.
 */
internal class ReadAloud {
  /** What of the reply being written has been read, as written. */
  private var said = ""

  /** The next words to read after [event], with [draft] the reply as far as it has streamed. */
  fun next(event: CoverEvent, draft: CoverDraft?): String {
    val landed = event.type == "thread.message.created" && event.payload.optString("role") == "bot"
    val text = if (landed) {
      event.payload.optJSONArray("blocks").objects()
        .filter { it.optString("kind") == "text" }
        .joinToString("\n\n") { it.optString("text") }
    } else {
      draft?.text.orEmpty()
    }
    val needle = said.trim()
    val at = if (needle.isEmpty()) -1 else text.indexOf(needle)
    val start = if (at < 0) 0 else at + needle.length
    val rest = text.substring(start)
    val end = if (landed) rest.length else SENTENCE_END.findAll(rest).lastOrNull()?.range?.last?.plus(1) ?: 0
    said = if (landed) "" else text.substring(0, start + end)
    return readable(rest.substring(0, end))
  }

  private companion object {
    /** A sentence ends at a line break, or at a stop with a space after it ("1." starts a list). */
    val SENTENCE_END = Regex("""(?<!\d)\.(?=\s)|[!?…。！？](?=\s)|\n""")
  }
}
