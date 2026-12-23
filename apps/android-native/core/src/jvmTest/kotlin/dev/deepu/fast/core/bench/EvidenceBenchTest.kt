package dev.deepu.fast.core.bench

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.engine.LinkState
import dev.deepu.fast.core.engine.ServerInfo
import dev.deepu.fast.core.engine.SessionLoss
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.StreamHandle
import dev.deepu.fast.core.engine.StreamSink
import dev.deepu.fast.core.evidence.ItemBodies
import dev.deepu.fast.core.evidence.ItemBodyReader
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.markdown.MarkdownParser
import dev.deepu.fast.core.outbox.CommandPort
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.EvidenceKind
import dev.deepu.fast.core.present.EvidenceRef
import dev.deepu.fast.core.present.ReplyPieces
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf

class EvidenceBenchTest {
  @Volatile private var sink: Any? = null
  private val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
  private val lines = ArrayList<String>()

  private fun measure(label: String, block: () -> Any?) {
    val id = Thread.currentThread().id
    repeat(WARMUP) { sink = block() }
    val samples =
      List(SAMPLES) {
        val bytes = mx.getThreadAllocatedBytes(id)
        val from = System.nanoTime()
        sink = block()
        (System.nanoTime() - from) / 1_000.0 to mx.getThreadAllocatedBytes(id) - bytes
      }
    val times = samples.map { it.first }.sorted()
    val alloc = samples.map { it.second }.sorted()[SAMPLES / 2] / 1024.0
    lines += "%-52s p50 %8.1f µs  p90 %8.1f µs  alloc p50 %8.1f KB  n=%d".format(label, times[SAMPLES / 2], times[SAMPLES * 9 / 10], alloc, SAMPLES)
  }

  @Test
  fun openingEvidenceAndPlanningLongReplies() {
    val output = buildString { while (length < HOST_LIMIT) append("src/main/File").append(length).append(".kt:12: warning: unused value\n") }
    val patch = buildString { while (length < HOST_LIMIT) append("@@ -1,3 +1,3 @@\n context line here\n-old value ").append(length).append("\n+new value\n") }
    val command = """{"id":"c","type":"command_execution","status":"completed","input":"make","output":${JsonWriter.quote(output)}}"""
    val change = """{"id":"f","type":"file_change","status":"completed","fileName":"a.kt","diffStr":${JsonWriter.quote(patch)}}"""
    assertEquals(output.trimEnd('\n'), assertNotNull(ItemBodyReader.read(command)).body.copyText())
    assertTrue(assertNotNull(ItemBodyReader.read(change)).body.chars >= HOST_LIMIT)
    measure("256 KB command output, wire to lines") { ItemBodyReader.read(command) }
    measure("256 KB patch, wire to toned lines") { ItemBodyReader.read(change) }

    val plain = TextChunks.of("a line of plain output\n".repeat(45_000))
    val code = "```kotlin\n" + List(4_000) { "val name$it = \"text $it\"" }.joinToString("\n") + "\n```"
    val blocks = MarkdownParser.parse(code)
    val short = TextChunks.of("Done. ".repeat(100))
    val shortBlocks = MarkdownParser.parse(short.toString())
    measure("plan a 1 MB unparsed reply") { ReplyPieces.of(plain, null) }
    measure("plan a 4,000-line code reply") { ReplyPieces.of(TextChunks.of(code), blocks) }
    measure("plan a 600-char reply") { ReplyPieces.of(short, shortBlocks) }

    largest("1 MB unparsed reply", AssistantMessageRow("a", null, MessageId("a"), plain, null, false))
    largest("4,000-line code reply", AssistantMessageRow("b", null, MessageId("b"), TextChunks.of(code), blocks, false))
    File("build/bench").mkdirs()
    File("build/bench/evidence.txt").writeText(lines.joinToString("\n", postfix = "\n"))
  }

  @Test
  fun updatingLiveOutput() {
    for (held in listOf(HOST_TAIL, HOST_LIMIT)) for (open in listOf(1, 5)) {
      val session = Streams()
      val scope = CoroutineScope(Job())
      val bodies = ItemBodies(HostPort(MutableStateFlow(session), MutableStateFlow(LinkState.Online), {}, 0), scope, Dispatchers.Unconfined, flowOf(true))
      val handles = List(open) { bodies.open(ThreadId("t"), ItemId("c$it"), EvidenceRef(EvidenceKind.Command, 0, fetches = true, running = true)) }
      val full = buildString { while (length < held) append("compiling module ").append(length).append(" of the project\n") }
      session.sinks.forEach { it.frame("replace", full) }
      var line = 0
      measure("live update, ${held / 1024} KB held, $open open") {
        line++
        session.sinks.forEach { it.frame("append", "compiled file $line\n") }
      }
      handles.forEach { assertTrue("compiled file $line" in assertNotNull(it.model.value.body).copyText()) }
      scope.cancel()
    }
    File("build/bench").mkdirs()
    File("build/bench/evidence-live.txt").writeText(lines.joinToString("\n", postfix = "\n"))
  }

  private fun StreamSink.frame(kind: String, text: String) {
    val values = """[{"kind":"$kind","text":${JsonWriter.quote(text)},"truncated":false,"running":true}]"""
    chunk(values, 0, values.length)
  }

  private class Streams : SessionPort {
    val sinks = ArrayList<StreamSink>()
    override val info: Deferred<ServerInfo> = CompletableDeferred()
    override val ended = CompletableDeferred<SessionLoss>()
    override val commands = CommandPort { error("unused") }
    override val heardAtMs = 0L

    override fun subscribe(tag: String, payload: String, sink: StreamSink): StreamHandle {
      sinks += sink
      return object : StreamHandle {
        override val heardAtMs = 0L

        override fun ack() = Unit

        override fun caughtUp() = Unit

        override fun cancel() = Unit
      }
    }

    override suspend fun <T> call(tag: String, payload: String, read: (JsonReader) -> T): T = error("unused")

    override fun probe(): Deferred<Boolean> = CompletableDeferred(true)

    override fun close() = Unit
  }

  private fun largest(label: String, row: AssistantMessageRow) {
    val pieces = assertNotNull(row.pieces)
    val most = pieces.maxOf { it.to - it.from }
    assertTrue(most <= ReplyPieces.CODE_CHARS)
    lines += "%-52s %,d characters in one item before, at most %,d in each of %,d now".format(label, row.text.length, most, pieces.size)
  }

  private companion object {
    const val HOST_LIMIT = 256 * 1024
    const val HOST_TAIL = 64 * 1024
    const val WARMUP = 60
    const val SAMPLES = 61
  }
}
