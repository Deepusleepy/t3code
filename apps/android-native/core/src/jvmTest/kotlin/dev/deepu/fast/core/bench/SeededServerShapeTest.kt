package dev.deepu.fast.core.bench

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.OptInStream
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.engine.OptInSet
import dev.deepu.fast.core.engine.SubscribeWire
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.testing.PresentFixtures
import dev.deepu.fast.core.testing.chunkValues
import dev.deepu.fast.core.wire.ShellStreamCodec
import dev.deepu.fast.core.wire.ThreadStreamCodec
import java.net.URLDecoder
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Everything the seeded benchmark server can send, in both the forms the old runtime asks for and
 * the forms the new client ships, decodes through the strict codecs. A benchmark that the new
 * client could not read would measure nothing.
 */
class SeededServerShapeTest {
  private enum class Side(val shell: (Seq) -> String, val thread: (ThreadId, Seq) -> String, val history: (ThreadId, String) -> String) {
    Old(
      shell = { after -> oldShell(after) },
      thread = { thread, after -> oldThread(thread, after) },
      history = { thread, cursor -> "/api/orchestration/threads/${thread.value}/history?cursor=$cursor&view=activity" },
    ),
    New(
      shell = { after -> SubscribeWire.shell(after, OptInSet.shipped(OptInStream.Shell)) },
      thread = { thread, after -> SubscribeWire.thread(thread, after, OptInSet.shipped(OptInStream.Thread)) },
      history = { thread, cursor -> SubscribeWire.historyPath(thread, cursor, OptInSet.shipped(OptInStream.Thread)) },
    ),
  }

  private var decoded = 0

  @Test
  fun bothStrictCodecsDecodeEverySnapshotDeltaAndHistoryPageOfEveryScenario() {
    SeededT3Server().use { server ->
      checkAll(server, since = null, label = "seeded")
      val mutations =
        listOf<Pair<String, () -> Unit>>(
          "S2 shell deltas" to { server.mutateShell(10, "ColdDelta") },
          "S3 restart" to { server.simulateServerRestart(); server.mutateShell(2, "PostRestart") },
          "S6 replay" to { server.mutateThread("t-stale-small", turns = 3, toolsPerTurn = 2, sentinel = "REPLAY_OK") },
          "S7 burst" to { server.mutateThread("t-stale-large", turns = 25, toolsPerTurn = 5, sentinel = "SNAP_FALLBACK_OK") },
          "S9 background" to { server.mutateThread("t-short-tools", turns = 1, toolsPerTurn = 1, sentinel = "BG_RESUME_OK") },
          "S10 approval" to { server.mutateThread("t-approval", turns = 1, toolsPerTurn = 2, sentinel = "TOP_UNREAD_OK", addApproval = true) },
          "visit" to { server.recordVisit(visit("t-untouched", "2026-12-16T00:00:00.000Z")) },
        )
      for ((label, mutate) in mutations) {
        val before = server.appSequence
        mutate()
        checkAll(server, since = before, label = label)
      }
      checkStream(server)
    }
    assertTrue(decoded > 200, "only $decoded payloads were decoded")
  }

  private fun checkAll(server: SeededT3Server, since: Long?, label: String) {
    for (side in Side.entries) {
      shell(server, side, Seq.None, "$label shell fresh $side")
      if (since != null) shell(server, side, Seq(since), "$label shell resume $side")
      for (id in server.threadData.keys.toList()) {
        val thread = ThreadId(id)
        val snapshot = thread(server, side, thread, Seq.None, "$label $id fresh $side")
        history(server, side, thread, snapshot, "$label $id history $side")
        if (since != null) thread(server, side, thread, Seq(since), "$label $id resume $side")
      }
    }
  }

  private fun shell(server: SeededT3Server, side: Side, after: Seq, label: String) {
    val codec = ShellStreamCodec()
    for (chunk in server.handleSubscribeShell(request(side.shell(after)))) decode(label) { codec.chunkValues(frame(chunk)) }
  }

  private fun thread(server: SeededT3Server, side: Side, thread: ThreadId, after: Seq, label: String): JsonObject? {
    val values = server.handleSubscribeThread(request(side.thread(thread, after)))
    decode(label) { ThreadStreamCodec(thread).chunkValues(frame(values)) }
    return values.firstOrNull { (it as JsonObject).string("kind") == "snapshot" } as JsonObject?
  }

  private fun history(server: SeededT3Server, side: Side, thread: ThreadId, snapshot: JsonObject?, label: String) {
    var cursor = snapshot?.string("historyCursor")
    var pages = 0
    while (cursor != null && pages < 50) {
      val path = side.history(thread, cursor)
      val page = server.buildHistoryPage(thread.value, query(path)) ?: throw AssertionError("$label: no page for $path")
      decode("$label page $pages") { ThreadStreamCodec(thread).decodeHistoryPage(page.toString()) }
      cursor = page.string("nextCursor")
      pages++
    }
  }

  private fun checkStream(server: SeededT3Server) {
    for (deltas in listOf(true, false)) {
      val thread = ThreadId("t-short-tools")
      val pushed = ArrayList<List<JsonElement>>()
      val before = server.appSequence
      server.observe(thread.value, deltas) { pushed += it }.use {
        val reply = server.StreamedReply(thread.value, PresentFixtures.richReply)
        reply.start()
        reply.emitAll()
      }
      val codec = ThreadStreamCodec(thread)
      val snapshot = server.handleSubscribeThread(request(Side.New.thread(thread, Seq.None)))
      decode("stream snapshot deltas=$deltas") { codec.chunkValues(frame(snapshot)) }
      for ((index, values) in pushed.withIndex()) decode("stream push $index deltas=$deltas") { codec.chunkValues(frame(values)) }
      assertTrue(pushed.size > PresentFixtures.richReply.length / 11, "the reply went out in ${pushed.size} pushes")
      thread(server, Side.New, thread, Seq(before), "stream resume deltas=$deltas")
      thread(server, Side.Old, thread, Seq(before), "stream resume old deltas=$deltas")
    }
  }

  private fun decode(label: String, block: () -> Unit) {
    try {
      block()
      decoded++
    } catch (failure: Exception) {
      throw AssertionError("$label: ${failure::class.simpleName}: ${failure.message}", failure)
    }
  }

  private fun frame(values: List<JsonElement>): String =
    JsonObject(mapOf("_tag" to JsonPrimitive("Chunk"), "requestId" to JsonPrimitive("1"), "values" to JsonArray(values))).toString()

  private fun request(payload: String): JsonObject = WireJson.parseToJsonElement(payload) as JsonObject

  private fun query(path: String): Map<String, String> =
    path.substringAfter('?').split('&').associate { part ->
      URLDecoder.decode(part.substringBefore('='), "UTF-8") to URLDecoder.decode(part.substringAfter('='), "UTF-8")
    }

  private fun visit(thread: String, at: String): JsonObject =
    request("""{"type":"thread.visit","commandId":"c-visit","threadId":"$thread","visitedAt":"$at","opened":true}""")

  private companion object {
    fun oldShell(after: Seq): String =
      if (after.isKnown) """{"requestCompletionMarker":true,"acceptShellDeltas":true,"afterSequence":${after.value}}"""
      else """{"requestCompletionMarker":true,"acceptShellDeltas":true}"""

    fun oldThread(thread: ThreadId, after: Seq): String =
      """{"threadId":"${thread.value}","requestCompletionMarker":true,"acceptBoundedSnapshot":true,"acceptPrunedOffWindowMessages":true,"acceptTextDeltas":true""" +
        (if (after.isKnown) ""","afterSequence":${after.value}}""" else "}")
  }
}
