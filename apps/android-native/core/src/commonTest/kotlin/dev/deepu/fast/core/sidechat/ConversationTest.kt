package dev.deepu.fast.core.sidechat

import dev.deepu.fast.core.*
import dev.deepu.fast.core.domain.Lineage
import dev.deepu.fast.core.domain.LineageKind
import dev.deepu.fast.core.domain.ShellStreamValue
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.Visibility
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.testing.shellValues
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class ConversationTest {
  private val parent = ThreadRef(EnvironmentId("my host"), ThreadId("thread"))
  private val target = ThreadId("child")
  private val run = RunId("run")
  private val card = """{"type":"secret_request","threadId":"thread","id":"item","secretStatus":"pending","label":"Key","reason":"Connect","delivery":"file","extra":{}}"""

  @Test fun singleValueUsesOnlyTheSecretEndpointAndWipesBothBuffers() = runTest {
    val request = decodeSecretRequest(card, Visibility.Local)
    assertTrue(request.file)
    val input = " a\n\"🔑 ".toCharArray()
    lateinit var wire: CharArray
    request.submit(listOf(input)) { method, payload ->
      wire = payload
      assertEquals("secrets.answerRequest", method)
      assertJson("""{"threadId":"thread","turnItemId":"item","answer":{"type":"save","secret":"a\n\"🔑"}}""", payload.concatToString())
    }
    assertTrue(input.cleared() && wire.cleared())
    request.decline { method, payload ->
      assertEquals("secrets.answerRequest", method)
      assertJson("""{"threadId":"thread","turnItemId":"item","answer":{"type":"decline"}}""", payload.concatToString())
    }
  }

  @Test fun multiValueOmitsBlankOptionalFieldsAndWipesOnFailure() = runTest {
    val fields = """[{"name":"user","label":"Email","secret":false},{"name":"token","label":"Token"},{"name":"otp","label":"OTP","optional":true}]"""
    val request = decodeSecretRequest(card.dropLast(1) + ""","fields":$fields}""", Visibility.Local)
    assertFalse(request.inputs.first().secret)
    val input = listOf(" user ", "key", "  ").map { it.toCharArray() }
    lateinit var wire: CharArray
    assertFailsWith<IllegalStateException> {
      request.submit(input) { _, payload ->
        wire = payload
        assertJson("""{"threadId":"thread","turnItemId":"item","answer":{"type":"save","values":{"user":"user","token":"key"}}}""", payload.concatToString())
        error("Disconnected")
      }
    }
    assertTrue(input.all { it.cleared() } && wire.cleared())
    val missing = listOf("user", " ", "").map { it.toCharArray() }
    assertFailsWith<IllegalArgumentException> { request.submit(missing) { _, _ -> fail() } }
    assertTrue(missing.all { it.cleared() })
  }

  @Test fun onlyLocalPendingRequestsCanBeAnswered() = runTest {
    val nonLocal = listOf(Visibility.Inherited, Visibility.Synthetic, Visibility.Unknown)
    val ended = listOf("saved", "declined", "cancelled").map { decodeSecretRequest(card.replace("pending", it), Visibility.Local) }
    for (request in ended + nonLocal.map { decodeSecretRequest(card, it) }) {
      assertFalse(request.canSubmit { true })
      val input = "private".toCharArray()
      assertFailsWith<IllegalArgumentException> { request.submit(listOf(input)) { _, _ -> fail() } }
      assertTrue(input.cleared())
      assertFailsWith<IllegalStateException> { request.decline { _, _ -> fail() } }
    }
    assertFails { decodeSecretRequest(card.replace("secret_request", "link_request"), Visibility.Local) }
    assertFails { decodeSecretRequest(card.replace("pending", "unknown"), Visibility.Local) }
  }

  @Test fun forkChoosesTheRequestedReplyWithoutOpeningASideChat() {
    val fork = ThreadFork("cmd", parent, target, ForkPoint.Reply(run), " Copy ")
    val call = fork.command()
    assertEquals("orchestration.dispatchCommand", call.method)
    assertJson("""{"type":"thread.fork","commandId":"cmd","createdBy":"user","creationSource":"mobile","sourceThreadId":"thread","targetThreadId":"child","sourcePoint":{"type":"run","runId":"run"},"title":"Copy"}""", call.payload)
    val state = Conversation(parent)
    assertEquals(state, state.begin(fork).complete("cmd", true))
    assertEquals("latest_stable", fork.copy(point = ForkPoint.Latest).command().sourcePoint()["type"]?.jsonPrimitive?.content)
    assertJson("""{"type":"checkpoint","checkpointId":"ck"}""", fork.copy(point = ForkPoint.Checkpoint("ck")).command().sourcePoint().toString())
    assertFails { fork.copy(sideChat = true) }
    assertFails { fork.copy(target = parent.threadId) }
  }

  @Test fun sideLaunchKeepsMainRunAloneAndReconcilesEarlyShellAndStaleAck() {
    val fork = ThreadFork("cmd", parent, target, sideChat = true)
    assertJson("""{"type":"thread.fork","commandId":"cmd","createdBy":"user","creationSource":"mobile","sourceThreadId":"thread","targetThreadId":"child","sourcePoint":{"type":"latest_stable"},"sideChat":true}""", fork.command().payload)
    val message = Json.parseToJsonElement(CommandWire.message(fork.firstMessage("Why?"), "send", "msg")).jsonObject
    assertEquals("child", message["threadId"]?.jsonPrimitive?.content)
    val initial = Conversation(parent)
    val pending = initial.begin(fork)
    assertEquals(initial, pending.complete("cmd", false))
    assertEquals(pending, pending.complete("old", true))
    val chat = SideChat(parent, target, "Why?", running = true)
    val open = pending.update(chat).complete("cmd", true)
    assertEquals(target, open.open)
    assertEquals(listOf(chat), open.chats)
    assertEquals(open, open.update(chat.copy(parent = parent.copy(environmentId = EnvironmentId("other")))))
    assertNull(open.select(null).open)
    assertEquals(initial, open.remove(target))
    assertEquals(listOf(chat), pending.complete("cmd", true).update(chat).chats)
  }

  @Test fun liveShellFiltersOrdinaryForksAndArchivedChatsByHostAndParent() {
    val shell = shellValues("shell/two-projects-same-titles").first() as ShellStreamValue.Snapshot
    val child = shell.threads["t1"]!!.copy(
      id = target, activityLive = true, lineage = Lineage(parent.threadId, parent.threadId, LineageKind.SideChat),
    )
    val empty = Conversation(parent)
    val env = parent.environmentId
    assertSame(empty, empty.update(EnvironmentId("elsewhere"), child))
    assertSame(empty, empty.update(env, child.copy(lineage = child.lineage.copy(kind = LineageKind.Listed))))
    val open = empty.update(env, child).select(target)
    assertTrue(open.chats.single().running)
    assertEquals(empty, open.update(env, child.copy(archivedAt = Timestamp(1))))
  }

  @Test fun removalBeforeForkConfirmationCannotReopenTheChild() {
    val shell = shellValues("shell/two-projects-same-titles").first() as ShellStreamValue.Snapshot
    val child = shell.threads["t1"]!!.copy(
      id = target, lineage = Lineage(parent.threadId, parent.threadId, LineageKind.SideChat),
    )
    val other = SideChat(parent, ThreadId("other"), "Keep open")
    val initial = Conversation(parent, listOf(other), other.id)
    val pending = initial.begin(ThreadFork("cmd", parent, target, sideChat = true))
    for (state in listOf(pending, pending.update(parent.environmentId, child))) {
      for (removed in listOf(child.copy(archivedAt = Timestamp(1)), child.copy(deletedAt = Timestamp(1)))) {
        val after = state.update(parent.environmentId, removed)
        assertEquals(initial, after.complete("cmd", true))
      }
    }
  }

  @Test fun boundAgentAlsoStopsTheChildWithoutPassingTheParentRun() {
    val agent = StopTarget.Agent(parent.threadId, "agent", run, appOwnedChild = target)
    val calls = agent.stop("child-cmd")
    assertEquals(2, calls.size)
    assertTrue(calls.all { it.method == CommandWire.DISPATCH })
    assertEquals(calls.last().payload, agent.copy(runId = null).stop("child-cmd").single().payload)
    assertFails { agent.copy(appOwnedChild = parent.threadId) }
    assertJson("""{"type":"subagent.stop","commandId":"child-cmd:parent","threadId":"thread","runId":"run","subagentId":"agent"}""", calls.first().payload)
    assertJson("""{"type":"thread.stop","commandId":"child-cmd","threadId":"child"}""", calls.last().payload)
  }

  @Test fun stoppingOnlyTheNamedAgentOrWorkflowNeverInterruptsTheParent() {
    val stop = StopTarget.Agent(parent.threadId, "agent", run, appOwnedChild = null).stop("cmd").single()
    assertEquals("orchestration.dispatchCommand", stop.method)
    assertJson("""{"type":"subagent.stop","commandId":"cmd","threadId":"thread","runId":"run","subagentId":"agent"}""", stop.payload)
    val workflow = StopTarget.Workflow(parent.threadId, "flow").stop()
    assertEquals("orchestration.stopWorkflow", workflow.method)
    assertJson("""{"threadId":"thread","subagentId":"flow"}""", workflow.payload)
    assertFails { StopTarget.Workflow(parent.threadId, "").stop() }
  }

  @Test fun resetUsesOriginalRunAndDeadlineEvenForImmediateRecovery() {
    val limit = RateLimit(parent.threadId, run, "2026-01-01T00:00:00.000Z")
    assertEquals(ResumeAction.AtReset, limit.action(limit.resetMs - 1))
    assertEquals(ResumeAction.Now, limit.action(limit.resetMs))
    val command = """{"type":"thread.metadata.update","threadId":"thread","commandId":"cmd","limitRecovery":{"runId":"run","resetAt":"2026-01-01T00:00:00.000Z","autoResume":true}}"""
    assertJson(command, limit.toggle("cmd").payload)
    val scheduled = limit.copy(autoResume = true)
    assertEquals(ResumeAction.Cancel, scheduled.action(limit.resetMs))
    assertJson(command.replace("true", "false"), scheduled.toggle("cmd").payload)
    assertFails { limit.copy(resetAt = "invalid") }
  }

  @Test fun citationMatchesHostEncodingAndMapsNormalizedOffsetsBackToRenderedText() {
    val source = AssistantMessage(parent, MessageId("m/a"), "🚀  first\n  line.")
    val quote = source.cite(4, 16, " Why? ")
    assertJson("""{"version":1,"environmentId":"my host","threadId":"thread","messageId":"m/a","text":"first\n  line","comment":"Why?","start":3,"end":13,"prefix":"🚀 ","suffix":"."}""", quote.payload())
    assertEquals("[Assistant quote](t3-citation://v1/my%20host/thread/m%2Fa?text=first%0A++line&start=3&end=13&prefix=%F0%9F%9A%80+&suffix=.&comment=Why%3F)", quote.markdown())
    val other = source.copy(thread = parent.copy(environmentId = EnvironmentId("elsewhere")))
    assertNull(quote.resolve(listOf(other)))
    assertEquals(CitationJump(1, 4..15), quote.resolve(listOf(other, source)))
    assertFails { source.cite(1, 4) }
    assertFails { source.cite(2, 4) }
    assertFails { source.cite(4, 16, "x".repeat(8001)) }
  }

  @Test fun jumpAvoidsMisleadingHighlightsForAmbiguousOrEditedPassages() {
    val source = AssistantMessage(parent, MessageId("msg"), "a match b match c")
    val citation = source.cite(10, 15)
    fun find(text: String) = citation.resolve(listOf(source.copy(text = text)))
    assertEquals(CitationJump(0, 12..16), find("x " + source.text))
    assertEquals(CitationJump(0, 0..4), find("match"))
    assertEquals(CitationJump(0, null), find("match match"))
    assertEquals(CitationJump(0, null), find("deleted"))
    assertEquals(CitationJump(0, null), find(source.text.repeat(2)))
  }

  private fun CharArray.cleared() = all { it == '\u0000' }
  private fun ConversationCall.sourcePoint() = Json.parseToJsonElement(payload).jsonObject.getValue("sourcePoint").jsonObject
  private fun assertJson(expected: String, actual: String) =
    assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(actual))
}
