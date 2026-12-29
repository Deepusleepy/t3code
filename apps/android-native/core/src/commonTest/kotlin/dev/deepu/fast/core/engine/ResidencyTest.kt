package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Attempt
import dev.deepu.fast.core.domain.AttemptStatus
import dev.deepu.fast.core.domain.DeltaTarget
import dev.deepu.fast.core.domain.EventMeta
import dev.deepu.fast.core.domain.Gap
import dev.deepu.fast.core.domain.HistoryPage
import dev.deepu.fast.core.domain.ItemRef
import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.Lineage
import dev.deepu.fast.core.domain.LineageKind
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.Message
import dev.deepu.fast.core.domain.Omission
import dev.deepu.fast.core.domain.Page
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RequestStatus
import dev.deepu.fast.core.domain.ResponseCapability
import dev.deepu.fast.core.domain.RuntimeRequest
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.Subagent
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.ThreadEvent
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.domain.Timeline
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.domain.Visibility
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.reduce.ThreadReducer
import dev.deepu.fast.core.reduce.ThreadReduction
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.assertSameThread
import dev.deepu.fast.core.testing.decodePage
import dev.deepu.fast.core.testing.decodeSnapshot
import dev.deepu.fast.core.testing.decodeThread
import dev.deepu.fast.core.testing.reduced
import dev.deepu.fast.core.testing.replacing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class ResidencyTest {
  private val trace = Golden.json("trace/window")
  private val window = decodeSnapshot(trace.getValue("snapshot").toString())
  private val cursor = assertNotNull(window.timeline.olderCursor)

  private fun pageBody(asked: String): JsonObject =
    (trace.getValue("steps") as JsonArray).firstNotNullOf { step ->
      ((step as JsonObject)["history"] as? JsonObject)?.takeIf { (it.getValue("cursor") as JsonPrimitive).content == asked }?.getValue("page") as? JsonObject
    }

  private fun merged(state: ThreadState, reply: HistoryPage): ThreadState =
    Residency.pinUnreplayable(assertIs<ThreadReduction.Applied>(ThreadReducer.mergeHistory(state, reply, cursor)).state, reply, cursor)

  private fun rows(state: ThreadState): List<String> = state.timeline.refs().map { it.item.value }

  private fun entries(body: JsonObject): List<JsonObject> = (body.getValue("items") as JsonArray).map { it as JsonObject }

  private fun JsonObject.with(entries: List<JsonObject>): JsonObject = JsonObject(this + ("items" to JsonArray(entries)))

  private fun assertExact(expected: ThreadState, actual: ThreadState) {
    assertEquals(expected, actual)
    assertEquals(HeapCost.stateBytes(expected), HeapCost.stateBytes(actual))
    assertEquals(ModelBlobs.thread.encode(expected), ModelBlobs.thread.encode(actual))
  }

  @Test
  fun mixedHistoryStopsAtTheFirstPageWithinBudgetAndCanBeReplayedInOrder() {
    val base = decodeSnapshot(Golden.wire("dialect/thread-plain"))
    val kinds = listOf("user_message", "assistant_message", "command_execution", "file_change", "subagent", "reasoning", "dynamic_tool", "checkpoint")
    val agent = assertNotNull(base.deps.subagents["sa1"])
    val replies = List(75) { page ->
      val messages = ArrayList<Message>()
      val agents = ArrayList<Subagent>()
      val items = LinkedHashMap<String, TurnItem>()
      val rows = List(200) { offset ->
        val n = page * 200 + offset
        val template = assertNotNull(base.items["i-${kinds[n % kinds.size]}"])
        val header = template.header.copy(id = ItemId("item-$n"), ordinal = n.toLong())
        val id = MessageId("message-$n")
        items[header.id.value] =
          when (template) {
            is TurnItem.UserMessage -> {
              messages += assertNotNull(base.messages[template.messageId.value]).copy(id = id)
              template.copy(header = header, messageId = id)
            }
            is TurnItem.AssistantMessage -> {
              messages += assertNotNull(base.messages[template.messageId.value]).copy(id = id, text = template.text)
              template.copy(header = header, messageId = id)
            }
            is TurnItem.Subagent -> {
              agents += agent.copy(id = "agent-$n")
              template.copy(header = header, subagentId = agents.last().id)
            }
            else -> template.withHeader(header)
          }
        ItemRef(base.meta.id, header.id, Visibility.Local, header.ordinal)
      }
      HistoryPage(rows, items, emptyMap(), messages, agents, "older-$page")
    }

    fun held(from: Int): ThreadState {
      val history = replies.drop(from)
      val pages = history.mapIndexed { i, reply -> Page(if (i == history.lastIndex) null else "older-${from + i + 1}", reply.rows) }
      val records = history.asReversed()
      return base.copy(
        items = RecordMap.owning(records.flatMap { it.items.values }.associateBy { it.header.id.value }),
        messages = RecordMap.owning(records.flatMap { it.messages }.associateBy { it.id.value }),
        deps = base.deps.copy(inherited = RecordMap.empty(), subagents = RecordMap.owning(records.flatMap { it.subagents }.associateBy { it.id })),
        timeline = Timeline("older-$from", LoadState.Idle, pages, null),
      )
    }

    val all = held(0)
    val allBefore = ModelBlobs.thread.encode(all)
    assertNull(Residency.dropFarPages(all, HeapCost.stateBytes(all)))
    val expected = held(68)
    val budget = HeapCost.stateBytes(expected)
    val trimmed = assertNotNull(Residency.dropFarPages(all, budget))
    assertExact(expected, trimmed)
    assertEquals(allBefore, ModelBlobs.thread.encode(all))
    assertExact(held(69), assertNotNull(Residency.dropFarPages(all, budget - 1)))
    assertExact(held(74), assertNotNull(Residency.dropFarPages(all, 0)))
    val older = replies.first()
    val previous = held(1)
    val duplicate =
      older.copy(
        rows = older.rows + older.rows.first(),
        messages = older.messages + older.messages.first().copy(complete = false),
        subagents = older.subagents + older.subagents.first().copy(title = "ignored"),
      )
    val replayed = assertIs<ThreadReduction.Applied>(ThreadReducer.mergeHistory(previous, duplicate, "older-1")).state
    assertExact(all, replayed)
    assertSame(previous.timeline.pages.first(), replayed.timeline.pages[1])
    val overlapping = older.copy(rows = older.rows + previous.timeline.pages.first().refs.first().copy(ordinal = -1))
    assertExact(all, assertIs<ThreadReduction.Applied>(ThreadReducer.mergeHistory(previous, overlapping, "older-1")).state)
    val gap = Gap("gap", older.rows.first(), older.rows.last(), LoadState.Loading)
    val pinned = all.timeline.pages.toMutableList().apply { this[68] = this[68].copy(cursor = null) }
    val gapped = all.copy(timeline = Timeline(null, LoadState.Loading, pinned, gap))
    assertExact(expected.copy(timeline = expected.timeline.copy(pages = pinned.drop(68), gap = gap)), assertNotNull(Residency.dropFarPages(gapped, 0)))
    for (rows in listOf(0, 80, 201)) {
      val flat = all.copy(timeline = all.timeline.copy(pages = listOf(Page(null, all.timeline.refs().takeLast(rows)))))
      assertExact(Residency.paintTail(flat, rows), Residency.paintTail(all, rows))
    }

    val reasoningTemplate = assertIs<TurnItem.Reasoning>(base.items["i-reasoning"])
    val tailItem =
      reasoningTemplate.copy(
        header = reasoningTemplate.header.copy(id = ItemId("item-tail"), ordinal = 20_000L, status = ItemStatus.Running),
        text = TextChunks.of("start"),
        streaming = true,
      )
    val tailEvent = ThreadStreamValue.Event(Seq(all.cursor.value + 1), ThreadEvent.ItemUpdated(EventMeta(all.meta.id, all.activityAt, cleanup = false), tailItem, Omission.None))
    val withTail = replayed.reduced(tailEvent, all.meta.id)
    assertSame(replayed.timeline.pages.first(), withTail.timeline.pages.first())
    assertEquals(ItemId("item-tail"), withTail.timeline.pages.last().refs.last().item)
    val tailDelta =
      ThreadStreamValue.TextDelta(
        sequence = Seq(withTail.cursor.value + 1),
        target = DeltaTarget.TurnItem,
        id = "item-tail",
        mirrorItemId = null,
        offset = 5,
        chunk = "-more",
        occurredAt = all.activityAt,
        updatedAt = all.activityAt,
        mirrorUpdatedAt = all.activityAt,
        done = false,
      )
    val afterDelta = withTail.reduced(tailDelta, all.meta.id)
    assertSame(withTail.timeline, afterDelta.timeline)
    assertEquals("start-more", assertIs<TurnItem.Reasoning>(afterDelta.items["item-tail"]).text.toString())
    val flatAfterDelta = afterDelta.copy(timeline = afterDelta.timeline.copy(pages = listOf(Page(null, afterDelta.timeline.refs().takeLast(80)))))
    assertExact(Residency.paintTail(flatAfterDelta, 80), Residency.paintTail(afterDelta, 80))
  }

  @Test
  fun droppingAMessageCountsItsTextAgainWhenAnInheritedRowStillSharesIt() {
    val whole = merged(window, decodePage(pageBody(cursor).toString()))
    val user = assertIs<TurnItem.UserMessage>(whole.items["i-old-user"])
    val shared = user.copy(header = user.header.copy(id = ItemId("ancestor")))
    val ancestor = ItemRef(ThreadId("parent"), shared.header.id, Visibility.Inherited, shared.header.ordinal)
    val pages = whole.timeline.pages
    val state =
      whole.copy(
        messages = whole.messages.put(user.messageId.value, assertNotNull(whole.messages[user.messageId.value]).copy(text = TextChunks.of(user.text))),
        deps = whole.deps.copy(inherited = whole.deps.inherited.put("ancestor", shared)),
        timeline = whole.timeline.copy(pages = listOf(pages.first(), Page("parent-page", listOf(ancestor)), pages.last())),
      )
    val one =
      state.copy(
        items = state.items.removeAll(setOf("i-old-user", "i-old-command", "i-old-agent")),
        messages = state.messages.remove(user.messageId.value),
        deps = state.deps.copy(inherited = state.deps.inherited.remove("i-parent"), subagents = state.deps.subagents.remove(assertIs<TurnItem.Subagent>(state.items["i-old-agent"]).subagentId)),
        timeline = Timeline(cursor, LoadState.Idle, state.timeline.pages.drop(1), state.timeline.gap),
      )
    val two = one.copy(deps = one.deps.copy(inherited = one.deps.inherited.remove("ancestor")), timeline = one.timeline.copy(olderCursor = "parent-page", pages = pages.takeLast(1)))
    assertExact(one, assertNotNull(Residency.dropFarPages(state, HeapCost.stateBytes(one))))
    assertExact(two, assertNotNull(Residency.dropFarPages(state, HeapCost.stateBytes(one) - 1)))

    val base = decodeSnapshot(Golden.wire("dialect/thread-plain"))
    val assistant = assertIs<TurnItem.AssistantMessage>(base.items["i-assistant_message"])
    val sharedText = TextChunks.of("shared assistant payload ".repeat(20))
    val sharedMsg = assertNotNull(base.messages[assistant.messageId.value]).copy(id = MessageId("m-shared"), text = sharedText)
    val firstAssistant = assistant.copy(header = assistant.header.copy(id = ItemId("a-1"), ordinal = 1L), messageId = sharedMsg.id, text = sharedText)
    val secondAssistant = assistant.copy(header = assistant.header.copy(id = ItemId("a-2"), ordinal = 2L), messageId = sharedMsg.id, text = sharedText)
    val sharedState =
      base.copy(
        items = base.items.put("a-1", firstAssistant).put("a-2", secondAssistant),
        messages = base.messages.put(sharedMsg.id.value, sharedMsg),
        timeline = Timeline("c-0", LoadState.Idle, listOf(
          Page("c-1", listOf(ItemRef(base.meta.id, firstAssistant.header.id, Visibility.Local, 1L))),
          Page("c-2", listOf(ItemRef(base.meta.id, secondAssistant.header.id, Visibility.Local, 2L))),
          base.timeline.pages.last(),
        ), null),
      )
    val afterOne =
      sharedState.copy(
        items = sharedState.items.remove("a-1"),
        messages = sharedState.messages.remove(sharedMsg.id.value),
        timeline = Timeline("c-1", LoadState.Idle, sharedState.timeline.pages.drop(1), null),
      )
    val afterTwo =
      afterOne.copy(
        items = afterOne.items.remove("a-2"),
        timeline = Timeline("c-2", LoadState.Idle, sharedState.timeline.pages.drop(2), null),
      )
    assertExact(afterOne, assertNotNull(Residency.dropFarPages(sharedState, HeapCost.stateBytes(afterOne))))
    assertExact(afterTwo, assertNotNull(Residency.dropFarPages(sharedState, HeapCost.stateBytes(afterOne) - 1)))
  }

  @Test
  fun evictionWithDirtyRecentRecordMapsMatchesFreshBuild() {
    val whole = merged(window, decodePage(pageBody(cursor).toString()))
    val oldUser = assertIs<TurnItem.UserMessage>(whole.items["i-old-user"])
    val oldCmd = assertIs<TurnItem.CommandExecution>(whole.items["i-old-command"])
    val oldSubagentItem = assertIs<TurnItem.Subagent>(whole.items["i-old-agent"])
    val oldMsg = assertNotNull(whole.messages[oldUser.messageId.value])
    val oldSubagent = assertNotNull(whole.deps.subagents[oldSubagentItem.subagentId])
    val oldInherited = assertNotNull(whole.deps.inherited["i-parent"])
    val dirty =
      whole.copy(
        items = whole.items.put(oldCmd.header.id.value, oldCmd.copy(input = "updated-cmd")).put("i-extra-live", oldCmd.withHeader(oldCmd.header.copy(id = ItemId("i-extra-live"), ordinal = 999L))),
        messages = whole.messages.put(oldMsg.id.value, oldMsg.copy(complete = false)).put("m-extra-live", oldMsg.copy(id = MessageId("m-extra-live"))),
        deps =
          whole.deps.copy(
            subagents = whole.deps.subagents.put(oldSubagent.id, oldSubagent.copy(title = "updated")).put("sa-extra-live", oldSubagent.copy(id = "sa-extra-live")),
            inherited = whole.deps.inherited.put("i-parent", oldInherited.withHeader(oldInherited.header.copy(title = "updated"))).put("i-parent-keep", oldInherited.withHeader(oldInherited.header.copy(id = ItemId("i-parent-keep")))),
          ),
      )
    val beforeBlob = ModelBlobs.thread.encode(dirty)
    val expected =
      dirty.copy(
        items = dirty.items.removeAll(setOf("i-old-user", "i-old-command", "i-old-agent")),
        messages = dirty.messages.remove(oldMsg.id.value),
        deps = dirty.deps.copy(subagents = dirty.deps.subagents.remove(oldSubagent.id), inherited = dirty.deps.inherited.remove("i-parent")),
        timeline = Timeline(cursor, LoadState.Idle, dirty.timeline.pages.drop(1), dirty.timeline.gap),
      )
    val dropped = assertNotNull(Residency.dropFarPages(dirty, 0L))
    assertExact(expected, dropped)
    assertEquals(beforeBlob, ModelBlobs.thread.encode(dirty))
  }

  @Test
  fun forkedAndGappedHistoryPrependPreservesRowOrderAndPageSharingAndHandlesDanglingAndEmptyPages() {
    val base = decodeSnapshot(Golden.wire("dialect/thread-plain"))
    val template = assertNotNull(base.items["i-command_execution"])
    val parent = ThreadId("parent-thread")
    val anchor = template.withHeader(template.header.copy(id = ItemId("inh-anchor"), ordinal = 1L))
    val anchorRef = ItemRef(parent, anchor.header.id, Visibility.Inherited, 1L)
    val gap = Gap("gap-1", anchorRef, base.timeline.pages.first().refs.first(), LoadState.Idle)
    val forked =
      base.copy(
        meta = base.meta.copy(lineage = Lineage(parent, parent, LineageKind.Subagent)),
        deps = base.deps.copy(inherited = RecordMap.empty<TurnItem>().put(anchor.header.id.value, anchor)),
        timeline = Timeline("c-fork", LoadState.Idle, listOf(Page("c-prev", listOf(anchorRef)), base.timeline.pages.last()), gap),
      )
    val batchCount = RecordMap.FOLD_NEW_AT + 10
    val inheritedItems = LinkedHashMap<String, TurnItem>(batchCount)
    val inheritedRows = ArrayList<ItemRef>(batchCount + 2)
    for (i in 0 until batchCount) {
      val item = template.withHeader(template.header.copy(id = ItemId("inh-$i"), ordinal = (10 + i).toLong()))
      inheritedItems[item.header.id.value] = item
      inheritedRows.add(ItemRef(parent, item.header.id, Visibility.Inherited, item.header.ordinal))
    }
    inheritedRows.add(inheritedRows.first())
    inheritedRows.add(ItemRef(ThreadId("other-parent"), ItemId("inh-0"), Visibility.Inherited, 10L))
    val reply = HistoryPage(inheritedRows, emptyMap(), inheritedItems, emptyList(), emptyList(), "c-older")
    val mergedFork = assertIs<ThreadReduction.Applied>(ThreadReducer.mergeHistory(forked, reply, "c-fork")).state
    assertSame(forked.timeline.pages[0], mergedFork.timeline.pages[1])
    assertSame(forked.timeline.pages[1], mergedFork.timeline.pages[2])
    assertEquals(gap, mergedFork.timeline.gap)
    assertEquals(batchCount + 1, mergedFork.timeline.pages[0].refs.size)
    assertEquals(batchCount + 1, mergedFork.deps.inherited.size)
    assertEquals((0 until batchCount).map { "inh-$it" } + "inh-0", mergedFork.timeline.pages[0].refs.map { it.item.value })

    val danglingRef = ItemRef(base.meta.id, ItemId("i-dangling"), Visibility.Local, 5L)
    val danglingItem = template.withHeader(template.header.copy(id = ItemId("i-dangling"), ordinal = 5L))
    val withDangling =
      base.copy(
        timeline = Timeline("c-d", LoadState.Idle, listOf(Page(null, listOf(danglingRef) + base.timeline.pages.last().refs)), null),
      )
    val danglingReply = HistoryPage(listOf(danglingRef), mapOf("i-dangling" to danglingItem), emptyMap(), emptyList(), emptyList(), null)
    val mergedDangling = assertIs<ThreadReduction.Applied>(ThreadReducer.mergeHistory(withDangling, danglingReply, "c-d")).state
    assertEquals(1, mergedDangling.timeline.refs().count { it.item.value == "i-dangling" })

    val withEmpty =
      base.copy(
        timeline = Timeline("c-e", LoadState.Idle, listOf(Page("c-empty", emptyList()), base.timeline.pages.last()), null),
      )
    val emptyReply = HistoryPage(emptyList(), emptyMap(), emptyMap(), emptyList(), emptyList(), "c-e2")
    val afterEmpty = assertIs<ThreadReduction.Applied>(ThreadReducer.mergeHistory(withEmpty, emptyReply, "c-e")).state
    assertSame(withEmpty.timeline.pages, afterEmpty.timeline.pages)
    val nonEmptyItem = template.withHeader(template.header.copy(id = ItemId("i-fresh"), ordinal = 3L))
    val nonEmptyRef = ItemRef(base.meta.id, nonEmptyItem.header.id, Visibility.Local, 3L)
    val afterNonEmpty =
      assertIs<ThreadReduction.Applied>(
        ThreadReducer.mergeHistory(withEmpty, HistoryPage(listOf(nonEmptyRef), mapOf("i-fresh" to nonEmptyItem), emptyMap(), emptyList(), emptyList(), null), "c-e"),
      ).state
    assertEquals(2, afterNonEmpty.timeline.pages.size)
    assertEquals(listOf("c-e", null), afterNonEmpty.timeline.pages.map { it.cursor })
  }

  @Test
  fun ownershipRoutesForeignLocalAndOwnNonLocalRowsToInheritedAcrossMergeEvictionAndPaintTail() {
    val base = decodeSnapshot(Golden.wire("dialect/thread-plain"))
    val user = assertIs<TurnItem.UserMessage>(base.items["i-user_message"])
    val foreignUser = user.copy(header = user.header.copy(id = ItemId("i-foreign-local"), ordinal = 1L), messageId = MessageId("m-foreign-only"))
    val foreignLocalRef = ItemRef(ThreadId("other-thread"), foreignUser.header.id, Visibility.Local, 1L)
    val pendingId = RuntimeRequestId("rq-synthetic")
    val syntheticApproval =
      TurnItem.ApprovalRequest(
        header = user.header.copy(id = ItemId("i-own-synthetic"), ordinal = 2L),
        requestId = pendingId,
        requestKind = RequestKind.Command,
        prompt = "Proceed?",
        reason = null,
        appName = null,
        options = null,
      )
    val ownSyntheticRef = ItemRef(base.meta.id, syntheticApproval.header.id, Visibility.Synthetic, 2L)
    val withPending =
      base.copy(
        requests =
          base.requests.put(
            pendingId.value,
            RuntimeRequest(pendingId, RequestKind.Command, RequestStatus.Pending, ResponseCapability.NotResumable, null, base.activityAt),
          ),
        timeline = Timeline("c-own", LoadState.Idle, base.timeline.pages, null),
      )
    val page =
      HistoryPage(
        rows = listOf(foreignLocalRef, ownSyntheticRef),
        items = mapOf(foreignUser.header.id.value to foreignUser, syntheticApproval.header.id.value to syntheticApproval),
        inherited = mapOf(foreignUser.header.id.value to foreignUser, syntheticApproval.header.id.value to syntheticApproval),
        messages = emptyList(),
        subagents = emptyList(),
        nextCursor = null,
      )
    val mergedState = assertIs<ThreadReduction.Applied>(ThreadReducer.mergeHistory(withPending, page, "c-own")).state
    assertNull(mergedState.items["i-foreign-local"])
    assertNull(mergedState.items["i-own-synthetic"])
    assertNull(mergedState.messages["m-foreign-only"])
    assertEquals(foreignUser, mergedState.deps.inherited["i-foreign-local"])
    assertEquals(syntheticApproval, mergedState.deps.inherited["i-own-synthetic"])

    val tailCount = mergedState.timeline.refs().size
    val tail = Residency.paintTail(mergedState, rows = tailCount)
    assertNull(tail.items["i-foreign-local"])
    assertNull(tail.items["i-own-synthetic"])
    assertEquals(foreignUser, tail.deps.inherited["i-foreign-local"])
    assertEquals(syntheticApproval, tail.deps.inherited["i-own-synthetic"])

    val dropped = assertNotNull(Residency.dropFarPages(mergedState, 0L))
    assertNull(dropped.deps.inherited["i-foreign-local"])
    assertNull(dropped.deps.inherited["i-own-synthetic"])
    assertEquals(withPending.items, dropped.items)
    assertEquals(withPending.messages, dropped.messages)
    assertEquals(withPending.timeline.copy(olderCursor = "c-own", olderLoad = LoadState.Idle), dropped.timeline)
  }

  @Test
  fun aWindowWithNoFetchedHistoryGivesNothingUp() {
    assertFalse(Residency.holdsHistory(window))
    assertNull(Residency.dropFarPages(window, 0L))
  }

  @Test
  fun aFetchedPageIsDroppedWholeBackToItsCursorAndAskingThatCursorAgainRestoresTheSameThread() {
    val reply = decodePage(pageBody(cursor).toString())
    val whole = merged(window, reply)
    assertTrue(Residency.holdsHistory(whole))
    assertEquals(cursor, whole.timeline.pages[0].cursor)
    val dropped = assertNotNull(Residency.dropFarPages(whole, 0L))
    assertEquals(cursor, dropped.timeline.olderCursor)
    assertEquals(1, dropped.timeline.pages.size)
    assertEquals(rows(whole).drop(whole.timeline.pages[0].refs.size), rows(dropped))
    assertNull(dropped.items["i-old-user"])
    assertNull(dropped.messages["m-old"])
    assertNull(dropped.deps.inherited["i-parent"])
    assertEquals(whole.cursor, dropped.cursor)
    val again = merged(dropped, decodePage(pageBody(cursor).toString()))
    assertSameThread(whole, again)
    assertEquals(whole.timeline, again.timeline)
    assertEquals(whole.deps.inherited["i-parent"], again.deps.inherited["i-parent"])
  }

  @Test
  fun aPageFiledWithARowItsReplyNeverCarriedGivesUpItsCursorAndIsNeverDropped() {
    val held = window.timeline.refs()
    assertEquals("i-parent", held[0].item.value)
    val plain = pageBody("stale-cursor")
    val carried = entries(plain).drop(1)
    val overlap = WireJsonObject(carried.last().toString().replace("i-old-command", held[1].item.value).replace("\"position\":3", "\"position\":4"))
    val reply = decodePage(plain.with(carried + overlap).toString())
    val unpinned = assertIs<ThreadReduction.Applied>(ThreadReducer.mergeHistory(window, reply, cursor)).state
    assertEquals(listOf("i-parent", "i-old-user", "i-old-agent", "i-old-command"), unpinned.timeline.pages[0].refs.map { it.item.value })
    assertNull(assertNotNull(Residency.dropFarPages(unpinned, 0L)).deps.inherited["i-parent"])
    val pinned = Residency.pinUnreplayable(unpinned, reply, cursor)
    assertNull(pinned.timeline.pages[0].cursor)
    assertEquals(unpinned.timeline.pages[0].refs, pinned.timeline.pages[0].refs)
    assertEquals(unpinned.timeline.pages.drop(1), pinned.timeline.pages.drop(1))
    assertSameThread(unpinned, pinned)
    assertNull(Residency.dropFarPages(pinned, 0L))
    assertNotNull(pinned.deps.inherited["i-parent"])
  }

  @Test
  fun aPageWhoseReplyCarriedEveryRowKeepsItsCursor() {
    val reply = decodePage(pageBody(cursor).toString())
    val unpinned = assertIs<ThreadReduction.Applied>(ThreadReducer.mergeHistory(window, reply, cursor)).state
    assertSame(unpinned, Residency.pinUnreplayable(unpinned, reply, cursor))
    assertSame(window, Residency.pinUnreplayable(window, reply, cursor))
  }

  @Test
  fun aPageThatShowsARequestStillWaitingForTheUserIsKeptUntilTheRequestIsClosed() {
    val lifecycle = (Golden.json("trace/lifecycle").getValue("steps") as JsonArray).map { (it as JsonObject).getValue("value") as JsonObject }
    fun lifecycleEvent(sequence: Long) = lifecycle.first { (it.getValue("sequence") as JsonPrimitive).content.toLong() == sequence }
    val card = ((lifecycleEvent(52).getValue("event") as JsonObject).getValue("payload") as JsonObject).replacing("id", value = "i-old-approval").replacing("requestId", value = "rq-old")
    val plain = pageBody("stale-cursor")
    val last = entries(plain).last()
    val asking = JsonObject(last + ("sourceItemId" to JsonPrimitive("i-old-approval")) + ("item" to card))
    val reply = decodePage(plain.with(entries(plain).dropLast(1) + asking).toString())
    fun request(status: String, sequence: Long) =
      JsonObject(lifecycleEvent(113).replacing("event", "payload", "id", value = "rq-old").replacing("event", "payload", "status", value = status) + ("sequence" to JsonPrimitive(sequence)))
    val waiting = merged(window.reduced(decodeThread(request("pending", 91).toString())), reply)
    assertTrue("i-old-approval" in rows(waiting))
    assertNull(Residency.dropFarPages(waiting, 0L))
    val first = waiting.timeline.pages.first()
    val split = listOf(Page("before-card", first.refs.take(1)), Page(cursor, first.refs.drop(1))) + waiting.timeline.pages.drop(1)
    val batched = waiting.copy(timeline = waiting.timeline.copy(pages = split))
    val expected = waiting.copy(
      deps = waiting.deps.copy(inherited = waiting.deps.inherited.remove(first.refs.first().item.value)),
      timeline = waiting.timeline.copy(olderCursor = "before-card", pages = split.drop(1)),
    )
    assertExact(expected, assertNotNull(Residency.dropFarPages(batched, 0L)))
    val closed = waiting.reduced(decodeThread(request("resolved", 92).toString()))
    assertFalse("i-old-approval" in rows(assertNotNull(Residency.dropFarPages(closed, 0L))))
  }

  @Test
  fun thePaintTailShowsTheLastRowsWithOnlyTheirRecordsAndClaimsNoOlderHistory() {
    val whole = merged(window, decodePage(pageBody(cursor).toString()))
    val tail = Residency.paintTail(whole, rows = 3)
    assertEquals(rows(whole).takeLast(3), rows(tail))
    assertNull(tail.timeline.olderCursor)
    assertEquals(3, tail.items.size + tail.deps.inherited.size)
    assertNull(tail.messages["m-old"])
    assertEquals(whole.meta, tail.meta)
    assertEquals(whole.cursor, tail.cursor)
    val short = decodeSnapshot(Golden.json("trace/lifecycle").getValue("snapshot").toString())
    assertSame(short, Residency.paintTail(short))
  }

  @Test
  fun thePaintTailDropsHistoricalRunsAttemptsCheckpointsAndPlans() {
    val withHistory =
      window.copy(
        deps =
          window.deps.copy(
            attempts = window.deps.attempts.put("a-old", Attempt("a-old", RunId("r-old"), "n1", AttemptStatus.Completed)),
            checkpoints = window.deps.checkpoints.put("c-old", dev.deepu.fast.core.domain.Checkpoint("c-old", emptyList(), null)),
          )
      )
    val tail = Residency.paintTail(withHistory, rows = 3)
    assertTrue(tail.deps.attempts.isEmpty)
    assertTrue(tail.deps.checkpoints.isEmpty)
    assertTrue(tail.deps.plans.isEmpty)
  }

  @Test
  fun aPageDroppedAndAskedForAgainStillHidesWhatASupersededAttemptOfItsRunSendsLater() {
    val lifecycle = (Golden.json("trace/lifecycle").getValue("steps") as JsonArray).map { (it as JsonObject).getValue("value") as JsonObject }
    val farRun = RunId("r-far")
    val superseded = Attempt("attempt-far", farRun, "n1", AttemptStatus.Superseded)
    val known = window.copy(deps = window.deps.copy(attempts = window.deps.attempts.put(superseded.id, superseded)))
    val page = decodePage(pageBody(cursor).toString())
    val far = page.items.getValue("i-old-user")
    val reply = page.copy(items = page.items + ("i-old-user" to far.withHeader(far.header.copy(runId = farRun))))
    val whole = merged(known, reply)
    val reloaded = merged(assertNotNull(Residency.dropFarPages(whole, 0L)), reply)
    assertEquals(whole.timeline, reloaded.timeline)
    val late =
      lifecycle.first { (it.getValue("sequence") as JsonPrimitive).content == "55" }
        .replacing("event", "payload", "runId", value = farRun.value)
        .replacing("event", "payload", "id", value = "i-late-result")
        .replacing("sequence", value = 126)
    val expected = whole.reduced(decodeThread(late.toString()))
    val actual = reloaded.reduced(decodeThread(late.toString()))
    assertFalse("i-late-result" in rows(expected))
    assertEquals(rows(expected), rows(actual))
  }

  private fun WireJsonObject(text: String): JsonObject = dev.deepu.fast.core.net.WireJson.parseToJsonElement(text) as JsonObject
}
