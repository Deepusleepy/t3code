package dev.deepu.fast.core.evidence

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.engine.LinkState
import dev.deepu.fast.core.engine.ServerInfo
import dev.deepu.fast.core.engine.SessionLoss
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.StreamEnd
import dev.deepu.fast.core.engine.StreamHandle
import dev.deepu.fast.core.engine.StreamSink
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.wire.TurnItemQuery
import dev.deepu.fast.core.outbox.CommandPort
import dev.deepu.fast.core.present.EvidenceKind
import dev.deepu.fast.core.present.EvidenceRef
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

class ItemBodiesTest {
  private val thread = ThreadId("t1")
  private val item = ItemId("i1")

  private class Session : SessionPort {
    val asked = ArrayList<TurnItemQuery>()
    var reply: (TurnItemQuery) -> String = { """{"item":null}""" }
    var sink: StreamSink? = null
    var acks = 0
    var cancelled = 0

    override val info: Deferred<ServerInfo> = CompletableDeferred()
    override val ended: Deferred<SessionLoss> = CompletableDeferred()
    override val commands: CommandPort = CommandPort { error("unused") }

    override fun subscribe(tag: String, payload: String, sink: StreamSink): StreamHandle {
      assertEquals("orchestration.subscribeCommandOutput", tag)
      this.sink = sink
      return object : StreamHandle {
        override fun ack() {
          acks++
        }

        override fun cancel() {
          cancelled++
        }
      }
    }

    override suspend fun <T> call(tag: String, payload: String, read: (JsonReader) -> T): T {
      assertEquals("orchestration.getTurnItem", tag)
      val query = TurnItemQuery.read(JsonReader(payload))
      asked += query
      return read(JsonReader(reply(query)))
    }

    override suspend fun probe(timeoutMs: Long): Boolean = true

    override fun close() = Unit

    fun frame(kind: String, text: String, truncated: Boolean = false, running: Boolean = true) {
      val values = """[{"kind":"$kind","text":${JsonWriter.quote(text)},"truncated":$truncated,"running":$running}]"""
      sink!!.chunk(values, 0, values.length)
    }
  }

  private fun command(output: String) = """{"item":{"id":"i1","type":"command_execution","status":"completed","input":"ls","output":${JsonWriter.quote(output)}}}"""

  private fun TestScope.bodies(session: Session?, streams: Boolean = false): ItemBodies {
    val port = HostPort(MutableStateFlow<SessionPort?>(session), MutableStateFlow(if (session == null) LinkState.Offline("offline", null) else LinkState.Online), {}, waitMs = 0)
    return ItemBodies(port, backgroundScope, UnconfinedTestDispatcher(testScheduler), { streams })
  }

  private fun settled(at: Long = 1_000) = EvidenceRef(EvidenceKind.Command, at, fetches = true, running = false)

  private fun EvidenceHandle.text() = model.value.body?.sections?.firstOrNull()?.lines?.text

  @Test
  fun aSettledBodyIsAskedForOnceByRevisionAndReopensWithoutAsking() = runTest {
    val session = Session().apply { reply = { command("a\nb\n") } }
    val bodies = bodies(session)
    val first = bodies.open(thread, item, settled())
    advanceUntilIdle()
    assertEquals(EvidenceState.Ready, first.model.value.state)
    assertEquals("a\nb\n", first.text())
    assertEquals("1970-01-01T00:00:01.000Z", session.asked.single().revision)
    first.close()

    val again = bodies.open(thread, item, settled())
    assertEquals(EvidenceState.Ready, again.model.value.state)
    assertEquals("a\nb\n", again.text())
    assertEquals(1, session.asked.size)

    again.follow(settled(at = 2_000))
    advanceUntilIdle()
    assertEquals(2, session.asked.size)
  }

  @Test
  fun anEntryWithNothingOnTheHostNeverAsks() = runTest {
    val session = Session()
    val handle = bodies(session).open(thread, item, EvidenceRef(EvidenceKind.Command, 1_000, fetches = false, running = false))
    advanceUntilIdle()
    assertEquals(EvidenceModel(ItemBody.Empty, EvidenceState.Ready), handle.model.value)
    assertTrue(session.asked.isEmpty())
  }

  @Test
  fun aToolShowsItsArgumentsBeforeTheHostAnswers() = runTest {
    val handle = bodies(null).open(thread, item, EvidenceRef(EvidenceKind.Tool, 1_000, fetches = true, running = false, local = RawJson("""{"path":"a.kt"}""")))
    assertEquals("path: a.kt", handle.text())
    advanceUntilIdle()
    assertEquals(EvidenceState.Offline, handle.model.value.state)
    assertEquals("path: a.kt", handle.text())
  }

  @Test
  fun aToolCallStillBeingWrittenShowsItsArgumentsAsTheyGrow() = runTest {
    val session = Session()
    session.reply = { """{"item":{"id":"i1","type":"dynamic_tool","status":"running","toolName":"read","input":${if (session.asked.size == 1) "{}" else """{"path":"a.kt"}"""}}}""" }
    fun written(args: String) = EvidenceRef(EvidenceKind.Tool, 0, fetches = true, running = true, local = RawJson(args))
    val handle = bodies(session).open(thread, item, written("{}"))
    advanceUntilIdle()
    assertEquals(null, handle.text())
    handle.follow(written("""{"path":"a.kt"}"""))
    advanceUntilIdle()
    assertEquals("path: a.kt", handle.text())
    handle.follow(written("""{"path":"a.kt"}"""))
    advanceUntilIdle()
    assertEquals(2, session.asked.size)
  }

  @Test
  fun anItemTheHostNoLongerHasSaysSoAndRetryAsksAgain() = runTest {
    val session = Session()
    val handle = bodies(session).open(thread, item, settled())
    advanceUntilIdle()
    assertEquals(EvidenceState.Gone, handle.model.value.state)
    session.reply = { command("back") }
    handle.retry()
    advanceUntilIdle()
    assertEquals("back", handle.text())
  }

  @Test
  fun aRunningCommandStreamsItsTailThenTheFinishedRowFetchesTheWholeOutput() = runTest {
    val session = Session().apply { reply = { command("full output") } }
    val handle = bodies(session, streams = true).open(thread, item, EvidenceRef(EvidenceKind.Command, 1_000, fetches = true, running = true))
    advanceUntilIdle()
    session.frame("replace", "\u001b[32mstep 1\u001b[0m\n", truncated = true)
    advanceUntilIdle()
    assertEquals(EvidenceState.Live, handle.model.value.state)
    assertEquals("step 1\n", handle.text())
    assertEquals(Cut.Earlier, handle.model.value.body!!.sections[0].cut)
    session.frame("append", " 50%\r100%\n")
    advanceUntilIdle()
    assertEquals("step 1\n100%\n", handle.text())
    assertEquals(2, session.acks)
    assertTrue(session.asked.isEmpty())

    session.frame("append", "", running = false)
    advanceUntilIdle()
    assertEquals(EvidenceState.Ready, handle.model.value.state)
    assertEquals(1, session.cancelled)

    handle.follow(settled(at = 5_000))
    advanceUntilIdle()
    assertEquals("full output", handle.text())
    assertEquals(Cut.None, handle.model.value.body!!.sections[0].cut)
  }

  @Test
  fun closingARunningCommandStopsItsStream() = runTest {
    val session = Session()
    val handle = bodies(session, streams = true).open(thread, item, EvidenceRef(EvidenceKind.Command, 1_000, fetches = true, running = true))
    advanceUntilIdle()
    handle.close()
    advanceUntilIdle()
    assertEquals(1, session.cancelled)
  }

  @Test
  fun aStreamTheHostRefusesFallsBackToOneFetch() = runTest {
    val session = Session().apply { reply = { command("so far") } }
    val handle = bodies(session, streams = true).open(thread, item, EvidenceRef(EvidenceKind.Command, 1_000, fetches = true, running = true))
    advanceUntilIdle()
    session.sink!!.ended(StreamEnd.Completed)
    advanceUntilIdle()
    assertEquals("so far", handle.text())
    assertEquals("live", session.asked.single().revision)
  }
}
