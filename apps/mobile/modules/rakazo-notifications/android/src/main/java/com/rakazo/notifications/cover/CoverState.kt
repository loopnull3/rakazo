package com.rakazo.notifications.cover

import android.content.Context

/** What the cover screen last showed, so the widget can draw it without a network call. */
internal data class CoverState(
  val botId: String = "",
  val botName: String = "",
  val reply: String = "",
  val working: Boolean = false,
  val needsPhone: Boolean = false,
  val approval: CoverApproval? = null,
) {
  fun withThread(thread: CoverThread) = copy(
    reply = thread.reply ?: reply,
    working = thread.working,
    needsPhone = thread.needsPhone,
    approval = thread.approval,
  )

  fun save(context: Context) {
    prefs(context).edit()
      .putString(BOT_ID, botId)
      .putString(BOT_NAME, botName)
      .putString(REPLY, reply.take(MAX_REPLY))
      .putBoolean(WORKING, working)
      .putBoolean(NEEDS_PHONE, needsPhone)
      .putString(APPROVAL_RUN, approval?.runId)
      .putString(APPROVAL_MESSAGE, approval?.messageId)
      .putString(APPROVAL_TITLE, approval?.title)
      .putString(APPROVAL_DETAIL, approval?.detail)
      .apply()
  }

  companion object {
    private const val PREFERENCES = "rakazo.cover"
    private const val BOT_ID = "bot_id"
    private const val BOT_NAME = "bot_name"
    private const val REPLY = "reply"
    private const val WORKING = "working"
    private const val NEEDS_PHONE = "needs_phone"
    private const val APPROVAL_RUN = "approval_run"
    private const val APPROVAL_MESSAGE = "approval_message"
    private const val APPROVAL_TITLE = "approval_title"
    private const val APPROVAL_DETAIL = "approval_detail"
    /** More than a cover screen can show; keeps a long reply out of preferences. */
    private const val MAX_REPLY = 4_000

    private fun prefs(context: Context) = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun load(context: Context): CoverState {
      val prefs = prefs(context)
      val run = prefs.getString(APPROVAL_RUN, null)
      val message = prefs.getString(APPROVAL_MESSAGE, null)
      return CoverState(
        botId = prefs.getString(BOT_ID, "").orEmpty(),
        botName = prefs.getString(BOT_NAME, "").orEmpty(),
        reply = prefs.getString(REPLY, "").orEmpty(),
        working = prefs.getBoolean(WORKING, false),
        needsPhone = prefs.getBoolean(NEEDS_PHONE, false),
        approval = if (run != null && message != null) {
          CoverApproval(
            run,
            message,
            prefs.getString(APPROVAL_TITLE, "").orEmpty(),
            prefs.getString(APPROVAL_DETAIL, null),
          )
        } else null,
      )
    }

    /** Signing out forgets the chat, so the widget shows nothing of the last account. */
    fun clear(context: Context) {
      prefs(context).edit().clear().apply()
    }
  }
}
