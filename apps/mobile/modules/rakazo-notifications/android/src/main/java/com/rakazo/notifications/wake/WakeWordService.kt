package com.rakazo.notifications.wake

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.rakazo.notifications.NotificationStorage
import com.rakazo.notifications.R
import com.rakazo.notifications.cover.COVER_CHANGES
import com.rakazo.notifications.cover.CoverApi
import com.rakazo.notifications.cover.CoverBlocked
import com.rakazo.notifications.cover.CoverDraft
import com.rakazo.notifications.cover.CoverSession
import com.rakazo.notifications.cover.CoverState
import com.rakazo.notifications.cover.CoverVoice
import com.rakazo.notifications.cover.ReadAloud
import com.rakazo.notifications.cover.next
import com.rakazo.notifications.localizedContext
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Listens for the wake word with the phone's own speech recognition, sends what follows it to
 * the bot opened last, and reads the reply aloud. Only the request after the wake word leaves
 * the phone. Paused while the cover assistant or a call has the microphone.
 */
class WakeWordService : Service() {
  private val main = Handler(Looper.getMainLooper())
  private val asker = Executors.newSingleThreadExecutor()
  /** Bumped by each new request, which silences and drops the one before. */
  private val turn = AtomicInteger()
  private val lock = Object()
  @Volatile private var running = true
  @Volatile private var word = ""
  @Volatile private var ears: WakeEars? = null
  @Volatile private var voice: CoverVoice? = null
  @Volatile private var asking: CoverApi? = null
  /** Until then, anything said is the request, as after the wake word alone or a bot's question. */
  @Volatile private var awaitingUntil = 0L
  @Volatile private var quietUntil = 0L
  private var listener: Thread? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val storage = NotificationStorage(this)
    if (intent?.action == ACTION_TURN_OFF) storage.wakeWordOn = false
    if (!wanted(this)) {
      stopSelf()
      return START_NOT_STICKY
    }
    word = storage.wakeWord
    try {
      startForegroundCompat(ready = ears != null)
    } catch (error: Exception) {
      // Android only lets the microphone start while the app is in front; it retries then.
      Log.w(TAG, "Could not start listening", error)
      stopSelf()
      return START_NOT_STICKY
    }
    instance = this
    if (voice == null) voice = CoverVoice(this, languageTag())
    if (listener == null) listener = thread(name = "rakazo-wake-word") { listenLoop() }
    return START_STICKY
  }

  override fun onDestroy() {
    running = false
    if (instance === this) instance = null
    turn.incrementAndGet()
    asking?.close()
    wake()
    asker.shutdownNow()
    voice?.close()
    stopForeground(STOP_FOREGROUND_REMOVE)
    super.onDestroy()
  }

  private fun listenLoop() {
    while (running) {
      try {
        listenOnce()
      } catch (error: Throwable) {
        // A recognizer that cannot load or a microphone taken away must not end the app.
        Log.w(TAG, "Stopped listening for a while", error)
        ears?.close()
        ears = null
        pause(MIC_RETRY_MS)
      }
    }
    ears?.close()
    ears = null
  }

  private fun listenOnce() {
    if (holds.isNotEmpty()) {
      ears?.close()
      ears = null
      synchronized(lock) {
        while (running && holds.isNotEmpty()) lock.wait()
      }
      return
    }
    val current = ears ?: WakeEars.create(this, languageTag())?.also {
      ears = it
      main.post { if (running) runCatching { startForegroundCompat(ready = true) } }
    }
    if (current == null) {
      // The speech model is on its way over Wi-Fi; each try moves the download along.
      pause(MODEL_RETRY_MS)
      return
    }
    // Another app or a phone call can hold the microphone for a while.
    if (!current.listen(::listening, ::muted, ::heard)) pause(MIC_RETRY_MS)
  }

  /** Waits [ms], unless the service stops or a hold changes first. */
  private fun pause(ms: Long) {
    synchronized(lock) {
      if (running) lock.wait(ms)
    }
  }

  private fun listening() = running && holds.isEmpty()

  private fun wake() {
    synchronized(lock) { lock.notifyAll() }
  }

  /** True while the phone speaks and a moment after, so it does not hear its own voice. */
  private fun muted(): Boolean {
    val now = SystemClock.uptimeMillis()
    if (voice?.speaking == true) {
      // The engine finishes an utterance once its audio is queued, a little before it is heard.
      quietUntil = maxOf(quietUntil, now + ECHO_MS)
      if (awaitingUntil > 0) awaitingUntil = now + FOLLOW_UP_MS
    }
    return now < quietUntil
  }

  private fun heard(text: String) {
    val now = SystemClock.uptimeMillis()
    val command = WakeWord.command(word, text)
    if (command == null && now >= awaitingUntil) return
    awaitingUntil = 0
    val request = command ?: text
    turn.incrementAndGet()
    asking?.close()
    main.post { voice?.stop() }
    chime()
    if (request.isBlank()) {
      awaitingUntil = now + FOLLOW_UP_MS
      return
    }
    val mine = turn.get()
    if (running) asker.execute { ask(request, mine) }
  }

  private fun chime() {
    quietUntil = SystemClock.uptimeMillis() + CHIME_MS * 2
    runCatching {
      val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 60)
      tone.startTone(ToneGenerator.TONE_PROP_ACK, CHIME_MS.toInt())
      main.postDelayed({ tone.release() }, CHIME_MS * 2)
    }
  }

  /** Sends [request] to the bot opened last and reads the reply aloud as it is written. */
  private fun ask(request: String, mine: Int) {
    if (mine != turn.get()) return
    val session = CoverSession.load(this) ?: return say(R.string.rakazo_cover_sign_in, mine)
    val client = CoverApi(session)
    asking = client
    try {
      val me = client.userId()
      val bots = client.bots()
      val storage = NotificationStorage(this)
      val preferred = listOf(storage.lastBotId, CoverState.load(this).botId)
      val bot = preferred.firstNotNullOfOrNull { id -> bots.firstOrNull { it.id == id } } ?: bots.firstOrNull()
        ?: return say(R.string.rakazo_cover_no_bots, mine)
      val before = client.thread(bot.id, me)
      client.send(bot.id, request, before.question, CoverApi.nonce())
      follow(client, bot.id, me, before.cursor, mine)
    } catch (blocked: CoverBlocked) {
      say(if (blocked.reason == CoverBlocked.Reason.SIGN_IN) R.string.rakazo_cover_sign_in else R.string.rakazo_cover_consent, mine)
    } catch (error: Exception) {
      if (mine == turn.get()) {
        Log.w(TAG, "Could not ask the bot", error)
        say(R.string.rakazo_cover_failed, mine)
      }
    } finally {
      if (asking === client) asking = null
    }
  }

  private fun follow(client: CoverApi, botId: String, me: String, start: Int, mine: Int) {
    var cursor = start
    var writing: CoverDraft? = null
    val reading = ReadAloud()
    var failures = 0
    val until = System.currentTimeMillis() + FOLLOW_LIMIT_MS
    while (mine == turn.get() && System.currentTimeMillis() < until) {
      try {
        var changed = false
        cursor = client.follow(botId, cursor, STREAM_WAIT_MS) { event ->
          changed = event.type in COVER_CHANGES
          val written = writing.next(event)
          speak(reading.next(event, written), mine)
          writing = written
          changed || mine != turn.get()
        }
        failures = 0
        if (!changed) continue
        val next = client.thread(botId, me)
        cursor = maxOf(cursor, next.cursor)
        if (next.working) continue
        when {
          next.approval != null || next.needsPhone -> say(R.string.rakazo_cover_open_phone, mine)
          next.question != null -> awaitingUntil = SystemClock.uptimeMillis() + FOLLOW_UP_MS
        }
        return
      } catch (blocked: CoverBlocked) {
        throw blocked
      } catch (error: Exception) {
        // A dropped stream resumes from the last event; a server that stays away ends the wait.
        if (mine != turn.get() || ++failures > 3) return
        Thread.sleep(2_000L * failures)
      }
    }
  }

  private fun say(message: Int, mine: Int) {
    speak(localizedContext(this, NotificationStorage(this).locale).getString(message), mine)
  }

  private fun speak(words: String, mine: Int) {
    if (words.isBlank()) return
    main.post { if (mine == turn.get()) voice?.say(words) }
  }

  private fun languageTag() = NotificationStorage(this).locale.ifBlank { Locale.getDefault().toLanguageTag() }

  private fun startForegroundCompat(ready: Boolean) {
    val copy = localizedContext(this, NotificationStorage(this).locale)
    if (Build.VERSION.SDK_INT >= 26) {
      getSystemService(NotificationManager::class.java).createNotificationChannel(
        NotificationChannel(CHANNEL_ID, copy.getString(R.string.rakazo_wake_channel), NotificationManager.IMPORTANCE_LOW),
      )
    }
    val turnOff = PendingIntent.getService(
      this,
      0,
      Intent(this, WakeWordService::class.java).setAction(ACTION_TURN_OFF),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val notification = builder()
      .setSmallIcon(R.drawable.ic_rakazo_notification)
      .setContentTitle(
        if (ready) copy.getString(R.string.rakazo_wake_listening, word) else copy.getString(R.string.rakazo_wake_preparing),
      )
      .setContentIntent(openApp())
      .addAction(Notification.Action.Builder(null, copy.getString(R.string.rakazo_wake_turn_off), turnOff).build())
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setShowWhen(false)
      .build()
    if (Build.VERSION.SDK_INT >= 29) {
      startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }
  }

  @Suppress("DEPRECATION")
  private fun builder(): Notification.Builder =
    if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)

  private fun openApp(): PendingIntent {
    val intent = packageManager.getLaunchIntentForPackage(packageName)
      ?: Intent(Intent.ACTION_VIEW, android.net.Uri.parse("rakazo://"))
    intent.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
    return PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
  }

  companion object {
    private const val TAG = "RakazoWakeWord"
    private const val CHANNEL_ID = "rakazo_wake_word"
    private const val NOTIFICATION_ID = 1103
    private const val ACTION_TURN_OFF = "com.rakazo.notifications.WAKE_WORD_OFF"
    private const val FOLLOW_UP_MS = 8_000L
    private const val CHIME_MS = 150L
    private const val ECHO_MS = 500L
    private const val MODEL_RETRY_MS = 60_000L
    private const val MIC_RETRY_MS = 5_000L
    /** A reply on a local model can take minutes; past this the app has it. */
    private const val FOLLOW_LIMIT_MS = 15 * 60 * 1000L
    private const val STREAM_WAIT_MS = 60_000

    const val HOLD_COVER = "cover"
    const val HOLD_CALL = "call"

    @Volatile private var instance: WakeWordService? = null
    private val holds = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    val available: Boolean get() = WakeEars.available

    private fun wanted(context: Context): Boolean {
      val storage = NotificationStorage(context)
      return storage.wakeWordOn && storage.wakeWord.isNotBlank() && WakeEars.available &&
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
        CoverSession.load(context) != null
    }

    /** Starts or stops listening to match the settings; call it while the app is in front. */
    fun sync(context: Context) {
      val intent = Intent(context, WakeWordService::class.java)
      if (!wanted(context)) {
        context.stopService(intent)
        return
      }
      runCatching {
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
      }.onFailure { Log.w(TAG, "Could not start listening", it) }
    }

    /** Frees the microphone while [reason] needs it, and listens again once nothing does. */
    fun hold(reason: String, held: Boolean) {
      if (held) holds += reason else holds -= reason
      instance?.wake()
    }
  }
}
