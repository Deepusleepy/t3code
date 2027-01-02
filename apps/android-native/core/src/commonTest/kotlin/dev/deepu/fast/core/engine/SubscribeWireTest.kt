package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.OptInStream
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.net.WireJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class SubscribeWireTest {
  private fun parsed(text: String): JsonObject = WireJson.parseToJsonElement(text) as JsonObject

  private val t = JsonPrimitive(true)

  @Test
  fun aThreadResumeNamesItsCursorAndEveryFormAskedForAndAFreshAskNamesNoCursor() {
    val forms = OptInSet.None + OptIn.ThreadCompletionMarker + OptIn.TextDeltas + OptIn.ThreadCompactIds + OptIn.ShellDeltas
    assertEquals(
      JsonObject(mapOf("threadId" to JsonPrimitive("t1"), "afterSequence" to JsonPrimitive(60), "requestCompletionMarker" to t, "acceptTextDeltas" to t, "acceptCompactIds" to t)),
      parsed(SubscribeWire.thread(ThreadId("t1"), Seq(60), forms)),
    )
    assertEquals(JsonObject(mapOf("threadId" to JsonPrimitive("t1"))), parsed(SubscribeWire.thread(ThreadId("t1"), Seq.None, OptInSet.None)))
    assertEquals(JsonObject(mapOf("threadId" to JsonPrimitive("t1"), "afterSequence" to JsonPrimitive(0))), parsed(SubscribeWire.thread(ThreadId("t1"), Seq(0), OptInSet.None)))
  }

  @Test
  fun aThreadIdIsSentAsTheStringItIsWhateverItContains() {
    val odd = "a\"b\\c\né"
    assertEquals(JsonPrimitive(odd), parsed(SubscribeWire.thread(ThreadId(odd), Seq.None, OptInSet.None))["threadId"])
  }

  @Test
  fun aShellAskCarriesOnlyShellFormsAndIsAnEmptyObjectWhenItAsksForNothing() {
    assertEquals("{}", SubscribeWire.shell(Seq.None, OptInSet.None))
    val forms = OptInSet.None + OptIn.ShellCompletionMarker + OptIn.CompactShell + OptIn.TextDeltas
    assertEquals(JsonObject(mapOf("afterSequence" to JsonPrimitive(44), "requestCompletionMarker" to t, "compactShell" to t)), parsed(SubscribeWire.shell(Seq(44), forms)))
    assertEquals(JsonObject(mapOf("requestCompletionMarker" to t, "compactShell" to t)), parsed(SubscribeWire.shell(Seq.None, forms)))
  }

  @Test
  fun aSubscribeCarriesNoFlagAtItsDefault() {
    for (stream in OptInStream.entries) {
      val flags = OptIn.entries.filter { it.stream == stream }
      for (mask in 0 until (1 shl flags.size)) {
        val on = flags.filterIndexed { index, _ -> mask and (1 shl index) != 0 }
        val forms = on.fold(OptInSet.None) { set, flag -> set + flag }
        val text = if (stream == OptInStream.Thread) SubscribeWire.thread(ThreadId("t1"), Seq.None, forms) else SubscribeWire.shell(Seq.None, forms)
        val sent = parsed(text)
        val expected = on.associate { it.wireKey to t } + if (stream == OptInStream.Thread) mapOf("threadId" to JsonPrimitive("t1")) else emptyMap()
        assertEquals(JsonObject(expected), sent, "$stream $on")
        assertEquals(sent.toString(), text, "$stream $on")
      }
    }
  }

  @Test
  fun aHistoryPathEscapesTheThreadAndTheCursorAndAsksOnlyForTheFormsOfItsSubscribe() {
    assertEquals("/api/orchestration/threads/t1/history?cursor=cursor-1&view=activity", SubscribeWire.historyPath(ThreadId("t1"), "cursor-1", OptInSet.None))
    assertEquals(
      "/api/orchestration/threads/a%2Fb%20c/history?cursor=x%3D1%26y%2B%C3%A9&view=activity&compactIds=1&dedupeBodies=1&compactItemBodies=1",
      SubscribeWire.historyPath(ThreadId("a/b c"), "x=1&y+é", OptInSet.None + OptIn.ThreadCompactIds + OptIn.DedupedBodies + OptIn.CompactItemBodies + OptIn.TextDeltas),
    )
  }

  @Test
  fun resumesCarryTheLogWithTheSequenceOnly() {
    val log = "backup/a+b"
    assertEquals(JsonPrimitive(log), parsed(SubscribeWire.thread(ThreadId("t1"), Seq(0), OptInSet.None, log))["eventLogId"])
    assertEquals(JsonPrimitive(log), parsed(SubscribeWire.shell(Seq(5), OptInSet.None, log))["eventLogId"])
    assertEquals("/api/orchestration/shell?resumeFrom=5&eventLogId=backup%2Fa%2Bb", SubscribeWire.shellPath(Seq(5), log))
    assertEquals("{}", SubscribeWire.shell(Seq.None, OptInSet.None, log))
    assertEquals("/api/orchestration/shell", SubscribeWire.shellPath(Seq.None, log))
  }

  @Test
  fun shellResumeCarriesKnownProjectIdentitiesOnlyWithSequence() {
    val identities = "proj-ident-v1"
    assertEquals(
      JsonPrimitive(identities),
      parsed(SubscribeWire.shell(Seq(5), OptInSet.None, "log", knownProjectIdentities = identities))["knownProjectIdentities"],
    )
    assertEquals("{}", SubscribeWire.shell(Seq.None, OptInSet.None, "log", knownProjectIdentities = identities))
  }
}
