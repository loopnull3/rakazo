package com.rakazo.notifications.cover

import com.rakazo.notifications.markdownToPreview
import org.json.JSONArray
import org.json.JSONObject

/** An approval card the cover screen can answer with Allow or Deny. */
internal data class CoverApproval(
  val runId: String,
  val messageId: String,
  val title: String,
  val detail: String?,
)

/** A question card that takes a typed answer, which the next spoken message answers. */
internal data class CoverQuestion(val runId: String, val messageId: String, val text: String)

/** What the cover screen shows of one bot's chat. */
internal data class CoverThread(
  val cursor: Int,
  /** The bot's latest reply, one paragraph per line. */
  val reply: String?,
  val working: Boolean,
  val approval: CoverApproval?,
  val question: CoverQuestion?,
  /** A card waits for this person that only the full app can show, such as a payment. */
  val needsPhone: Boolean,
)

/** Ask fields whose review needs the full card in the app. */
private val PHONE_ONLY_FIELDS = listOf(
  "receipt", "instructionUpdate", "settingsUpdate", "credential", "oneTimeCode", "loginFields",
)
private val APPROVAL_ANSWERS = setOf("allow", "deny", "always")
private val WORKING = setOf("queued", "leased", "running")
private val PHONE_ONLY_CARDS = setOf("mcp_approval", "tool_question")

/**
 * Reads `threads/get` the way the Apple Watch does: only the cards of this person's own waiting
 * run are answerable here, and only when everything they ask fits on the cover screen.
 */
internal fun parseCoverThread(root: JSONObject, userId: String): CoverThread {
  val runs = root.optJSONArray("activeRuns").objects()
  val waiting = runs
    .filter { it.optString("userId") == userId && it.optString("status") == "waiting_input" }
    .map { it.optString("id") }
    .toSet()
  var reply: String? = null
  var approval: CoverApproval? = null
  var question: CoverQuestion? = null
  var needsPhone = false
  for (message in root.optJSONArray("messages").objects()) {
    if (message.optString("role") != "bot") continue
    val blocks = message.optJSONArray("blocks").objects()
    val text = blocks.filter { it.optString("kind") == "text" }.map { it.optString("text") }
    if (text.any(String::isNotBlank)) reply = readable(text.joinToString("\n\n"))
    val runId = message.optString("runId")
    if (runId !in waiting) continue
    for (block in blocks) {
      val kind = block.optString("kind")
      val pending = block.optString("status").let { it.isEmpty() || it == "pending" }
      if (kind in PHONE_ONLY_CARDS && pending) needsPhone = true
      if (kind != "ask" || block.optString("status") == "answered") continue
      val messageId = message.optString("id")
      val title = markdownToPreview(block.optString("text"))
      val actions = block.optJSONArray("actions").objects().map { it.optString("id") }
      val input = block.optString("input")
      when {
        PHONE_ONLY_FIELDS.any(block::has) || input == "secret" -> needsPhone = true
        !block.isNull("approvalEffectId") && "allow" in actions && "deny" in actions &&
          APPROVAL_ANSWERS.containsAll(actions) ->
          approval = CoverApproval(
            runId,
            messageId,
            title,
            block.optString("detail").takeIf(String::isNotBlank),
          )
        actions.isEmpty() && title.isNotBlank() -> question = CoverQuestion(runId, messageId, title)
        else -> needsPhone = true
      }
    }
  }
  return CoverThread(
    cursor = root.optInt("cursor", -1),
    reply = reply,
    working = runs.any { it.optString("status") in WORKING },
    approval = approval,
    question = question,
    needsPhone = needsPhone && approval == null && question == null,
  )
}

/**
 * Markdown to plain paragraphs, which a small screen reads better than one long line. Code
 * blocks can hold blank lines, so a reply with one stays a single paragraph.
 */
internal fun readable(markdown: String): String {
  val text = markdown.replace("\r\n", "\n")
  if (text.contains("```") || text.contains("~~~")) return markdownToPreview(text)
  return text.split(Regex("\\n\\s*\\n"))
    .map(::markdownToPreview)
    .filter(String::isNotBlank)
    .joinToString("\n\n")
}

internal fun JSONArray?.objects(): List<JSONObject> =
  if (this == null) emptyList() else (0 until length()).mapNotNull(::optJSONObject)
