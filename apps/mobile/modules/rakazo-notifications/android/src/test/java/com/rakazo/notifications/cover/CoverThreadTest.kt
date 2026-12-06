package com.rakazo.notifications.cover

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class CoverThreadTest {
  private val me = "user-1"

  private fun thread(runUser: String, status: String, vararg blocks: JSONObject) = JSONObject()
    .put("cursor", 7)
    .put("activeRuns", JSONArray().put(JSONObject().put("id", "run-1").put("userId", runUser).put("status", status)))
    .put(
      "messages",
      JSONArray()
        .put(JSONObject().put("id", "m-0").put("role", "bot").put("runId", "run-0")
          .put("blocks", JSONArray().put(JSONObject().put("kind", "text").put("text", "Earlier **reply**"))))
        .put(JSONObject().put("id", "m-1").put("role", "bot").put("runId", "run-1")
          .put("blocks", JSONArray(blocks.toList()))),
    )

  private fun approval(vararg actions: String) = JSONObject()
    .put("kind", "ask")
    .put("text", "Send the **invoice**?")
    .put("detail", "To billing@example.com")
    .put("approvalEffectId", "effect-1")
    .put("actions", JSONArray(actions.map { JSONObject().put("id", it).put("label", it) }))

  @Test
  fun `answers an allow or deny card on this person's waiting run`() {
    val parsed = parseCoverThread(thread(me, "waiting_input", approval("allow", "deny", "always")), me)
    assertEquals(CoverApproval("run-1", "m-1", "Send the invoice?", "To billing@example.com"), parsed.approval)
    assertFalse(parsed.needsPhone)
    assertEquals(7, parsed.cursor)
    assertEquals("Earlier reply", parsed.reply)
  }

  @Test
  fun `leaves another person's approval alone`() {
    val parsed = parseCoverThread(thread("user-2", "waiting_input", approval("allow", "deny")), me)
    assertNull(parsed.approval)
    assertFalse(parsed.needsPhone)
  }

  @Test
  fun `sends cards the cover cannot show to the phone`() {
    val payment = approval("allow", "deny").put("receipt", JSONObject().put("total", "10"))
    assertTrue(parseCoverThread(thread(me, "waiting_input", payment), me).needsPhone)
    val choices = approval("allow", "deny", "edit")
    val parsed = parseCoverThread(thread(me, "waiting_input", choices), me)
    assertNull(parsed.approval)
    assertTrue(parsed.needsPhone)
  }

  @Test
  fun `takes a question without choices as the next spoken message`() {
    val ask = JSONObject().put("kind", "ask").put("text", "Which city?")
    val parsed = parseCoverThread(thread(me, "waiting_input", ask), me)
    assertEquals(CoverQuestion("run-1", "m-1", "Which city?"), parsed.question)
  }

  @Test
  fun `shows a running bot as working with its newest reply`() {
    val text = JSONObject().put("kind", "text").put("text", "First line\n\n- second")
    val parsed = parseCoverThread(thread(me, "running", text), me)
    assertTrue(parsed.working)
    assertEquals("First line\n\nsecond", parsed.reply)
  }

  @Test
  fun `reads each event's data, across CRLF frames and split lines`() {
    val stream = ": ping\r\n\r\ndata: {\"json\":{\"type\":\"run.completed\",\r\ndata: \"seq\":3}}\r\n\r\ndata: last\n\n"
    val seen = mutableListOf<String>()
    forEachSseData(ByteArrayInputStream(stream.toByteArray()), { true }) { seen += it; true }
    assertEquals(listOf("{\"json\":{\"type\":\"run.completed\",\n\"seq\":3}}", "last"), seen)
    val event = parseCoverEvent(seen.first())!!
    assertEquals(listOf("run.completed", null, 3), listOf(event.type, event.runId, event.seq))
  }

  @Test
  fun `skips an oversized event and stops when asked`() {
    val huge = "data: " + "x".repeat(1024 * 1024 + 1) + "\n\n"
    val stream = huge + "data: one\n\ndata: two\n\n"
    val seen = mutableListOf<String>()
    forEachSseData(ByteArrayInputStream(stream.toByteArray()), { true }) { seen += it; false }
    assertEquals(listOf("one"), seen)
  }

  private fun progress(runId: String, payload: String) =
    parseCoverEvent("""{"json":{"type":"thread.progress","runId":"$runId","seq":1,"payload":$payload}}""")!!

  @Test
  fun `builds the reply a bot is writing from its streamed text`() {
    val draft = listOf(
      progress("run-1", """{"text":"Hel","streaming":true}"""),
      progress("run-1", """{"delta":"lo","streaming":true}"""),
      progress("run-1", """{"text":"Searching the web","activity":true}"""),
      progress("run-1", """{"delta":" there","streaming":true}"""),
    ).fold(null as CoverDraft?) { draft, event -> draft.next(event) }
    assertEquals(CoverDraft("run-1", "Hello there"), draft)
  }

  @Test
  fun `starts the draft over after a reset, a new run or a new message`() {
    val written = CoverDraft("run-1", "Draft")
    assertNull(written.next(progress("run-1", """{"reset":true}""")))
    assertEquals(CoverDraft("run-2", "New"), written.next(progress("run-2", """{"text":"New","streaming":true}""")))
    assertNull(written.next(parseCoverEvent("""{"json":{"type":"run.started","runId":"run-3"}}""")!!))
    assertNull(written.next(parseCoverEvent("""{"json":{"type":"thread.message.created","runId":"run-1"}}""")!!))
    assertEquals(written, written.next(parseCoverEvent("""{"json":{"type":"thread.message.updated","runId":"run-1"}}""")!!))
  }

  @Test
  fun `waits for the start of streamed text when opened partway`() {
    assertNull(null.next(progress("run-1", """{"delta":"lo there","streaming":true}""")))
  }

  private fun landed(text: String) = parseCoverEvent(
    JSONObject().put("json", JSONObject().put("type", "thread.message.created").put("runId", "run-1")
      .put("payload", JSONObject().put("role", "bot")
        .put("blocks", JSONArray().put(JSONObject().put("kind", "text").put("text", text))))).toString(),
  )!!

  @Test
  fun `reads each finished sentence once, then the rest when the reply lands`() {
    val reading = ReadAloud()
    var draft: CoverDraft? = null
    val heard = listOf(
      progress("run-1", """{"text":"Hello **there**. It is","streaming":true}"""),
      progress("run-1", """{"delta":" 3.5 degrees","streaming":true}"""),
      progress("run-1", """{"delta":" today.\n\n1. Take","streaming":true}"""),
      landed("Hello **there**. It is 3.5 degrees today.\n\n1. Take a coat."),
    ).map { event ->
      draft = draft.next(event)
      reading.next(event, draft)
    }
    assertEquals(listOf("Hello there.", "", "It is 3.5 degrees today.", "Take a coat."), heard.map(String::trim))
  }
}
