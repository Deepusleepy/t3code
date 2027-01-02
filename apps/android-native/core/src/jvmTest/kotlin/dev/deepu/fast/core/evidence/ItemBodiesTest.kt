package dev.deepu.fast.core.evidence

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Detail
import dev.deepu.fast.core.domain.ItemHeader
import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.engine.LinkState
import dev.deepu.fast.core.engine.ServerInfo
import dev.deepu.fast.core.engine.SessionLoss
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.StreamEnd
import dev.deepu.fast.core.engine.StreamHandle
import dev.deepu.fast.core.engine.StreamSink
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.wire.TurnItemQuery
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.outbox.CommandPort
import dev.deepu.fast.core.present.EvidenceKind
import dev.deepu.fast.core.present.EvidenceRef
import dev.deepu.fast.core.present.FeedLabel
import dev.deepu.fast.core.present.derive.ActivityFactory
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject

class ItemBodiesTest {
  private val thread = ThreadId("t1")
  private val item = ItemId("i1")

  private class Session : SessionPort {
    val asked = ArrayList<TurnItemQuery>()
    var reply: (TurnItemQuery) -> String = { """{"item":null}""" }
    val sinks = ArrayList<StreamSink>()
    val payloads = ArrayList<String>()
    var acks = 0
    var cancelled = 0

    override val info: Deferred<ServerInfo> = CompletableDeferred()
    override val ended = CompletableDeferred<SessionLoss>()
    override val commands: CommandPort = CommandPort { error("unused") }
    override val heardAtMs = 0L

    override fun subscribe(tag: String, payload: String, sink: StreamSink): StreamHandle {
      assertEquals("orchestration.subscribeCommandOutput", tag)
      sinks += sink
      payloads += payload
      return object : StreamHandle {
        override val heardAtMs = 0L

        override fun ack() {
          acks++
        }

        override fun caughtUp() = Unit

        override fun cancel() {
          cancelled++
        }
      }
    }

    override suspend fun <T> call(tag: String, payload: String, read: (JsonReader) -> T): T {
      assertEquals("orchestration.getTurnItem", tag)
      val query = WireJson.parseToJsonElement(payload).jsonObject.let { TurnItemQuery(ThreadId(it.string("threadId")!!), ItemId(it.string("itemId")!!), it.string("revision")) }
      asked += query
      return read(JsonReader(reply(query)))
    }

    override fun probe(): Deferred<Boolean> = CompletableDeferred(true)

    override fun close() = Unit

    fun frame(kind: String, text: String, truncated: Boolean = false, running: Boolean = true) {
      val values = """[{"kind":"$kind","text":${JsonWriter.quote(text)},"truncated":$truncated,"running":$running}]"""
      sinks.last().chunk(values, 0, values.length)
    }

    fun drop() {
      ended.complete(SessionLoss("gone"))
      sinks.last().ended(StreamEnd.Lost)
    }
  }

  private val session = Session()
  private val sessions = MutableStateFlow<SessionPort?>(session)
  private val link = MutableStateFlow<LinkState>(LinkState.Online)

  private fun reply(type: String, status: String, at: String, fields: String, id: String = "i1") = """{"item":{"id":"$id","type":"$type","status":"$status","updatedAt":"$at",$fields}}"""

  private fun command(output: String, status: String = "completed", at: String = ONE) = reply("command_execution", status, at, """"input":"ls","output":${JsonWriter.quote(output)}""")

  private fun TestScope.bodies(streams: Boolean = false, waitMs: Long = 0): ItemBodies =
    ItemBodies(HostPort(sessions, link, {}, waitMs), backgroundScope, UnconfinedTestDispatcher(testScheduler), flowOf(streams))

  private fun settled(at: Long = 1_000, source: ThreadId? = null) = EvidenceRef(EvidenceKind.Command, at, fetches = true, running = false, source = source)

  private val running = EvidenceRef(EvidenceKind.Command, 0, fetches = true, running = true)

  private fun EvidenceHandle.text() = model.value.body?.sections?.firstOrNull()?.lines?.text

  private val EvidenceHandle.now
    get() = model.value.state

  @Test
  fun aSettledBodyIsAskedForOnceByRevisionAndReopensWithoutAsking() = runTest {
    session.reply = { command("a\nb\n", at = if (it.revision == ONE) ONE else TWO) }
    val bodies = bodies()
    val first = bodies.open(thread, item, settled())
    advanceUntilIdle()
    assertEquals(EvidenceState.Ready, first.now)
    assertEquals("a\nb\n", first.text())
    assertEquals(ONE, session.asked.single().revision)
    first.close()

    val again = bodies.open(thread, item, settled())
    assertEquals(EvidenceState.Ready, again.now)
    assertEquals("a\nb\n", again.text())
    assertEquals(1, session.asked.size)

    again.follow(settled(at = 2_000))
    advanceUntilIdle()
    assertEquals(EvidenceState.Ready, again.now)
    assertEquals(2, session.asked.size)
  }

  @Test
  fun aReplyThatIsNotTheRowsRevisionIsNeitherFinalNorKeptForIt() = runTest {
    session.reply = { command("newer", at = TWO) }
    val bodies = bodies()
    val handle = bodies.open(thread, item, settled())
    advanceUntilIdle()
    assertEquals(EvidenceState.Snapshot, handle.now)

    session.reply = { command("half", status = "running") }
    val other = bodies.open(thread, item, settled())
    advanceUntilIdle()
    assertEquals(2, session.asked.size)
    assertEquals(EvidenceState.Snapshot, other.now)

    handle.follow(settled(at = 2_000))
    advanceUntilIdle()
    assertEquals(EvidenceState.Ready, handle.now)
    assertEquals("newer", handle.text())
    assertEquals(2, session.asked.size)

    session.reply = { reply("command_execution", "completed", ONE, """"output":"not mine"""", id = "i9") }
    val wrong = bodies.open(thread, item, settled())
    advanceUntilIdle()
    assertEquals(EvidenceState.Failed, wrong.now)
    assertEquals(null, wrong.text())
  }

  @Test
  fun anInheritedRowAsksForTheItemInTheThreadItWasMadeIn() = runTest {
    session.reply = { command("from the source") }
    bodies().open(thread, item, settled(source = ThreadId("parent")))
    advanceUntilIdle()
    assertEquals(ThreadId("parent"), session.asked.single().threadId)
    bodies(streams = true).open(thread, item, settled(source = ThreadId("parent")))
    advanceUntilIdle()
    assertEquals("parent", WireJson.parseToJsonElement(session.payloads.single()).jsonObject.string("threadId"))
  }

  @Test
  fun anEntryWithNothingOnTheHostNeverAsks() = runTest {
    val handle = bodies().open(thread, item, EvidenceRef(EvidenceKind.Command, 1_000, fetches = false, running = false))
    advanceUntilIdle()
    assertEquals(EvidenceModel(ItemBody.Empty, EvidenceState.Ready), handle.model.value)
    assertTrue(session.asked.isEmpty())
  }

  @Test
  fun aToolCallStillBeingWrittenShowsItsArgumentsAsTheyGrowAndAsksTheHostOnce() = runTest {
    sessions.value = null
    link.value = LinkState.Offline("offline", null)
    fun written(args: String) = EvidenceRef(EvidenceKind.Tool, 0, fetches = true, running = true, local = RawJson(args))
    val handle = bodies().open(thread, item, written("""{"path":"a"}"""))
    advanceUntilIdle()
    assertEquals(EvidenceState.Offline, handle.now)
    assertEquals("path: a", handle.text())

    session.reply = { reply("dynamic_tool", "running", ONE, """"toolName":"read","input":{},"output":"so far"""") }
    sessions.value = session
    advanceUntilIdle()
    repeat(20) {
      handle.follow(written("""{"path":"a.kt$it"}"""))
      advanceUntilIdle()
    }
    assertEquals(EvidenceState.Snapshot, handle.now)
    assertEquals("path: a.kt19\n\nso far", handle.model.value.body!!.copyText())
    assertEquals(1, session.asked.size)
  }

  @Test
  fun anItemTheHostNoLongerHasSaysSoAndRetryAsksAgain() = runTest {
    val handle = bodies().open(thread, item, settled())
    advanceUntilIdle()
    assertEquals(EvidenceState.Gone, handle.now)
    session.reply = { command("back") }
    handle.retry()
    advanceUntilIdle()
    assertEquals("back", handle.text())
  }

  @Test
  fun aFinishedCommandOnAStreamingHostShowsTheEndOfItsOutput() = runTest {
    val bodies = bodies(streams = true)
    val handle = bodies.open(thread, item, settled())
    advanceUntilIdle()
    session.frame("replace", (1..500).joinToString("") { "line $it\n" } + "error: the reason\n", truncated = true, running = false)
    advanceUntilIdle()
    assertEquals(EvidenceState.Ready, handle.now)
    assertTrue(handle.text()!!.endsWith("error: the reason\n"))
    assertEquals(Cut.Earlier, handle.model.value.body!!.sections[0].cut)
    assertTrue(session.asked.isEmpty())
    assertEquals(EvidenceState.Ready, bodies.open(thread, item, settled()).now)
  }

  @Test
  fun aRunningCommandShowsItsLastLinesAndCountsTheRest() = runTest {
    val handle = bodies(streams = true).open(thread, item, running)
    advanceUntilIdle()
    session.frame("replace", (1..100).joinToString("") { "line $it\n" })
    session.frame("append", " 50%\r")
    advanceUntilIdle()
    val section = handle.model.value.body!!.sections.single()
    assertEquals(EvidenceState.Live, handle.now)
    assertEquals((86..100).joinToString("\n") { "line $it" } + "\n 50%", section.lines.text)
    assertEquals(101, section.count)
    assertTrue(section.partial)
    assertEquals(101, handle.whole()!!.sections.single().count)
    assertEquals(2, session.acks)
  }

  @Test
  fun outputThatChangesNoVisibleLineShowsNothingNew() = runTest {
    val handle = bodies(streams = true).open(thread, item, running)
    advanceUntilIdle()
    session.frame("replace", "building\n")
    advanceUntilIdle()
    val seen = handle.model.value
    session.frame("append", "\u001b[32m\u001b[0m\u001b[?25l")
    advanceUntilIdle()
    assertSame(seen, handle.model.value)
  }

  @Test
  fun theLastFrameIsTheFinishedOutputWhicheverComesFirstItOrTheFinishedRow() = runTest {
    for (rowFirst in listOf(false, true)) {
      val bodies = bodies(streams = true)
      val handle = bodies.open(thread, item, running)
      advanceUntilIdle()
      session.frame("replace", "step 1\n")
      advanceUntilIdle()
      if (rowFirst) {
        handle.follow(settled())
        advanceUntilIdle()
        assertEquals(EvidenceState.Live, handle.now)
      }
      session.frame("replace", "step 1\nfailed\n", running = false)
      advanceUntilIdle()
      handle.follow(settled())
      advanceUntilIdle()
      assertEquals(EvidenceState.Ready, handle.now)
      assertEquals("step 1\nfailed\n", handle.text())
      assertEquals("step 1\nfailed\n", bodies.open(thread, item, settled()).text())
    }
    assertTrue(session.asked.isEmpty())
  }

  @Test
  fun aLostStreamNeverReadsAsFinishedAndComesBackHoweverOftenItIsLost() = runTest {
    val handle = bodies(streams = true, waitMs = 10_000).open(thread, item, running)
    advanceUntilIdle()
    session.frame("replace", "step 1\n")
    advanceUntilIdle()
    handle.follow(settled())
    var last = session
    repeat(6) { time ->
      last.drop()
      sessions.value = null
      runCurrent()
      assertEquals(EvidenceState.Loading, handle.now)
      advanceTimeBy(20_000)
      assertEquals(EvidenceState.Offline, handle.now)
      assertEquals("step 1", handle.text())
      last = Session()
      sessions.value = last
      runCurrent()
      last.frame("replace", "step 1\n")
      runCurrent()
      assertEquals(EvidenceState.Live, handle.now, "time $time")
    }
    last.frame("replace", "step 1\ndone\n", running = false)
    runCurrent()
    assertEquals(EvidenceState.Ready, handle.now)
  }

  @Test
  fun onlyAnEntryOnScreenInAnAppInFrontStreams() = runTest {
    val bodies = bodies(streams = true)
    val handle = bodies.open(thread, item, running)
    advanceUntilIdle()
    session.frame("replace", "step 1\n")
    advanceUntilIdle()
    fun open() = session.sinks.size - session.cancelled
    assertEquals(1, open())
    handle.watch(false)
    advanceUntilIdle()
    assertEquals(0, open())
    handle.watch(true)
    advanceUntilIdle()
    assertEquals(1, open())
    bodies.front(false)
    advanceUntilIdle()
    assertEquals(0, open())
    assertEquals("step 1", handle.text())
    bodies.front(true)
    advanceUntilIdle()
    session.frame("replace", "step 2\n")
    advanceUntilIdle()
    assertEquals(1, open())
    assertEquals("step 2", handle.text())
    handle.close()
    advanceUntilIdle()
    assertEquals(0, open())
  }

  @Test
  fun aFinishedBodyIsNotAskedForAgainWhenItComesBackOnScreen() = runTest {
    session.reply = { command("done") }
    val handle = bodies().open(thread, item, settled())
    advanceUntilIdle()
    handle.watch(false)
    advanceUntilIdle()
    handle.watch(true)
    advanceUntilIdle()
    assertEquals(1, session.asked.size)
    assertEquals(EvidenceState.Ready, handle.now)
  }

  @Test
  fun aStreamTheHostRefusesFallsBackToOneRequestAndAllOfItIsWhatTheRowShows() = runTest {
    session.reply = { command("so far", status = "running") }
    for (sentFirst in listOf(null, "older 1\nolder 2\n")) {
      val handle = bodies(streams = true).open(thread, item, running)
      advanceUntilIdle()
      if (sentFirst != null) session.frame("replace", sentFirst)
      advanceUntilIdle()
      session.sinks.last().ended(StreamEnd.Completed)
      advanceUntilIdle()
      assertEquals(EvidenceState.Snapshot, handle.now)
      assertEquals("so far", handle.text())
      assertEquals("so far", handle.whole()!!.copyText())
      assertEquals("live", session.asked.last().revision)
      handle.close()
    }
    assertEquals(2, session.asked.size)
  }

  @Test
  fun aCommandOpenedBeforeTheHostSaidWhetherItStreamsWaitsForTheAnswer() = runTest {
    for (says in listOf(true, false)) {
      session.reply = { command("the start") }
      val asked = session.asked.size
      val streams = MutableStateFlow<Boolean?>(null)
      val handle = ItemBodies(HostPort(sessions, link, {}, 0), backgroundScope, UnconfinedTestDispatcher(testScheduler), streams).open(thread, item, settled())
      runCurrent()
      assertEquals(EvidenceState.Loading, handle.now)
      assertEquals(asked, session.asked.size)
      streams.value = says
      runCurrent()
      if (says) session.frame("replace", "the end\n", truncated = true, running = false)
      runCurrent()
      assertEquals(EvidenceState.Ready, handle.now)
      assertEquals(if (says) "the end\n" else "the start", handle.text())
      assertEquals(if (says) asked else asked + 1, session.asked.size)
    }
  }

  @Test
  fun aForgottenHostsBodiesStopAndAreNotKept() = runTest {
    session.reply = { command("done") }
    val bodies = bodies()
    bodies.open(thread, item, settled())
    advanceUntilIdle()
    bodies.forgetHeld()
    bodies.open(thread, item, settled())
    advanceUntilIdle()
    assertEquals(2, session.asked.size)
    val streaming = bodies(streams = true)
    streaming.open(thread, item, running)
    advanceUntilIdle()
    streaming.close()
    advanceUntilIdle()
    assertEquals(session.sinks.size, session.cancelled)
  }

  @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
  @Test
  fun expiredToolOutputNeverFetchesAndAnUnapprovedCallIsNotAFailure() = runTest {
    val header = ItemHeader(item, null, null, null, null, 1, ItemStatus.Failed, null, Timestamp.None, Timestamp(1_000), Timestamp.None, false, null, awaitingApproval = true)
    val tool = TurnItem.DynamicTool(header, "lookup", RawJson("""{"name":"local"}"""), Detail.Full, outputExpired = true)
    val activity = ActivityFactory.create("tool", item, tool)
    val ref = activity.evidence!!
    val bodies = bodies()
    val handle = bodies.open(thread, item, ref)
    advanceUntilIdle()
    assertTrue(session.asked.isEmpty())
    assertTrue(handle.text().orEmpty().contains("local"))
    assertTrue(!activity.displayFailure)
    assertTrue(activity.visible)
    assertEquals(FeedLabel.StoppedBeforeApproval("lookup"), activity.rowLabel)
    assertEquals(activity.rowLabel, activity.singleCallLabel())
    handle.close()

    session.reply = { reply("dynamic_tool", "completed", ONE, """"toolName":"lookup","output":"stale"""") }
    val prior = bodies.open(thread, item, ref.copy(outputExpired = false, fetches = true))
    advanceUntilIdle()
    assertTrue(prior.text().orEmpty().contains("stale"))
    prior.follow(ref)
    assertTrue(prior.text().orEmpty().contains("local"))
    prior.close()
    val again = bodies.open(thread, item, ref)
    advanceUntilIdle()
    assertTrue(again.text().orEmpty().contains("local"))
    assertEquals(1, session.asked.size)
    again.close()
  }

  @Test
  fun clippedReasoningFetchesFullTextOnDemand() = runTest {
    val header = ItemHeader(item, null, null, null, null, 1, ItemStatus.Completed, null, Timestamp.None, Timestamp(1_000), Timestamp(1_000), false, null)
    val clipped = TurnItem.Reasoning(header, dev.deepu.fast.core.domain.TextChunks.of("short preview"), streaming = false, detail = Detail.Clipped(dev.deepu.fast.core.domain.LoadState.Idle))
    val activity = ActivityFactory.create("reason", item, clipped)
    val ref = assertNotNull(activity.evidence)
    assertEquals(EvidenceKind.Reasoning, ref.kind)
    session.reply = { reply("reasoning", "completed", ONE, """"text":"full reasoning body from host"""") }
    val bodies = bodies()
    val handle = bodies.open(thread, item, ref)
    advanceUntilIdle()
    assertEquals(EvidenceState.Ready, handle.now)
    assertEquals("full reasoning body from host", handle.text())
    assertEquals(1, session.asked.size)
    handle.close()
  }

  private companion object {
    const val ONE = "1970-01-01T00:00:01.000Z"
    const val TWO = "1970-01-01T00:00:02.000Z"
  }
}
