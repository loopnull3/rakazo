package com.rakazo.notifications.cover

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.rakazo.notifications.NotificationStorage
import com.rakazo.notifications.R
import com.rakazo.notifications.localizedContext
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * A voice assistant sized for the Galaxy Z Flip Flex Window: speak to the chosen bot, read its
 * reply, and answer its approvals. Speech is recognized on the phone; the words go to the same
 * server and session as the app.
 */
class CoverAssistantActivity : Activity(), CoverSpeech.Listener {
  private val main = Handler(Looper.getMainLooper())
  private val worker: ExecutorService = Executors.newSingleThreadExecutor()
  private val follower: ExecutorService = Executors.newSingleThreadExecutor()
  private var following: Future<*>? = null
  @Volatile private var destroyed = false

  private var api: CoverApi? = null
  private var userId = ""
  private var bots: List<CoverBot> = emptyList()
  private var state = CoverState()
  private var thread: CoverThread? = null
  private var notice: Int? = null
  private var heard = ""
  private var listening = false
  private var sending = false
  private var pendingAction: Intent? = null
  private var speech: CoverSpeech? = null
  private var voice: CoverVoice? = null
  /** The face smiles until then, after a reply or a tap. */
  private var happyUntil = 0L
  /** The reply the bot is writing, shown until the chat is read again. */
  private var draft: CoverDraft? = null

  private lateinit var botView: TextView
  private lateinit var faceView: CoverFaceView
  private lateinit var textView: TextView
  private lateinit var scrollView: ScrollView
  private lateinit var heardView: TextView
  private lateinit var approvalRow: LinearLayout
  private lateinit var micButton: ImageButton

  // The cover screen follows the language picked in the app, like its notifications.
  override fun attachBaseContext(base: Context) {
    super.attachBaseContext(localizedContext(base, NotificationStorage(base).locale))
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    if (Build.VERSION.SDK_INT >= 27) {
      setShowWhenLocked(true)
      setTurnScreenOn(true)
    } else {
      @Suppress("DEPRECATION")
      window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
    }
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    setContentView(layout())
    state = CoverState.load(this)
    render()
    handle(intent)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    handle(intent)
  }

  override fun onStop() {
    // The microphone stays off whenever the screen is not in front of the person.
    if (listening) stopListening(cancel = true)
    voice?.stop()
    super.onStop()
  }

  override fun onDestroy() {
    destroyed = true
    api?.close()
    speech?.close()
    voice?.close()
    worker.shutdownNow()
    follower.shutdownNow()
    super.onDestroy()
  }

  override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
    super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    if (requestCode != MICROPHONE_REQUEST) return
    if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startListening()
    else show(R.string.rakazo_cover_mic_denied)
  }

  private fun handle(intent: Intent?) {
    pendingAction = intent
    load(state.botId)
  }

  /** Reads the session, the bots and the chosen bot's chat, then does what the widget asked. */
  private fun load(preferredBotId: String) {
    background {
      val session = CoverSession.load(this) ?: throw CoverBlocked(CoverBlocked.Reason.SIGN_IN)
      val client = CoverApi(session)
      val me = client.userId()
      val list = client.bots()
      val bot = list.firstOrNull { it.id == preferredBotId } ?: list.firstOrNull()
      val chat = bot?.let { client.thread(it.id, me) }
      ui {
        api = client
        userId = me
        bots = list
        if (bot == null || chat == null) {
          show(R.string.rakazo_cover_no_bots)
          return@ui
        }
        if (bot.id != state.botId) state = CoverState(botId = bot.id, botName = bot.name)
        state = state.copy(botName = bot.name)
        apply(chat)
        if (chat.working) follow()
        act(pendingAction)
      }
    }
  }

  private fun act(intent: Intent?) {
    pendingAction = null
    when (intent?.action) {
      CoverWidget.ACTION_LISTEN -> startListening()
      CoverWidget.ACTION_ALLOW, CoverWidget.ACTION_DENY -> {
        val approval = thread?.approval ?: return
        // A widget button drawn for an earlier card must not answer a newer one.
        if (approval.runId != intent.getStringExtra(CoverWidget.EXTRA_RUN_ID)) return
        if (approval.messageId != intent.getStringExtra(CoverWidget.EXTRA_MESSAGE_ID)) return
        decide(approval, if (intent.action == CoverWidget.ACTION_ALLOW) "allow" else "deny")
      }
    }
  }

  private fun apply(next: CoverThread, writing: CoverDraft? = null) {
    if (thread != null && next.reply != null && next.reply != state.reply) smile(HAPPY_MS)
    thread = next
    draft = writing
    notice = null
    state = state.withThread(next)
    state.save(this)
    render()
    CoverWidget.render(this)
  }

  private fun nextBot() {
    if (bots.size < 2 || listening || sending) return
    val index = bots.indexOfFirst { it.id == state.botId }
    val bot = bots[(index + 1) % bots.size]
    following?.cancel(true)
    api?.close()
    state = CoverState(botId = bot.id, botName = bot.name)
    thread = null
    heard = ""
    render()
    load(bot.id)
  }

  private fun toggleListening() {
    if (listening) stopListening(cancel = false) else startListening()
  }

  private fun startListening() {
    if (listening || sending || api == null || thread?.approval != null) return
    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE_REQUEST)
      return
    }
    val recognizer = speech ?: CoverSpeech.create(this, this).also { speech = it }
    if (!recognizer.available) {
      show(R.string.rakazo_cover_no_speech)
      return
    }
    // The phone listens to the person, not to itself.
    voice?.stop()
    listening = true
    notice = null
    heard = ""
    render()
    recognizer.start(languageTag())
  }

  private fun languageTag() = NotificationStorage(this).locale.ifBlank { Locale.getDefault().toLanguageTag() }

  private fun say(words: String) {
    (voice ?: CoverVoice(this, languageTag()).also { voice = it }).say(words)
  }

  private fun stopListening(cancel: Boolean) {
    if (cancel) {
      speech?.cancel()
      listening = false
      render()
    } else {
      speech?.stop()
    }
  }

  override fun onLevel(level: Float) {
    faceView.level = level
  }

  override fun onPartial(text: String) {
    heard = text
    render()
  }

  override fun onFinal(text: String) {
    listening = false
    heard = text
    send(text)
  }

  override fun onNothing(permission: Boolean) {
    listening = false
    show(if (permission) R.string.rakazo_cover_mic_denied else R.string.rakazo_cover_didnt_catch)
  }

  private fun send(text: String) {
    val client = api ?: return
    val botId = state.botId
    val question = thread?.question
    sending = true
    render()
    background(onDone = { sending = false }) {
      client.send(botId, text, question, CoverApi.nonce())
      ui {
        state = state.copy(working = true)
        render()
        follow(aloud = true)
      }
    }
  }

  private fun decide(approval: CoverApproval, answer: String) {
    val keyguard = getSystemService(KeyguardManager::class.java)
    // Allowing acts for the person, so a locked phone asks for its unlock first; Deny never does.
    if (answer == "allow" && keyguard?.isKeyguardLocked == true) {
      if (Build.VERSION.SDK_INT < 26) {
        show(R.string.rakazo_cover_unlock)
        return
      }
      keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
        override fun onDismissSucceeded() = sendAnswer(approval, answer)
        override fun onDismissCancelled() = show(R.string.rakazo_cover_unlock)
        override fun onDismissError() = show(R.string.rakazo_cover_unlock)
      })
      return
    }
    sendAnswer(approval, answer)
  }

  private fun sendAnswer(approval: CoverApproval, answer: String) {
    val client = api ?: return
    val botId = state.botId
    sending = true
    render()
    background(onDone = { sending = false }) {
      // Re-read the live card, so an answer only ever reaches the card the person saw.
      val fresh = client.thread(botId, userId)
      if (fresh.approval != approval) {
        ui { apply(fresh) }
        return@background
      }
      client.answer(botId, approval.runId, approval.messageId, answer, CoverApi.nonce())
      ui {
        apply(fresh.copy(approval = null, working = true))
        follow(aloud = true)
      }
    }
  }

  /**
   * Follows the chat's events and re-reads it after each change, until the run finishes or
   * waits for the person. Events that arrive during a read are covered by that read. Meanwhile
   * the reply shows as the bot writes it, and after the person spoke or answered here, [aloud]
   * reads it out sentence by sentence.
   */
  private fun follow(aloud: Boolean = false) {
    val client = api ?: return
    val botId = state.botId
    val me = userId
    val start = thread?.cursor ?: -1
    following?.cancel(true)
    following = follower.submit {
      var cursor = start
      var failures = 0
      var writing: CoverDraft? = null
      val reading = if (aloud) ReadAloud() else null
      val until = System.currentTimeMillis() + FOLLOW_LIMIT_MS
      while (!destroyed && !Thread.currentThread().isInterrupted && System.currentTimeMillis() < until) {
        try {
          var changed = false
          cursor = client.follow(botId, cursor, STREAM_WAIT_MS) { event ->
            changed = event.type in CHANGES
            val written = writing.next(event)
            val words = reading?.next(event, written).orEmpty()
            if (words.isNotBlank()) ui { if (state.botId == botId) say(words) }
            // A change re-reads the chat below, which shows the draft along with it.
            if (!changed && written != writing) {
              ui {
                if (state.botId == botId) {
                  draft = written
                  render()
                }
              }
            }
            writing = written
            changed
          }
          failures = 0
          if (!changed) continue
          val next = client.thread(botId, me)
          cursor = maxOf(cursor, next.cursor)
          val shown = writing
          ui { if (state.botId == botId) apply(next, shown) }
          if (!next.working) break
        } catch (blocked: CoverBlocked) {
          break
        } catch (error: Exception) {
          // A dropped stream resumes from the last event; a server that stays away ends the wait.
          if (destroyed || ++failures > 3) {
            if (!destroyed) Log.w(TAG, "Stopped following the chat", error)
            break
          }
          try {
            Thread.sleep(2_000L * failures)
          } catch (_: InterruptedException) {
            break
          }
        }
      }
    }
  }

  private fun show(message: Int) {
    notice = message
    render()
  }

  private fun smile(durationMs: Long) {
    happyUntil = SystemClock.uptimeMillis() + durationMs
    main.postDelayed({ if (!destroyed) render() }, durationMs)
  }

  private fun mood(approval: CoverApproval?): CoverMood = when {
    listening -> CoverMood.LISTENING
    notice == R.string.rakazo_cover_didnt_catch || notice == R.string.rakazo_cover_unlock -> CoverMood.ASKING
    notice != null -> CoverMood.SAD
    approval != null || thread?.question != null || state.needsPhone -> CoverMood.ASKING
    sending || state.working -> CoverMood.THINKING
    SystemClock.uptimeMillis() < happyUntil -> CoverMood.HAPPY
    else -> CoverMood.IDLE
  }

  private fun render() {
    val approval = thread?.approval ?: state.approval
    val writing = draft?.text?.takeIf { state.working && it.isNotBlank() }
    botView.text = state.botName.ifBlank { getString(R.string.rakazo_cover_title) } +
      if (bots.size > 1) "  ›" else ""
    faceView.mood = mood(approval)
    // The face shows what the assistant is doing; screen readers hear it in words.
    faceView.contentDescription = when {
      listening -> getString(R.string.rakazo_cover_listening)
      sending || state.working -> getString(R.string.rakazo_cover_working)
      else -> null
    }
    textView.text = when {
      notice != null -> getString(notice!!)
      approval != null -> listOfNotNull(approval.title, approval.detail).joinToString("\n\n")
      state.needsPhone -> getString(R.string.rakazo_cover_open_phone)
      thread?.question != null -> thread?.question?.text
      writing != null -> readable(writing)
      else -> state.reply.ifBlank { getString(R.string.rakazo_cover_tap_to_speak) }
    }
    // The newest words of a reply being written stay in view.
    if (writing != null) scrollView.post { scrollView.scrollTo(0, textView.height) }
    heardView.text = heard
    heardView.visibility = if (heard.isBlank()) View.GONE else View.VISIBLE
    approvalRow.visibility = if (approval != null) View.VISIBLE else View.GONE
    micButton.visibility = if (approval != null) View.GONE else View.VISIBLE
    micButton.isEnabled = !sending
    micButton.contentDescription =
      getString(if (listening) R.string.rakazo_cover_stop else R.string.rakazo_cover_speak)
    (micButton.background as? GradientDrawable)?.setColor(if (listening) LISTENING_COLOR else Color.WHITE)
  }

  private fun layout(): View {
    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setBackgroundColor(Color.BLACK)
    }
    botView = TextView(this).apply {
      setTextColor(Color.WHITE)
      textSize = 16f
      setTypeface(typeface, Typeface.BOLD)
      maxLines = 1
      contentDescription = getString(R.string.rakazo_cover_next_bot)
      setOnClickListener { nextBot() }
    }
    faceView = CoverFaceView(this).apply {
      // A tap makes it smile, as a pet would.
      setOnClickListener { if (mood == CoverMood.IDLE) { smile(PET_MS); render() } }
    }
    textView = TextView(this).apply {
      setTextColor(Color.WHITE)
      textSize = 18f
      setLineSpacing(0f, 1.15f)
    }
    val scroll = ScrollView(this).apply { addView(textView) }
    scrollView = scroll
    heardView = TextView(this).apply {
      setTextColor(MUTED_COLOR)
      textSize = 14f
      maxLines = 2
    }
    approvalRow = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      addView(
        choice(R.string.rakazo_cover_deny, DENY_COLOR, Color.WHITE) { answerFromScreen("deny") },
        LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginEnd = dp(8) },
      )
      addView(
        choice(R.string.rakazo_cover_allow, Color.WHITE, Color.BLACK) { answerFromScreen("allow") },
        LinearLayout.LayoutParams(0, dp(52), 1f),
      )
    }
    micButton = ImageButton(this).apply {
      setImageResource(R.drawable.rakazo_cover_mic)
      background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
      setOnClickListener { toggleListening() }
    }
    root.addView(botView)
    root.addView(faceView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(112)))
    root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(4) })
    root.addView(heardView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
    root.addView(approvalRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
    root.addView(micButton, LinearLayout.LayoutParams(dp(64), dp(64)).apply {
      gravity = Gravity.CENTER_HORIZONTAL
      topMargin = dp(10)
    })
    // The Flex Window's cameras cut into the screen, so content keeps to the safe area.
    val padding = dp(16)
    root.setOnApplyWindowInsetsListener { view, insets ->
      val left: Int
      val top: Int
      val right: Int
      val bottom: Int
      if (Build.VERSION.SDK_INT >= 30) {
        val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        left = safe.left; top = safe.top; right = safe.right; bottom = safe.bottom
      } else {
        @Suppress("DEPRECATION")
        left = insets.systemWindowInsetLeft
        @Suppress("DEPRECATION")
        top = insets.systemWindowInsetTop
        @Suppress("DEPRECATION")
        right = insets.systemWindowInsetRight
        @Suppress("DEPRECATION")
        bottom = insets.systemWindowInsetBottom
      }
      view.setPadding(padding + left, padding + top, padding + right, padding + bottom)
      insets
    }
    return root
  }

  private fun answerFromScreen(answer: String) {
    val approval = thread?.approval ?: return
    if (!sending) decide(approval, answer)
  }

  private fun choice(label: Int, fill: Int, text: Int, onClick: () -> Unit) = Button(this).apply {
    setText(label)
    setTextColor(text)
    textSize = 16f
    isAllCaps = false
    background = GradientDrawable().apply {
      cornerRadius = dp(26).toFloat()
      setColor(fill)
    }
    setOnClickListener { onClick() }
  }

  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

  private fun ui(block: () -> Unit) {
    main.post { if (!destroyed) block() }
  }

  /** Runs [block] off the main thread and shows what went wrong, if anything did. */
  private fun background(onDone: () -> Unit = {}, block: () -> Unit) {
    if (destroyed) return
    worker.execute {
      try {
        block()
      } catch (blocked: CoverBlocked) {
        ui {
          show(
            when (blocked.reason) {
              CoverBlocked.Reason.SIGN_IN -> R.string.rakazo_cover_sign_in
              CoverBlocked.Reason.CONSENT -> R.string.rakazo_cover_consent
            },
          )
        }
      } catch (error: Exception) {
        Log.w(TAG, "Cover screen request failed", error)
        ui { show(R.string.rakazo_cover_failed) }
      } finally {
        ui {
          onDone()
          render()
        }
      }
    }
  }

  private companion object {
    const val TAG = "RakazoCover"
    const val MICROPHONE_REQUEST = 41
    /** A reply on a local model can take minutes; past this the app has it. */
    const val FOLLOW_LIMIT_MS = 15 * 60 * 1000L
    const val STREAM_WAIT_MS = 60_000
    const val HAPPY_MS = 2_500L
    const val PET_MS = 1_200L
    val MUTED_COLOR = Color.rgb(160, 160, 160)
    val DENY_COLOR = Color.rgb(58, 58, 60)
    val LISTENING_COLOR = Color.rgb(255, 69, 58)
    /** Events after which the cover's copy of the chat is out of date. */
    val CHANGES = setOf(
      "thread.message.created", "thread.message.updated", "thread.cleared", "thread.ask",
      "run.waiting_input", "run.completed", "run.failed", "run.cancelled",
      "computer.takeover.requested",
    )
  }
}
