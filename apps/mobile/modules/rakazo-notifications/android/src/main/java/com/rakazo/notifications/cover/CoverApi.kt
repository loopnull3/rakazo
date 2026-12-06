package com.rakazo.notifications.cover

import android.content.Context
import com.rakazo.notifications.ApiException
import com.rakazo.notifications.NotificationStorage
import com.rakazo.notifications.isAllowedNotificationEndpoint
import com.rakazo.notifications.openServer
import com.rakazo.notifications.readBody
import com.rakazo.notifications.rpc
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.util.UUID

/** Something only the full app can fix: signing in, or agreeing to AI use. */
internal class CoverBlocked(val reason: Reason) : IOException() {
  enum class Reason { SIGN_IN, CONSENT }
}

internal data class CoverBot(val id: String, val name: String)

/** The app's own session, which it hands to the native side whenever it signs in or switches. */
internal data class CoverSession(
  val endpoint: String,
  val token: String,
  val spaceId: String,
  val headers: String,
) {
  companion object {
    fun load(context: Context): CoverSession? {
      val storage = NotificationStorage(context)
      val session = CoverSession(storage.endpoint, storage.token, storage.spaceId, storage.headers)
      return session.takeIf {
        it.token.isNotBlank() && it.endpoint.isNotBlank() && isAllowedNotificationEndpoint(it.endpoint)
      }
    }
  }
}

/** The calls the cover screen makes, all to the same server and session as the app. */
internal class CoverApi(private val session: CoverSession) {
  @Volatile private var stream: HttpURLConnection? = null

  fun userId(): String {
    val connection = open("/api/auth/get-session", timeoutMs = 8_000)
    return try {
      val status = connection.responseCode
      if (status == 401 || status == 403) throw CoverBlocked(CoverBlocked.Reason.SIGN_IN)
      if (status !in 200..299) throw ApiException(status)
      val body = connection.inputStream.use { readBody(it, 1024 * 1024) }
      // An expired bearer can answer 200 with no user; that is a sign-in prompt, not a retry.
      runCatching { JSONObject(body).optJSONObject("user")?.optString("id") }.getOrNull()
        ?.takeIf(String::isNotBlank)
        ?: throw CoverBlocked(CoverBlocked.Reason.SIGN_IN)
    } finally {
      connection.disconnect()
    }
  }

  /** The current Space's bots, most recently active first. */
  fun bots(): List<CoverBot> {
    val current = call("spaces/list", JSONObject()).optJSONObject("current") ?: return emptyList()
    return current.optJSONArray("bots").objects()
      .filter { it.isNull("archivedAt") && it.optString("id").isNotBlank() }
      .sortedByDescending { it.optString("updatedAt") }
      .map { CoverBot(it.optString("id"), it.optString("name")) }
  }

  fun thread(botId: String, userId: String): CoverThread =
    parseCoverThread(call("threads/get", target(botId)), userId)

  /** Sends what was said, as a new message or as the answer to the question waiting for one. */
  fun send(botId: String, text: String, question: CoverQuestion?, nonce: String) {
    // The app asks before AI first sees this person's data; the cover screen cannot ask.
    val consent = call("aiConsent/status", target(botId).put("uses", JSONArray(listOf("model", "memory"))))
    val refused = consent.optJSONArray("recipients").objects().any {
      !it.optBoolean("allowed") && it.optString("use") in setOf("model", "memory")
    }
    if (refused) throw CoverBlocked(CoverBlocked.Reason.CONSENT)
    if (question == null) {
      call("threads/send", target(botId).put("text", text).put("clientNonce", nonce))
    } else {
      answer(botId, question.runId, question.messageId, text, nonce)
    }
  }

  fun answer(botId: String, runId: String, messageId: String, answer: String, nonce: String) {
    call(
      "threads/answer",
      target(botId)
        .put("runId", runId)
        .put("messageId", messageId)
        .put("answer", answer)
        .put("clientNonce", nonce),
    )
  }

  /**
   * Follows the chat's events after [cursor] until one matches, the stream ends or [timeoutMs]
   * passes. Answers the last event seen, so a caller can reconnect from it.
   */
  fun follow(botId: String, cursor: Int, timeoutMs: Int, onEvent: (CoverEvent) -> Boolean): Int {
    val connection = open("/rpc/threads/subscribe", timeoutMs)
    stream = connection
    var last = cursor
    try {
      connection.setRequestProperty("Accept", "text/event-stream")
      connection.doOutput = true
      connection.outputStream.use {
        val input = target(botId).put("cursor", cursor)
        it.write(JSONObject().put("json", input).toString().toByteArray(Charsets.UTF_8))
      }
      val status = connection.responseCode
      if (status == 401) throw CoverBlocked(CoverBlocked.Reason.SIGN_IN)
      if (status !in 200..299) throw ApiException(status)
      val deadline = System.currentTimeMillis() + timeoutMs
      connection.inputStream.buffered().use { input ->
        forEachSseData(input, { System.currentTimeMillis() < deadline }) { data ->
          val event = parseCoverEvent(data) ?: return@forEachSseData true
          last = maxOf(last, event.seq)
          !onEvent(event)
        }
      }
    } catch (_: SocketTimeoutException) {
      // A quiet stream ends the wait the same way the deadline does.
    } finally {
      stream = null
      connection.disconnect()
    }
    return last
  }

  /** Ends a [follow] from another thread. */
  fun close() {
    stream?.disconnect()
  }

  private fun call(procedure: String, input: JSONObject): JSONObject =
    try {
      rpc(session.endpoint, session.token, session.spaceId, session.headers, procedure, input)
    } catch (error: ApiException) {
      if (error.status == 401) throw CoverBlocked(CoverBlocked.Reason.SIGN_IN)
      if (error.status == 403 && procedure == "threads/send") throw CoverBlocked(CoverBlocked.Reason.CONSENT)
      throw error
    }

  private fun open(path: String, timeoutMs: Int): HttpURLConnection =
    openServer(session.endpoint, session.token, session.spaceId, session.headers, path, timeoutMs)
      .also { if (path.startsWith("/rpc/")) it.requestMethod = "POST" }

  private fun target(botId: String) = JSONObject().put("botId", botId)

  companion object {
    fun nonce(): String = UUID.randomUUID().toString()
  }
}

internal data class CoverEvent(
  val type: String,
  val runId: String?,
  val seq: Int,
  val payload: JSONObject = JSONObject(),
)

internal fun parseCoverEvent(data: String): CoverEvent? {
  val event = runCatching { JSONObject(data).optJSONObject("json") }.getOrNull() ?: return null
  val type = event.optString("type").takeIf(String::isNotBlank) ?: return null
  return CoverEvent(
    type,
    event.optString("runId").takeIf(String::isNotBlank),
    event.optInt("seq", -1),
    event.optJSONObject("payload") ?: JSONObject(),
  )
}

/** The reply a run is writing, as far as it has streamed. */
/** Events after which a copy of the chat is out of date. */
internal val COVER_CHANGES = setOf(
  "thread.message.created", "thread.message.updated", "thread.cleared", "thread.ask",
  "run.waiting_input", "run.completed", "run.failed", "run.cancelled",
  "computer.takeover.requested",
)

internal data class CoverDraft(val runId: String, val text: String)

/**
 * Adds one event to the reply being written, the way the app's chat builds its live message:
 * streamed text arrives as a first `text` and then `delta`s, and `reset` drops what will not be
 * in the reply. Tool and status lines are not the reply.
 */
internal fun CoverDraft?.next(event: CoverEvent): CoverDraft? {
  if (event.type == "run.started") return null
  // A message of the run now holds what it wrote so far; what streams next is new.
  if (event.type == "thread.message.created" && event.runId == this?.runId) return null
  val runId = event.runId
  if (event.type != "thread.progress" || runId == null) return this
  val payload = event.payload
  val draft = if (payload.optBoolean("reset")) null else this
  if (!payload.optBoolean("streaming") || payload.optBoolean("activity")) return draft
  return when {
    payload.has("text") -> CoverDraft(runId, payload.optString("text"))
    // Text streams from a first `text`; a cover opened partway waits for the next one.
    draft != null && draft.runId == runId -> CoverDraft(runId, draft.text + payload.optString("delta"))
    else -> draft
  }
}

/** Hands each event's `data` to [handle] until it answers false. A frame over 1 MiB is skipped. */
internal fun forEachSseData(input: InputStream, keepGoing: () -> Boolean, handle: (String) -> Boolean) {
  val frame = ByteArrayOutputStream()
  var skipping = false
  var previousLf = false
  while (keepGoing()) {
    val byte = input.read()
    if (byte == -1) return
    if (byte == '\r'.code) continue
    if (byte == '\n'.code && previousLf) {
      previousLf = false
      val text = frame.toString(Charsets.UTF_8.name())
      frame.reset()
      if (skipping) {
        skipping = false
        continue
      }
      val data = text.split('\n')
        .filter { it.startsWith("data:") }
        .joinToString("\n") { it.removePrefix("data:").trim() }
      if (data.isNotEmpty() && !handle(data)) return
      continue
    }
    previousLf = byte == '\n'.code
    if (skipping) continue
    frame.write(byte)
    if (frame.size() > 1024 * 1024) {
      frame.reset()
      skipping = true
    }
  }
}
