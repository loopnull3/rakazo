package com.rakazo.notifications.wake.npu

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.rakazo.notifications.cover.npu.SenseVoiceModel
import com.rakazo.notifications.wake.WakeEars
import java.util.Locale

/** Found by name from [WakeEars.create]. */
internal class SherpaWakeEarsFactory : WakeEars.Factory {
  override fun create(context: Context, languageTag: String): WakeEars? {
    val model = SenseVoiceModel.forListening(context)
    if (!model.ready) {
      model.fetch()
      return null
    }
    val language = Locale.forLanguageTag(languageTag).language.takeIf { it in LANGUAGES }.orEmpty()
    val recognizer = model.recognizer(language) ?: return null
    val vad = runCatching {
      Vad(
        context.assets,
        VadModelConfig(
          sileroVadModelConfig = SileroVadModelConfig(
            model = "rakazo-npu-speech/silero_vad.onnx",
            // Long enough that a short breath after the wake word keeps the request in one utterance.
            minSilenceDuration = 0.7f,
            maxSpeechDuration = model.seconds.toFloat(),
          ),
        ),
      )
    }.getOrElse {
      Log.w(TAG, "Could not load voice detection", it)
      recognizer.release()
      return null
    }
    return SherpaWakeEars(recognizer, vad)
  }

  private companion object {
    const val TAG = "RakazoWakeEars"
    val LANGUAGES = setOf("ko", "en", "ja", "zh", "yue")
  }
}

/** Silero voice detection finds each utterance, and SenseVoice reads it. */
internal class SherpaWakeEars(private val recognizer: OfflineRecognizer, private val vad: Vad) : WakeEars {
  override fun listen(keepGoing: () -> Boolean, muted: () -> Boolean, heard: (String) -> Unit): Boolean {
    val chunk = ShortArray(SAMPLE_RATE * CHUNK_MS / 1000)
    val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
    val audio = runCatching {
      // Room for the seconds a recognition takes while the microphone keeps going.
      AudioRecord(
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        SAMPLE_RATE,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
        maxOf(minimum, SAMPLE_RATE * 2 * BUFFER_SECONDS),
      )
    }.getOrNull()
    if (audio?.state != AudioRecord.STATE_INITIALIZED) {
      audio?.release()
      return false
    }
    var wasMuted = false
    try {
      audio.startRecording()
      while (keepGoing()) {
        val read = audio.read(chunk, 0, chunk.size)
        if (read <= 0) return false
        if (muted()) {
          wasMuted = true
          continue
        }
        if (wasMuted) {
          vad.reset()
          wasMuted = false
        }
        vad.acceptWaveform(FloatArray(read) { chunk[it] / 32768f })
        while (!vad.empty() && keepGoing()) {
          val samples = vad.front().samples
          vad.pop()
          val text = recognize(samples)
          if (text.isNotBlank()) heard(text)
        }
      }
    } finally {
      runCatching { audio.stop() }
      audio.release()
      vad.reset()
    }
    return true
  }

  override fun close() {
    vad.release()
    recognizer.release()
  }

  private fun recognize(samples: FloatArray): String = runCatching {
    val stream = recognizer.createStream()
    try {
      stream.acceptWaveform(samples, SAMPLE_RATE)
      recognizer.decode(stream)
      recognizer.getResult(stream).text.trim()
    } finally {
      stream.release()
    }
  }.onFailure { Log.w(TAG, "Could not recognize speech", it) }.getOrDefault("")

  private companion object {
    const val TAG = "RakazoWakeEars"
    const val SAMPLE_RATE = 16_000
    const val CHUNK_MS = 100
    const val BUFFER_SECONDS = 4
  }
}
