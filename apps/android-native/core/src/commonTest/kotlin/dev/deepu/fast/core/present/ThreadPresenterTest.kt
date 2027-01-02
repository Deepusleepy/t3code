package dev.deepu.fast.core.present

import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.DeltaTarget
import dev.deepu.fast.core.domain.Message
import dev.deepu.fast.core.domain.MessageRole
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.engine.Changes
import dev.deepu.fast.core.engine.ControlOutcome
import dev.deepu.fast.core.engine.Freshness
import dev.deepu.fast.core.engine.StaleReason
import dev.deepu.fast.core.engine.ThreadView
import dev.deepu.fast.core.engine.ViewSource
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.markdown.MdHeading
import dev.deepu.fast.core.markdown.StreamingParser
import dev.deepu.fast.core.outbox.ControlCommand
import dev.deepu.fast.core.outbox.MessageShown
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.derive.FeedFixtures
import dev.deepu.fast.core.present.derive.TypedFeed
import dev.deepu.fast.core.present.derive.describe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ThreadPresenterTest {
  private val PROJ = ThreadLabel("Listed", "Proj", "/work/proj")

  private fun view(state: ThreadState?, freshness: Freshness = Freshness.Current, controls: Map<OperationId, ControlOutcome> = emptyMap()) =
    ThreadView(1, state, ViewSource.Live, freshness, controls, 7)

  private fun turns(count: Int, liveLast: Boolean = false): ThreadState {
    val runs = StringBuilder()
    val items = StringBuilder()
    for (turn in 0 until count) {
      val live = liveLast && turn == count - 1
      val base = turn * 60
      if (turn > 0) {
        runs.append(',')
        items.append(',')
      }
      runs.append("""{"id": "r$turn", "ordinal": ${turn + 1}, "status": "${if (live) "running" else "completed"}", "startedAt": $base${if (live) "" else ", \"completedAt\": ${base + 50}"}}""")
      items.append("""{"id": "u$turn", "runId": "r$turn", "type": "user_message", "messageId": "mu$turn", "text": "Turn $turn", "at": $base},""")
      items.append("""{"id": "c$turn", "runId": "r$turn", "type": "command_execution", "input": "ls $turn", "exitCode": 0, "at": ${base + 1}},""")
      items.append("""{"id": "a$turn", "runId": "r$turn", "type": "assistant_message", "messageId": "ma$turn", "text": "# Answer $turn\n\nDone with **$turn**.", "at": ${base + 2}}""")
    }
    return TypedFeed.inline("""{"runs": [$runs], "items": [$items]}""")
  }

  @Test
  fun theSameViewTwiceIsTheSameModel() {
    val presenter = ThreadPresenter()
    val state = turns(3)
    val first = presenter.present(view(state), emptyList(), PROJ, emptyList())
    assertSame(first, presenter.present(view(state), emptyList(), PROJ, emptyList()))
    assertEquals(ThreadStatus.Current, first.status)
    assertNotNull(first.proof)
  }

  @Test
  fun aFoldSaysWhetherItsRowsShowAndTheToggleFlipsBoth() {
    val presenter = ThreadPresenter()
    val state = turns(3, liveLast = true)
    fun folds(model: ThreadModel) = model.rows.filterIsInstance<RunFoldRow>().associate { fold -> fold.key to (fold.open to model.rows.any { it.foldKey == fold.key }) }
    val before = folds(presenter.present(view(state), emptyList(), null, emptyList()))
    assertEquals(mapOf("run-fold:r0" to (false to false), "run-fold:r1" to (false to false), "run-fold:r2" to (true to false)), before)

    assertTrue(presenter.folds(before.keys))
    val after = folds(presenter.present(view(state), emptyList(), null, emptyList()))
    assertEquals(mapOf("run-fold:r0" to (true to true), "run-fold:r1" to (true to true), "run-fold:r2" to (false to false)), after)
  }

  @Test
  fun onlyMarkdownRowsAmongTheLast16AreParsed() {
    val presenter = ThreadPresenter()
    val model = presenter.present(view(turns(40)), emptyList(), null, emptyList())
    val window = model.rows.takeLast(MarkdownWindow.DEFAULT_ROWS)
    val markdown = window.filterIsInstance<AssistantMessageRow>()
    assertTrue(markdown.isNotEmpty())
    for (row in markdown) assertIs<MdHeading>(assertNotNull(row.blocks, row.key).first())
    assertEquals(markdown.size, presenter.parsedRows)
    val older = model.rows.dropLast(MarkdownWindow.DEFAULT_ROWS).filterIsInstance<AssistantMessageRow>()
    assertTrue(older.isNotEmpty())
    assertTrue(older.all { it.blocks == null })
  }

  private fun sent(operation: String, messageId: String, createdAtMs: Long, status: ReceiptStatus = ReceiptStatus.Saved) =
    Receipt(OperationId(operation), ThreadId("t1"), OperationKind.Message(messageId, "hi $operation", MessageShown(MessageId(messageId), "hi $operation", emptyList(), SendMode.Queue, createdAtMs)), status)

  @Test
  fun twoOperationsWithOneMessageIdShowOneRowAndTheLaterIsDiscardOnly() {
    val model = ThreadPresenter().present(view(turns(2)), listOf(sent("later", "m-dup", 20), sent("first", "m-dup", 10)), null, emptyList())
    val pending = model.rows.filterIsInstance<UserMessageRow>().filter { it.delivery is Delivery.Pending }
    assertEquals(listOf("m-dup" to OperationId("first")), pending.map { it.key to (it.delivery as Delivery.Pending).operation.id })
    assertEquals("hi first", pending.single().text)
    val other = model.operations.single()
    assertEquals(OperationId("later") to (false to true), other.id to (other.canRetry to other.canDiscard))
  }

  @Test
  fun aPendingRowGoesOnceTheThreadShowsItsMessageWhateverItsReceiptSays() {
    val turns = turns(2)
    val echoed = Message(MessageId("mu1"), RunId("r1"), MessageRole.User, TextChunks.of("Turn 1"), true, emptyList(), Timestamp(60), Timestamp(60))
    val state = turns.copy(messages = turns.messages.put("mu1", echoed))
    val model = ThreadPresenter().present(view(state), listOf(sent("shown", "mu1", 10, ReceiptStatus.Accepted), sent("waiting", "m-new", 20)), null, emptyList())
    assertEquals(listOf("mu1", "m-new"), model.rows.filterIsInstance<UserMessageRow>().map { it.key }.filter { it == "mu1" || it == "m-new" })
    assertEquals(listOf(OperationId("waiting")), model.rows.mapNotNull { ((it as? UserMessageRow)?.delivery as? Delivery.Pending)?.operation?.id })
    assertEquals("m-new", model.rows.last().key)
  }

  @Test
  fun aThreadThisDeviceNeverReadHasItsNameFromTheListAndIsNotTakenForAnEmptyOne() {
    val unread = ThreadPresenter().present(view(null, Freshness.Stale(StaleReason.Offline)), emptyList(), PROJ, emptyList())
    assertEquals("Listed" to false, unread.header.title to unread.header.isLoaded)
    assertTrue(ThreadPresenter().present(view(turns(0), Freshness.Stale(StaleReason.Offline)), emptyList(), PROJ, emptyList()).header.isLoaded)
  }

  @Test
  fun aDeletedOrForbiddenThreadStillOffersItsUnsentMessageToCopyOrDiscardAndShowsNothingOfTheHosts() {
    for ((freshness, status) in listOf(Freshness.Deleted to ThreadStatus.Deleted, Freshness.Forbidden to ThreadStatus.Forbidden)) {
      val model = ThreadPresenter().present(view(turns(2, liveLast = true), freshness), listOf(sent("lost", "m-new", 20, ReceiptStatus.NotSent)), PROJ, emptyList())
      val row = assertIs<UserMessageRow>(model.rows.single(), "$freshness")
      assertEquals("hi lost", row.text)
      val operation = assertIs<Delivery.Pending>(row.delivery).operation
      assertEquals(false to true, operation.canRetry to operation.canDiscard, "$freshness")
      assertEquals(status, model.status)
      assertEquals("", model.header.title)
      assertNull(model.stop)
      assertTrue(model.requests.isEmpty())
      assertEquals(SendOffer.Unavailable, model.composer.offer)
    }
  }

  private fun queued(): ThreadState {
    val state =
      TypedFeed.inline(
        """{"runs": [
          {"id": "r0", "ordinal": 1, "status": "running", "startedAt": 0},
          {"id": "r1", "ordinal": 2, "status": "queued", "queuePosition": 1, "queueHeld": true},
          {"id": "r2", "ordinal": 3, "status": "queued", "queuePosition": 0, "queueHeld": true}
        ], "items": [{"id": "u0", "runId": "r0", "type": "user_message", "messageId": "um-r0", "text": "A", "at": 0}]}""",
      )
    var messages = state.messages
    for ((run, text) in listOf("r1" to "B", "r2" to "C")) {
      messages = messages.put("um-$run", Message(MessageId("um-$run"), RunId(run), MessageRole.User, TextChunks.of(text), true, emptyList(), Timestamp(10), Timestamp(10)))
    }
    return state.copy(messages = messages)
  }

  @Test
  fun aQueuedMessageShowsOnceInTheQueueInTheHostsOrderWithWhatTheNextSendStarts() {
    val model = ThreadPresenter().present(view(queued()), listOf(sent("b", "um-r1", 10, ReceiptStatus.Accepted)), null, emptyList())
    assertEquals(listOf("C" to true, "B" to true), model.queue.messages.map { it.text to it.held })
    assertTrue(model.queue.held)
    assertTrue(model.rows.none { it is UserMessageRow && it.messageId.value != "um-r0" }, model.rows.describe())
    assertEquals(2, model.composer.releasesHeld)
  }

  @Test
  fun aLocalMessageStaysUntilTheHostShowsWhereItWent() {
    val state = queued()
    val orphan = Message(MessageId("um-r9"), RunId("r9"), MessageRole.User, TextChunks.of("D"), true, emptyList(), Timestamp(20), Timestamp(20))
    val model = ThreadPresenter().present(view(state.copy(messages = state.messages.put("um-r9", orphan))), listOf(sent("d", "um-r9", 20, ReceiptStatus.Accepted)), null, emptyList())
    assertEquals(listOf("um-r9"), model.rows.filter { it is UserMessageRow && (it as UserMessageRow).delivery is Delivery.Pending }.map { (it as UserMessageRow).messageId.value })
  }

  @Test
  fun resumeAndCancelShowOnTheQueueTheyActOn() {
    val thread = ThreadId("t1")
    val resume = Receipt(OperationId("resume"), thread, OperationKind.Control(ControlCommand.ResumeQueue(thread), null), ReceiptStatus.Sending)
    val cancel = Receipt(OperationId("cancel"), thread, OperationKind.Control(ControlCommand.CancelQueued(thread, RunId("r1")), null), ReceiptStatus.Sending)
    val model = ThreadPresenter().present(view(queued()), listOf(resume, cancel), null, emptyList())
    assertEquals(OperationId("resume"), model.queue.resume?.id)
    assertEquals(mapOf("C" to null, "B" to OperationId("cancel")), model.queue.messages.associate { it.text to it.operation?.id })
    assertTrue(model.operations.isEmpty())
  }

  @Test
  fun aStopTheProviderDidNotConfirmSaysOnlyTheHostCanEndIt() {
    fun stop(unresponsiveAt: String?) =
      TypedFeed.inline(
        """{"runs": [{"id": "r0", "ordinal": 1, "status": "running", "startedAt": 0}], "items": [
          {"id": "u0", "runId": "r0", "type": "user_message", "messageId": "um-r0", "text": "A", "at": 0},
          {"id": "s0", "runId": "r0", "type": "run_interrupt_request", "status": "running", "message": "Stop", "unresponsiveAt": ${unresponsiveAt?.let { "\"$it\"" } ?: "null"}, "at": 1}
        ]}""",
      )
    assertEquals(false, ThreadPresenter().present(view(stop(null)), emptyList(), null, emptyList()).stop?.unresponsive)
    assertEquals(true, ThreadPresenter().present(view(stop(FeedFixtures.iso(FeedFixtures.BASE_MS + 5_000))), emptyList(), null, emptyList()).stop?.unresponsive)
  }

  @Test
  fun aStaleThreadNamesWhyAndOffersNoProof() {
    val model = ThreadPresenter().present(view(turns(2), Freshness.Stale(StaleReason.Offline)), emptyList(), null, emptyList())
    assertEquals(ThreadStatus.Offline, model.status)
    assertNull(model.proof)
    assertEquals(ThreadStatus.Opening, ThreadPresenter.status(Freshness.Syncing, null))
  }

  @Test
  fun aStopOfTheRunningRunRidesTheStopControlNotTheOperationList() {
    val state = turns(2, liveLast = true)
    val stop = Receipt(OperationId("s1"), ThreadId("t1"), OperationKind.Control(ControlCommand.Stop(ThreadId("t1"), RunId("r1")), null), ReceiptStatus.Uncertain)
    val other = Receipt(OperationId("s0"), ThreadId("t1"), OperationKind.Control(ControlCommand.Stop(ThreadId("t1"), RunId("r0")), null), ReceiptStatus.NotSent)
    val model = ThreadPresenter().present(view(state, controls = mapOf(OperationId("s0") to ControlOutcome.Superseded)), listOf(stop, other), null, emptyList())
    val control = assertNotNull(model.stop)
    assertEquals(RunId("r1"), control.run)
    assertEquals(OperationPhase.Checking, control.operation?.phase)
    assertEquals(listOf(OperationId("s0")), model.operations.map { it.id })
    assertEquals(OperationPhase.Over, model.operations.single().phase)
    assertEquals(SendOffer.Queue, model.composer.offer)
  }

  @Test
  fun retainDropsLookupMapsAndRepublishesTrimmedRowsWithoutMarkingStale() {
    val presenter = ThreadPresenter()
    val state = turns(24)
    val currentView = view(state)
    val initial = presenter.present(currentView, emptyList(), null, emptyList())
    presenter.viewport(initial.rows.first().key, initial.rows.last().key, state)
    val expanded = presenter.turn(currentView, dev.deepu.fast.core.engine.Changes.None, allFast = true, inPlace = false, leased = true, emptyList(), null, emptyList())
    val before = assertIs<PresentStep.Publish>(expanded).model
    assertTrue(before.rows.count { it is AssistantMessageRow && it.blocks != null } > 8)
    assertTrue(presenter.lookupCount > 0)
    val retained = assertNotNull(presenter.retain())
    assertEquals(0, presenter.lookupCount, "retain must clear index, slot, and fold maps")
    assertTrue(retained.rows.count { it is AssistantMessageRow && it.blocks != null } <= 8)
    assertSame(retained, presenter.published)
    val derivesBefore = presenter.derives
    presenter.leased(state)
    presenter.turn(currentView, dev.deepu.fast.core.engine.Changes.None, allFast = true, inPlace = false, leased = true, emptyList(), null, emptyList())
    assertEquals(derivesBefore, presenter.derives, "reopening unchanged must not force a structural derive")
  }

  @Test
  fun aLaneParseDroppedWhileUnleasedClearsTheSlotSoTheNextLargeParseDoesNotStall() {
    val large = "# Heading\n\n" + "Paragraph line for unleased lane drop test.\n\n".repeat(200)
    val base = turns(20)
    val a0 = base.items["a0"] as dev.deepu.fast.core.domain.TurnItem.AssistantMessage
    val a19 = base.items["a19"] as dev.deepu.fast.core.domain.TurnItem.AssistantMessage
    val state =
      base.copy(
        items =
          base.items
            .put("a0", a0.copy(text = TextChunks.of(large)))
            .put("a19", a19.copy(text = TextChunks.of(large + "second"))),
      )
    val currentView = view(state)
    val asks = ArrayList<LaneParse>()
    val presenter = ThreadPresenter().apply { lane = { asks.add(it) } }
    val initial = presenter.present(currentView, emptyList(), null, emptyList())
    assertEquals(1, asks.size, "large visible row asks the decode lane")
    val firstAsk = asks.removeFirst()
    assertTrue(presenter.window.lanePending())
    assertNull(presenter.parsed(firstAsk.key, firstAsk.source, StreamingParser.parse(firstAsk.source), currentView, leased = false))
    assertTrue(!presenter.window.lanePending(), "dropping a lane result while unleased must retire the waiting slot")
    presenter.leased(state)
    presenter.viewport(initial.rows.first().key, initial.rows[2].key, state)
    presenter.turn(currentView, dev.deepu.fast.core.engine.Changes.None, allFast = true, inPlace = false, leased = true, emptyList(), null, emptyList())
    assertEquals(1, asks.size, "next large row after re-leasing must not stall on an uncleared lane slot")
  }

  @Test
  fun aNoteWhileRetainedSkipsLookupRebuildAndMarksNeedsDerive() {
    val presenter = ThreadPresenter()
    val state = turns(24, liveLast = true)
    val currentView = view(state)
    presenter.present(currentView, emptyList(), null, emptyList())
    presenter.retain()
    assertEquals(0, presenter.lookupCount)
    val delta =
      ThreadStreamValue.TextDelta(
        sequence = dev.deepu.fast.core.domain.Seq(100),
        target = DeltaTarget.Message,
        id = "ma23",
        mirrorItemId = dev.deepu.fast.core.ItemId("a23"),
        offset = 0,
        chunk = "more ",
        occurredAt = Timestamp(2000),
        updatedAt = Timestamp(2000),
        mirrorUpdatedAt = Timestamp(2000),
        done = false,
      )
    presenter.note(delta, state.items)
    assertEquals(0, presenter.lookupCount, "noting a delta while retained must not rebuild foreground lookup maps")
    val derivesBefore = presenter.derives
    presenter.leased(state)
    presenter.turn(currentView, Changes.None, allFast = true, inPlace = false, leased = true, emptyList(), null, emptyList())
    assertEquals(derivesBefore + 1, presenter.derives, "next lease must derive after a skipped retained delta")
  }

  @Test
  fun streamingPatchRefitsAggregateMarkdownWindowCapAcrossOtherParsedRows() {
    val body = "p\n\n".repeat(450)
    val base = turns(9, liveLast = true)
    var items = base.items
    for (i in 0 until 8) {
      val item = items["a$i"] as TurnItem.AssistantMessage
      items = items.put("a$i", item.copy(text = TextChunks.of(body)))
    }
    val initialStream = "s\n\n".repeat(40)
    val liveItem = items["a8"] as TurnItem.AssistantMessage
    items = items.put("a8", liveItem.copy(text = TextChunks.of(initialStream), streaming = true))
    var state = base.copy(items = items)
    val presenter = ThreadPresenter(unpresentedPatches = 64)
    val initial = presenter.present(view(state), emptyList(), null, emptyList())
    presenter.viewport(initial.rows.first().key, initial.rows.last().key, state)
    val applied = presenter.turn(view(state), Changes.None, allFast = true, inPlace = false, leased = true, emptyList(), null, emptyList())
    val beforeModel = (applied as? PresentStep.Publish)?.model ?: initial
    val parsedBefore = beforeModel.rows.count { it is AssistantMessageRow && it.blocks != null }
    assertEquals(9, parsedBefore, "all 8 static rows plus the small streaming row start parsed")
    assertTrue(presenter.window.bytes > WindowCaps.Foreground.bytes - 60_000L, "window starts near cap: ${presenter.window.bytes}")
    assertTrue(presenter.window.bytes <= WindowCaps.Foreground.bytes, "window starts under cap: ${presenter.window.bytes}")
    var currentText = (state.items["a8"] as TurnItem.AssistantMessage).text
    var latestModel = beforeModel
    repeat(30) { step ->
      val chunk = "w$step\n\n".repeat(25)
      currentText = currentText.append(chunk)
      val updated = (state.items["a8"] as TurnItem.AssistantMessage).copy(text = currentText)
      state = state.copy(items = state.items.put("a8", updated))
      val delta =
        ThreadStreamValue.TextDelta(
          sequence = dev.deepu.fast.core.domain.Seq(100L + step),
          target = DeltaTarget.Message,
          id = "ma8",
          mirrorItemId = dev.deepu.fast.core.ItemId("a8"),
          offset = currentText.length - chunk.length,
          chunk = chunk,
          occurredAt = Timestamp(2000L + step),
          updatedAt = Timestamp(2000L + step),
          mirrorUpdatedAt = Timestamp(2000L + step),
          done = false,
        )
      presenter.note(delta, state.items)
      val stepped = presenter.turn(view(state), Changes.Content, allFast = true, inPlace = true, leased = true, emptyList(), null, emptyList())
      latestModel = assertIs<PresentStep.Publish>(stepped).model
      assertTrue(
        presenter.window.bytes <= WindowCaps.Foreground.bytes,
        "step $step: aggregate window bytes ${presenter.window.bytes} exceeded cap ${WindowCaps.Foreground.bytes}",
      )
    }
    val streamingRow = latestModel.rows.filterIsInstance<AssistantMessageRow>().single { it.messageId.value == "ma8" }
    assertNotNull(streamingRow.blocks, "pinned streaming row stays parsed while individually under cap")
    val olderParsed = latestModel.rows.filterIsInstance<AssistantMessageRow>().count { it.messageId.value != "ma8" && it.blocks != null }
    assertTrue(olderParsed < 8, "at least one older parsed row must be evicted from the published model, still had $olderParsed")
  }

  private fun hostFeed(vararg items: String): ThreadState =
    TypedFeed.inline("""{"runs": [{"id": "r0", "ordinal": 1, "status": "running", "startedAt": 0}], "items": [${items.joinToString(",")}]}""")

  private fun said(item: String, messageId: String, at: Int, fresh: Boolean = false) =
    """{"id": "$item", "runId": "r0", "type": "user_message", "messageId": "$messageId", "text": "user $item", "freshContext": $fresh, "at": $at}"""

  private fun replied(item: String, messageId: String, at: Int, streaming: Boolean = false) =
    """{"id": "$item", "runId": "r0", "type": "assistant_message", "messageId": "$messageId", "text": "reply $item", "streaming": $streaming, "at": $at}"""

  private fun assertKeysUnique(model: ThreadModel) {
    val keys = model.rows.map { it.key }
    val repeated = keys.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    assertTrue(repeated.isEmpty(), "repeated keys $repeated in\n${model.rows.describe()}")
    assertTrue(keys.none { it.startsWith("block:") || it.startsWith("history:") }, "a row key entered the app's namespaces:\n${model.rows.describe()}")
  }

  @Test
  fun aReplyRenamedForADuplicateIdIsNotRedrawnByTheNextDerive() {
    val state = hostFeed(said("u0", "m0", 0), replied("a0", "x", 1), replied("a1", "x", 2), said("u1", "m1", 3))
    val presenter = ThreadPresenter()
    val first = presenter.present(view(state), emptyList(), null, emptyList())
    assertTrue(first.rows.any { it.key == "assistant:x" }, "the second reply took a fallback key:\n${first.rows.describe()}")
    presenter.invalidate()
    val again = presenter.present(view(state), emptyList(), null, emptyList())
    assertSame(first.rows, again.rows, "nothing changed, so no row is redrawn:\n${again.rows.describe()}")

    val earlier = state.items["a0"] as TurnItem.AssistantMessage
    val grown = presenter.present(view(state.copy(items = state.items.put("a0", earlier.copy(text = earlier.text.append(" more"))))), emptyList(), null, emptyList())
    val renamed = first.rows.indexOfFirst { it.key == "assistant:x" }
    assertSame(first.rows[renamed], grown.rows[renamed], "a change above the renamed reply leaves it as it was:\n${grown.rows.describe()}")
  }

  @Test
  fun rowKeysStayUniqueWhateverMessageIdsTheHostSends() {
    val hostile =
      arrayOf(
        said("u0", "x", 0, fresh = true),
        replied("a0", "x", 1),
        said("u1", "x", 2, fresh = true),
        replied("a1", "x", 3),
        replied("a2", "x", 4),
        said("u2", "reply#1", 5),
        replied("a3", "reply", 6),
        said("u3", "user:x", 7),
        replied("a4", "work:c0", 8),
        said("u4", "live-activity-row", 9),
        replied("a5", "history", 10),
        said("u5", "block:1:x", 11),
        replied("a6", "dup:1:x", 12),
        said("u6", "assistant", 13),
        replied("a7", "block", 14),
      )
    val presenter = ThreadPresenter()
    val first = presenter.present(view(hostFeed(*hostile)), listOf(sent("o1", "x", 100), sent("o2", "reply", 101)), null, emptyList())
    assertKeysUnique(first)
    val grown = presenter.present(view(hostFeed(*hostile, replied("a8", "x", 15), said("u7", "x", 16))), listOf(sent("o1", "x", 100)), null, emptyList())
    assertKeysUnique(grown)
    val again = presenter.present(view(hostFeed(*hostile, replied("a8", "x", 15), said("u7", "x", 16))), listOf(sent("o1", "x", 100)), null, emptyList())
    assertKeysUnique(again)
    assertEquals(grown.rows.map { it.key }, again.rows.map { it.key }, "fallback keys are stable across derives")
  }

  @Test
  fun aTokenForAFoldedReplyNeverLandsOnAVisibleReplyWithTheSameId() = assertAFoldedReplysTokenMissesTheVisibleReply(reopened = false)

  @Test
  fun aTokenForAFoldedReplyAfterAnUnchangedReopenNeverLandsOnAVisibleReplyWithTheSameId() = assertAFoldedReplysTokenMissesTheVisibleReply(reopened = true)

  private fun assertAFoldedReplysTokenMissesTheVisibleReply(reopened: Boolean) {
    var state =
      TypedFeed.inline(
        """{"runs": [{"id": "r0", "ordinal": 1, "status": "completed", "startedAt": 0, "completedAt": 50}, {"id": "r1", "ordinal": 2, "status": "running", "startedAt": 60}], "items": [""" +
          """{"id": "u0", "runId": "r0", "type": "user_message", "messageId": "mu0", "text": "Turn 0", "at": 0},""" +
          """{"id": "a0", "runId": "r0", "type": "assistant_message", "messageId": "x", "text": "folded words", "at": 1},""" +
          """{"id": "c0", "runId": "r0", "type": "command_execution", "input": "ls", "exitCode": 0, "at": 2},""" +
          """{"id": "f0", "runId": "r0", "type": "assistant_message", "messageId": "mf0", "text": "final words", "at": 3},""" +
          """{"id": "u1", "runId": "r1", "type": "user_message", "messageId": "mu1", "text": "Turn 1", "at": 60},""" +
          """{"id": "a1", "runId": "r1", "type": "assistant_message", "messageId": "x", "text": "visible words", "streaming": true, "at": 61}]}"""
      )
    val presenter = ThreadPresenter(unpresentedPatches = 64)
    fun replies(model: ThreadModel) = model.rows.filterIsInstance<AssistantMessageRow>().map { it.text.toString() }
    assertEquals(listOf("final words", "visible words"), replies(presenter.present(view(state), emptyList(), null, emptyList())), "a0 sits in r0's closed fold")
    if (reopened) {
      presenter.retain()
      presenter.leased(state)
    }
    val folded = state.items["a0"] as TurnItem.AssistantMessage
    state = state.copy(items = state.items.put("a0", folded.copy(text = folded.text.append(" more"))))
    val delta =
      ThreadStreamValue.TextDelta(
        sequence = dev.deepu.fast.core.domain.Seq(100),
        target = DeltaTarget.TurnItem,
        id = "a0",
        mirrorItemId = null,
        offset = folded.text.length,
        chunk = " more",
        occurredAt = Timestamp(2000),
        updatedAt = Timestamp(2000),
        mirrorUpdatedAt = Timestamp(2000),
        done = false,
      )
    presenter.note(delta, state.items)
    val step = presenter.turn(view(state), Changes.Content, allFast = true, inPlace = true, leased = true, emptyList(), null, emptyList())
    val model = (step as? PresentStep.Publish)?.model ?: presenter.present(view(state), emptyList(), null, emptyList())
    assertEquals(listOf("final words", "visible words"), replies(model))
  }

  @Test
  fun aReplySharingItsPromptsIdStreamsIntoTheReplyInPlace() {
    var state = hostFeed(said("u0", "x", 0), replied("a0", "x", 1, streaming = true))
    val presenter = ThreadPresenter(unpresentedPatches = 64)
    val initial = presenter.present(view(state), emptyList(), null, emptyList())
    assertKeysUnique(initial)
    val derives = presenter.derives
    val reply = state.items["a0"] as TurnItem.AssistantMessage
    val text = reply.text.append(" more")
    state = state.copy(items = state.items.put("a0", reply.copy(text = text)))
    val delta =
      ThreadStreamValue.TextDelta(
        sequence = dev.deepu.fast.core.domain.Seq(100),
        target = DeltaTarget.Message,
        id = "x",
        mirrorItemId = dev.deepu.fast.core.ItemId("a0"),
        offset = reply.text.length,
        chunk = " more",
        occurredAt = Timestamp(2000),
        updatedAt = Timestamp(2000),
        mirrorUpdatedAt = Timestamp(2000),
        done = false,
      )
    presenter.note(delta, state.items)
    val model = assertIs<PresentStep.Publish>(presenter.turn(view(state), Changes.Content, allFast = true, inPlace = true, leased = true, emptyList(), null, emptyList())).model
    assertEquals(derives, presenter.derives, "the token patched in place")
    assertEquals("reply a0 more", model.rows.filterIsInstance<AssistantMessageRow>().single().text.toString())
    assertEquals("user u0", model.rows.filterIsInstance<UserMessageRow>().single().text)
    assertKeysUnique(model)
  }

  private fun preparedThread(runs: String, items: String = ""): ThreadState =
    TypedFeed.inline("""{"runs": [$runs], "items": [{"id": "u0", "runId": "r0", "type": "user_message", "messageId": "um-r0", "text": "A", "at": 0}$items]}""").let { it.copy(meta = it.meta.copy(worktreePath = null)) }

  private fun shownOf(state: ThreadState): ThreadModel = ThreadPresenter().present(view(state), emptyList(), PROJ, emptyList())

  private fun setupOf(run: String, items: String = ""): SetupModel? = shownOf(preparedThread(run, items)).setup?.copy(endedAtEpochMs = null)

  private val worktree = """"workspacePreparation": {"type": "worktree", "baseRef": "main"}"""

  private fun preparation(status: String) = """, {"id": "p0", "runId": "r0", "type": "command_execution", "input": "Preparing workspace", "status": "$status", "at": 0}"""

  private fun preparationError(status: String) =
    """, {"id": "e0", "runId": "r0", "type": "error", "status": "$status", "failure": {"class": "unknown", "message": "Couldn't fetch main", "code": "workspace_preparation_failed"}, "at": 1}"""

  @Test
  fun aPreparingRunSaysWhatIsBeingSetUp() {
    val run = RunId("r0")
    assertEquals(SetupModel(run, SetupStage.Preparing, worktree = true), setupOf("""{"id": "r0", "ordinal": 1, "status": "preparing", $worktree}""", preparation("running")))
    assertEquals(SetupModel(run, SetupStage.Preparing, worktree = false), setupOf("""{"id": "r0", "ordinal": 1, "status": "preparing", "workspacePreparation": {"type": "root"}}"""))
    assertEquals(SetupModel(run, SetupStage.Started, worktree = true), setupOf("""{"id": "r0", "ordinal": 1, "status": "running", "startedAt": 5, $worktree}"""))
    assertNull(setupOf("""{"id": "r0", "ordinal": 1, "status": "running", "startedAt": 5}"""))
    assertNull(setupOf("""{"id": "r0", "ordinal": 1, "status": "completed", "startedAt": 5, "completedAt": 9, $worktree}"""))
  }

  @Test
  fun onlyASetupTheHostCanRunAgainOffersIt() {
    val run = RunId("r0")
    val failed = """{"id": "r0", "ordinal": 1, "status": "failed", "completedAt": 9, $worktree}"""
    assertEquals(SetupModel(run, SetupStage.Failed, worktree = true), setupOf(failed, preparation("failed") + preparationError("failed")))
    assertNull(setupOf(failed), "the agent failed, not its setup")
    assertNull(setupOf(failed, preparationError("cancelled")), "an earlier try's error is no longer the run's end")
    val stopped = """{"id": "r0", "ordinal": 1, "status": "interrupted", "completedAt": 9, $worktree}"""
    assertEquals(SetupModel(run, SetupStage.Stopped, worktree = true), setupOf(stopped, preparation("interrupted")))
    assertNull(setupOf("""{"id": "r0", "ordinal": 1, "status": "interrupted", "startedAt": 5, "completedAt": 9, $worktree}""", preparation("interrupted")), "the agent had started")
    assertNull(setupOf("""{"id": "r0", "ordinal": 1, "status": "interrupted", "completedAt": 9, "workspacePreparation": {"type": "root"}}""", preparation("interrupted")))
    assertNull(setupOf("$failed, {\"id\": \"r1\", \"ordinal\": 2, \"status\": \"running\", \"startedAt\": 20}", preparationError("failed")), "a later run is under way")
  }

  @Test
  fun cancellingAQueuedFollowUpKeepsTheFailedSetupsRetry() {
    val run = RunId("r0")
    val failed = """{"id": "r0", "ordinal": 1, "status": "failed", "completedAt": 9, $worktree}"""
    val stopped = """{"id": "r0", "ordinal": 1, "status": "interrupted", "completedAt": 9, $worktree}"""
    fun followUp(cancelledAt: Int) = """{"id": "r1", "ordinal": 2, "status": "cancelled", "completedAt": $cancelledAt}"""
    for (cancelledAt in listOf(5, 12)) {
      val state = preparedThread("$failed, ${followUp(cancelledAt)}", preparationError("failed"))
      for (opened in listOf(state, ModelBlobs.thread.decode(ModelBlobs.thread.encode(state)))) {
        assertEquals(run to SetupStage.Failed, shownOf(opened).setup?.let { it.run to it.stage }, "cancelled at $cancelledAt")
      }
      assertEquals(SetupModel(run, SetupStage.Stopped, worktree = true), setupOf("$stopped, ${followUp(cancelledAt)}", preparation("interrupted")), "cancelled at $cancelledAt")
    }
    val ranLater = """{"id": "r1", "ordinal": 2, "status": "completed", "startedAt": 20, "completedAt": 30}"""
    assertEquals(run, setupOf("$failed, $ranLater", preparationError("failed"))?.run, "without a worktree the host still holds the queue for it")
  }

  @Test
  fun aFailedSetupKeepsItsRetryUntilAMessageSentAfterItHasRun() {
    val failed = """{"id": "r0", "ordinal": 1, "status": "failed", "completedAt": 9, $worktree}"""
    fun retryAfterAMessageSentAt(sentAt: Int): RunId? {
      val followUp = """{"id": "r1", "ordinal": 2, "status": "completed", "requestedAt": $sentAt, "startedAt": 20, "completedAt": 30}"""
      val state = preparedThread("$failed, $followUp", preparationError("failed"))
      return shownOf(state.copy(meta = state.meta.copy(worktreePath = "/w"))).setup?.run
    }
    assertEquals(RunId("r0"), retryAfterAMessageSentAt(5), "it waited behind the first message, which never ran")
    assertNull(retryAfterAMessageSentAt(12), "the thread went on without the first message")
  }

  @Test
  fun anArchivedThreadOffersNoSetupRetry() {
    val state = preparedThread("""{"id": "r0", "ordinal": 1, "status": "failed", "completedAt": 9, $worktree}""", preparationError("failed"))
    assertNull(shownOf(state.copy(meta = state.meta.copy(archivedAt = Timestamp(10)))).setup)
  }

  @Test
  fun theHeaderSaysAWorktreeIsComingOrMissingUntilThereIsOne() {
    fun workspace(runs: String, path: String? = null) = shownOf(preparedThread(runs).let { it.copy(meta = it.meta.copy(worktreePath = path)) }).header.workspace
    val failed = """{"id": "r0", "ordinal": 1, "status": "failed", "completedAt": 9, $worktree}"""
    assertEquals(ThreadWorkspace.WorktreeComing, workspace("""{"id": "r0", "ordinal": 1, "status": "preparing", $worktree}"""))
    assertEquals(ThreadWorkspace.WorktreeMissing, workspace(failed))
    assertEquals(ThreadWorkspace.WorktreeMissing, workspace("""{"id": "r0", "ordinal": 1, "status": "interrupted", "completedAt": 9, $worktree}"""))
    assertEquals(ThreadWorkspace.WorktreeMissing, workspace("""$failed, {"id": "r1", "ordinal": 2, "status": "cancelled", "completedAt": 12}"""))
    assertEquals(ThreadWorkspace.Checkout, workspace("""$failed, {"id": "r1", "ordinal": 2, "status": "completed", "startedAt": 20, "completedAt": 30}"""))
    assertEquals(ThreadWorkspace.Checkout, workspace("""{"id": "r0", "ordinal": 1, "status": "preparing", "workspacePreparation": {"type": "root"}}"""))
    assertEquals(ThreadWorkspace.Worktree, workspace(failed, path = "/w"))
  }

  @Test
  fun liveReasoningDeltaInsideWorkGroupPreservesHeadlineOnFastPatch() {
    var state =
      TypedFeed.inline(
        """{"runs": [{"id": "r0", "ordinal": 1, "status": "running", "startedAt": 0}], "items": [""" +
          """{"id": "u0", "runId": "r0", "type": "user_message", "messageId": "m0", "text": "Fix it", "at": 0},""" +
          """{"id": "c0", "runId": "r0", "type": "command_execution", "input": "git diff", "status": "completed", "exitCode": 0, "at": 1},""" +
          """{"id": "t0", "runId": "r0", "type": "reasoning", "status": "running", "text": "", "at": 2}]}""",
      )
    val presenter = ThreadPresenter(unpresentedPatches = 64)
    presenter.present(view(state), emptyList(), null, emptyList())
    val reasoning = state.items["t0"] as TurnItem.Reasoning
    val nextText = TextChunks.of("**Fixing sticky scroll**\n\nTracing layoutInfo")
    state = state.copy(items = state.items.put("t0", reasoning.copy(text = nextText)))
    val delta =
      ThreadStreamValue.TextDelta(
        sequence = dev.deepu.fast.core.domain.Seq(10),
        target = DeltaTarget.TurnItem,
        id = "t0",
        mirrorItemId = null,
        offset = 0,
        chunk = nextText.toString(),
        occurredAt = Timestamp(100),
        updatedAt = Timestamp(100),
        mirrorUpdatedAt = Timestamp(100),
        done = false,
      )
    presenter.note(delta, state.items)
    val patched = assertIs<PresentStep.Publish>(presenter.turn(view(state), Changes.Content, allFast = true, inPlace = true, leased = true, emptyList(), null, emptyList())).model
    val group = patched.rows.filterIsInstance<WorkGroupRow>().single()
    assertEquals(FeedLabel.Said("Fixing sticky scroll"), group.summary)
  }

  @Test
  fun activelySendingUserMessageEmitsLiveThinkingPlaceholderBeforeServerRunAck() {
    val presenter = ThreadPresenter()
    val settled = turns(1)
    presenter.submitting(OperationId("op-1"), MessageShown(MessageId("m-new"), "Stream please", emptyList(), SendMode.Auto, 100))
    val sendingModel = presenter.present(view(settled), emptyList(), null, emptyList())
    val lastTwo = sendingModel.rows.takeLast(2)
    assertIs<UserMessageRow>(lastTwo[0])
    assertEquals("m-new", lastTwo[0].key)
    val thinking = assertIs<ReasoningRow>(lastTwo[1])
    assertEquals(dev.deepu.fast.core.present.derive.FeedDeriver.LIVE_ACTIVITY_ROW_KEY, thinking.key)
    assertTrue(thinking.streaming)

    val live = turns(1, liveLast = true)
    val withActiveRun = presenter.present(view(live), emptyList(), null, emptyList())
    assertEquals(1, withActiveRun.rows.count { it.key == dev.deepu.fast.core.present.derive.FeedDeriver.LIVE_ACTIVITY_ROW_KEY })
  }
}
