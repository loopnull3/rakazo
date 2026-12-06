package com.rakazo.notifications.wake

import android.content.Context

/** Hears speech on the microphone and recognizes it on the phone, one utterance at a time. */
internal interface WakeEars {
  /**
   * Reads the microphone while [keepGoing] answers true, and hands [heard] the words of each
   * utterance. Audio is dropped while [muted] answers true, so the phone does not hear itself.
   * False when the microphone could not open or stopped giving audio.
   */
  fun listen(keepGoing: () -> Boolean, muted: () -> Boolean, heard: (String) -> Unit): Boolean

  /** Frees the models; on the thread that listened. */
  fun close()

  fun interface Factory {
    /** Null while the speech model is still being fetched. */
    fun create(context: Context, languageTag: String): WakeEars?
  }

  companion object {
    private const val FACTORY = "com.rakazo.notifications.wake.npu.SherpaWakeEarsFactory"

    /** Only builds made with npu-speech/build.sh can listen for a wake word. */
    private val factory: Factory? by lazy {
      runCatching { Class.forName(FACTORY).getDeclaredConstructor().newInstance() as Factory }.getOrNull()
    }

    val available: Boolean get() = factory != null

    fun create(context: Context, languageTag: String): WakeEars? = factory?.create(context, languageTag)
  }
}
