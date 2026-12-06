package com.rakazo.notifications.cover.npu

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.QnnConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.rakazo.notifications.cover.CoverSpeech
import com.rakazo.notifications.cover.SystemSpeech
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/** Found by name from [CoverSpeech.create]; only builds made with npu-speech/build.sh have it. */
internal class NpuSpeechFactory : CoverSpeech.Factory {
  override fun create(context: Context, listener: CoverSpeech.Listener): CoverSpeech? {
    val model = SenseVoiceModel.forThisPhone(context) ?: return null
    if (!model.usable()) return null
    if (!model.ready) {
      model.fetch()
      return null
    }
    return NpuSpeech(context, model, listener)
  }
}

/**
 * Speech to text on the Snapdragon NPU. This engine reads the microphone itself: speech ends after
 * a pause, when the person stops, or when the model's [SenseVoiceModel.SECONDS] are full, and the
 * words so far are recognized again while the person speaks. Should the NPU refuse the model, the
 * phone's recognizer takes over.
 */
internal class NpuSpeech(
  private val context: Context,
  private val model: SenseVoiceModel,
  private val listener: CoverSpeech.Listener,
) : CoverSpeech {
  private val main = Handler(Looper.getMainLooper())
  private val decoder = Executors.newSingleThreadExecutor()
  private val fallback by lazy { SystemSpeech(context, listener) }

  // Main thread only.
  private var current = 0
  private var session: Session? = null
  private var failed = false
  private var requested = false

  // Decoder thread only.
  private var recognizer: OfflineRecognizer? = null

  override val available: Boolean
    get() = !failed || fallback.available

  override fun start(languageTag: String) {
    if (failed) return fallback.start(languageTag)
    if (!requested) {
      requested = true
      val language = Locale.forLanguageTag(languageTag).language.takeIf { it in LANGUAGES }.orEmpty()
      decoder.execute { load(language) }
    }
    val next = Session(++current)
    session = next
    thread(name = "rakazo-npu-mic") {
      runCatching { next.record() }.onFailure {
        Log.w(TAG, "Could not listen", it)
        next.end("")
      }
    }
  }

  override fun stop() {
    if (failed) return fallback.stop()
    session?.stopped = true
  }

  override fun cancel() {
    if (failed) return fallback.cancel()
    current++
    session?.stopped = true
    session = null
  }

  override fun close() {
    cancel()
    if (failed) fallback.close()
    decoder.execute {
      recognizer?.release()
      recognizer = null
    }
    decoder.shutdown()
  }

  private fun load(language: String) {
    val loaded = runCatching {
      OfflineRecognizer.prependAdspLibraryPath(model.skeletonDir())
      model.loading()
      OfflineRecognizer(
        config = OfflineRecognizerConfig(
          modelConfig = OfflineModelConfig(
            provider = "qnn",
            tokens = model.tokens.path,
            senseVoice = OfflineSenseVoiceModelConfig(
              language = language,
              qnnConfig = QnnConfig(
                backendLib = "libQnnHtp.so",
                systemLib = "libQnnSystem.so",
                contextBinary = model.contextBinary.path,
              ),
            ),
          ),
        ),
      )
    }.onFailure { Log.w(TAG, "The NPU could not load the speech model", it) }.getOrNull()
    model.loaded(ok = loaded != null)
    recognizer = loaded
    if (loaded == null) main.post { failed = true }
  }

  /** Decodes on the decoder thread, after the model has loaded. Empty when nothing could be read. */
  private fun recognize(samples: FloatArray): String {
    val active = recognizer ?: return ""
    return runCatching {
      val stream = active.createStream()
      try {
        stream.acceptWaveform(samples, SAMPLE_RATE)
        active.decode(stream)
        active.getResult(stream).text.trim()
      } finally {
        stream.release()
      }
    }.onFailure { Log.w(TAG, "Could not recognize speech", it) }.getOrDefault("")
  }

  private fun deliver(token: Int, block: () -> Unit) {
    main.post {
      if (token == current) block()
    }
  }

  private inner class Session(private val token: Int) {
    @Volatile var stopped = false
    private val decoding = AtomicBoolean(false)

    fun record() {
      val vad = runCatching { Vad(context.assets, VAD) }.getOrElse {
        Log.w(TAG, "Could not load voice detection", it)
        main.post { failed = true }
        return end("")
      }
      try {
        listen(vad)
      } finally {
        vad.release()
      }
    }

    private fun listen(vad: Vad) {
      val samples = FloatArray(SAMPLE_RATE * SenseVoiceModel.SECONDS)
      val chunk = ShortArray(SAMPLE_RATE * CHUNK_MS / 1000)
      val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
      val audio = runCatching {
        AudioRecord(
          MediaRecorder.AudioSource.VOICE_RECOGNITION,
          SAMPLE_RATE,
          AudioFormat.CHANNEL_IN_MONO,
          AudioFormat.ENCODING_PCM_16BIT,
          max(minimum, chunk.size * 4),
        )
      }.getOrNull()
      if (audio?.state != AudioRecord.STATE_INITIALIZED) {
        audio?.release()
        val denied = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        deliver(token) { finish(); listener.onNothing(permission = denied) }
        return
      }
      var count = 0
      var heard = false
      var quietMs = 0
      var nextPartial = 0L
      val started = SystemClock.uptimeMillis()
      try {
        audio.startRecording()
        while (!stopped) {
          val read = audio.read(chunk, 0, chunk.size)
          if (read <= 0) break
          val fresh = FloatArray(read) { chunk[it] / 32768f }
          val room = minOf(read, samples.size - count)
          fresh.copyInto(samples, count, 0, room)
          count += room
          val db = 20 * log10(sqrt(fresh.sumOf { it * it.toDouble() } / read).toFloat() + 1e-6f)
          deliver(token) { listener.onLevel(((db - SILENT_DB) / (LOUD_DB - SILENT_DB)).coerceIn(0f, 1f)) }
          vad.acceptWaveform(fresh)
          if (vad.isSpeechDetected()) {
            heard = true
            quietMs = 0
          } else if (heard) {
            quietMs += CHUNK_MS
          } else if (count > PREROLL) {
            // Before speech, keep only the lead-in voice detection needs, so the model's seconds go to words.
            samples.copyInto(samples, 0, count - PREROLL, count)
            count = PREROLL
          }
          val now = SystemClock.uptimeMillis()
          if (!heard && now - started > NO_SPEECH_MS) break
          if (heard && (quietMs >= END_SILENCE_MS || count == samples.size)) break
          if (heard && now >= nextPartial) {
            nextPartial = now + PARTIAL_MS
            partial(samples.copyOf(count))
          }
        }
      } finally {
        runCatching { audio.stop() }
        audio.release()
      }
      val words = if (heard) samples.copyOf(count) else null
      decoder.execute { end(words?.let(::recognize).orEmpty()) }
    }

    fun end(text: String) {
      deliver(token) {
        finish()
        if (text.isBlank()) listener.onNothing(permission = false) else listener.onFinal(text)
      }
    }

    /** Recognizes the words so far unless the previous attempt is still running. */
    private fun partial(samples: FloatArray) {
      if (!decoding.compareAndSet(false, true)) return
      decoder.execute {
        try {
          val text = recognize(samples)
          if (text.isNotBlank() && !stopped) deliver(token) { listener.onPartial(text) }
        } finally {
          decoding.set(false)
        }
      }
    }

    private fun finish() {
      if (session === this) session = null
      listener.onLevel(0f)
    }
  }

  private companion object {
    const val TAG = "RakazoNpuSpeech"
    const val SAMPLE_RATE = 16_000
    const val CHUNK_MS = 100
    const val PREROLL = SAMPLE_RATE * 6 / 10
    const val PARTIAL_MS = 600L
    /** After the voice detector's own quarter second. */
    const val END_SILENCE_MS = 600
    const val NO_SPEECH_MS = 6_000L
    const val SILENT_DB = -55f
    const val LOUD_DB = -20f

    /** Silero voice detection, which npu-speech/build.sh puts in the app's assets. */
    val VAD = VadModelConfig(
      sileroVadModelConfig = SileroVadModelConfig(
        model = "rakazo-npu-speech/silero_vad.onnx",
        maxSpeechDuration = SenseVoiceModel.SECONDS.toFloat(),
      ),
    )

    /** What SenseVoice can be told to expect; anything else is detected. */
    val LANGUAGES = setOf("ko", "en", "ja", "zh", "yue")
  }
}
