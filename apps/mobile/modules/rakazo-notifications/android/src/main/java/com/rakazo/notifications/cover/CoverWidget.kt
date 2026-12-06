package com.rakazo.notifications.cover

import android.app.ActivityOptions
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import com.rakazo.notifications.NotificationStorage
import com.rakazo.notifications.R
import com.rakazo.notifications.localizedContext
import org.json.JSONObject
import java.util.concurrent.Executors

/** The Flex Window widget: the bot's latest reply, a microphone, and Allow or Deny for its approvals. */
class CoverWidgetProvider : AppWidgetProvider() {
  override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
    CoverWidget.render(context)
  }
}

internal object CoverWidget {
  const val ACTION_OPEN = "com.rakazo.notifications.cover.OPEN"
  const val ACTION_LISTEN = "com.rakazo.notifications.cover.LISTEN"
  const val ACTION_ALLOW = "com.rakazo.notifications.cover.ALLOW"
  const val ACTION_DENY = "com.rakazo.notifications.cover.DENY"
  const val EXTRA_RUN_ID = "runId"
  const val EXTRA_MESSAGE_ID = "messageId"

  /** The Flex Window's display, as Samsung's Flex Window guide launches activities onto it. */
  private const val COVER_DISPLAY_ID = 1
  /** The face's size in the widget layout. */
  private const val FACE_WIDTH_DP = 320
  private const val FACE_HEIGHT_DP = 72
  private val executor = Executors.newSingleThreadExecutor()

  private fun ids(context: Context): IntArray =
    AppWidgetManager.getInstance(context)
      .getAppWidgetIds(ComponentName(context, CoverWidgetProvider::class.java))

  fun render(context: Context) {
    val ids = ids(context)
    if (ids.isEmpty()) return
    val copy = localizedContext(context, NotificationStorage(context).locale)
    val state = CoverState.load(context)
    val views = RemoteViews(context.packageName, R.layout.rakazo_cover_widget)
    views.setTextViewText(
      R.id.rakazo_cover_bot,
      state.botName.ifBlank { copy.getString(R.string.rakazo_cover_title) },
    )
    val approval = state.approval
    views.setTextViewText(
      R.id.rakazo_cover_text,
      when {
        approval != null -> listOfNotNull(approval.title, approval.detail).joinToString("\n")
        state.needsPhone -> copy.getString(R.string.rakazo_cover_open_phone)
        state.working -> copy.getString(R.string.rakazo_cover_working)
        else -> state.reply.ifBlank { copy.getString(R.string.rakazo_cover_tap_to_speak) }
      },
    )
    val mood = when {
      approval != null || state.needsPhone -> CoverMood.ASKING
      state.working -> CoverMood.THINKING
      else -> CoverMood.IDLE
    }
    val density = context.resources.displayMetrics.density
    views.setImageViewBitmap(
      R.id.rakazo_cover_face,
      coverFaceBitmap(mood, (FACE_WIDTH_DP * density).toInt(), (FACE_HEIGHT_DP * density).toInt()),
    )
    views.setOnClickPendingIntent(R.id.rakazo_cover_face, launch(context, ACTION_OPEN))
    views.setViewVisibility(R.id.rakazo_cover_approval, if (approval != null) View.VISIBLE else View.GONE)
    views.setViewVisibility(R.id.rakazo_cover_mic, if (approval != null) View.GONE else View.VISIBLE)
    views.setOnClickPendingIntent(R.id.rakazo_cover_text, launch(context, ACTION_OPEN))
    views.setOnClickPendingIntent(R.id.rakazo_cover_bot, launch(context, ACTION_OPEN))
    views.setOnClickPendingIntent(R.id.rakazo_cover_mic, launch(context, ACTION_LISTEN))
    if (approval != null) {
      views.setOnClickPendingIntent(R.id.rakazo_cover_allow, launch(context, ACTION_ALLOW, approval))
      views.setOnClickPendingIntent(R.id.rakazo_cover_deny, launch(context, ACTION_DENY, approval))
    }
    AppWidgetManager.getInstance(context).updateAppWidget(ids, views)
  }

  /**
   * A push says a bot's chat changed. When it is the cover screen's bot, or the cover has none
   * yet, re-read that chat once so the widget shows the reply or the approval waiting for it.
   */
  fun refreshAfterPush(context: Context, push: JSONObject) {
    val botId = push.optString("botId")
    if (botId.isBlank() || !push.isNull("groupId") || ids(context).isEmpty()) return
    val state = CoverState.load(context)
    if (state.botId.isNotEmpty() && state.botId != botId) return
    val name = push.optJSONObject("sender")?.optString("name")?.takeIf(String::isNotBlank)
      ?: push.optString("notificationTitle")
    val app = context.applicationContext
    executor.execute {
      runCatching {
        val session = CoverSession.load(app) ?: return@runCatching
        val api = CoverApi(session)
        val thread = api.thread(botId, api.userId())
        val current = CoverState.load(app)
        // The person may have picked another bot on the cover screen meanwhile.
        if (current.botId.isNotEmpty() && current.botId != botId) return@runCatching
        current.copy(botId = botId, botName = current.botName.ifBlank { name })
          .withThread(thread)
          .save(app)
        render(app)
      }.onFailure { Log.w("RakazoCover", "Could not refresh the cover widget", it) }
    }
  }

  private fun launch(context: Context, action: String, approval: CoverApproval? = null): PendingIntent {
    val intent = Intent(context, CoverAssistantActivity::class.java)
      .setAction(action)
      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    approval?.let {
      intent.putExtra(EXTRA_RUN_ID, it.runId).putExtra(EXTRA_MESSAGE_ID, it.messageId)
    }
    return PendingIntent.getActivity(
      context,
      action.hashCode(),
      intent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      coverDisplayOptions(context),
    )
  }

  /** Opens on the Flex Window when the phone has one; elsewhere the activity opens as usual. */
  private fun coverDisplayOptions(context: Context): Bundle? {
    if (Build.VERSION.SDK_INT < 26) return null
    val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(COVER_DISPLAY_ID)
    return display?.let { ActivityOptions.makeBasic().setLaunchDisplayId(it.displayId).toBundle() }
  }
}
