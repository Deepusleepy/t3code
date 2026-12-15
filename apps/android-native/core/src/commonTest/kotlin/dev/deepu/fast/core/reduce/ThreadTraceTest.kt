package dev.deepu.fast.core.reduce

import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.RequestStatus
import dev.deepu.fast.core.domain.ResponseCapability
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.assertSameThread
import dev.deepu.fast.core.testing.decodePage
import dev.deepu.fast.core.testing.decodeSnapshot
import dev.deepu.fast.core.testing.decodeThread
import dev.deepu.fast.core.testing.reduced
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Each trace fixture records, after every step, what the reference client shows with every deduped
 * body restored, and ends in the snapshot its reducer produced. The model must match both, step by step.
 */
class ThreadTraceTest {
  @Test fun everyItemTypeAStreamedReplyThenEveryEventEndingInDeletion() = replay("lifecycle")

  @Test fun boundedWindowWithLiveUpdates() = replay("window-live")

  @Test fun boundedWindowThenAnOlderPage() = replay("window")

  private fun replay(name: String) {
    val trace = Golden.json("trace/$name")
    var state: ThreadState = decodeSnapshot(trace.getValue("snapshot").toString())
    val expected = trace.getValue("digest").jsonObject.mapValuesTo(LinkedHashMap()) { LinkedHashMap(it.value.jsonObject) }
    assertShows(expected, state, "$name snapshot")
    var staleFills = 0
    for ((index, step) in (trace.getValue("steps") as JsonArray).withIndex()) {
      val history = (step as JsonObject)["history"]?.jsonObject
      if (history == null) {
        state = state.reduced(decodeThread(step.getValue("value").toString()))
      } else {
        val cursor = history.getValue("cursor").jsonPrimitive.content
        when (val merged = ThreadReducer.mergeHistory(state, decodePage(history.getValue("page").toString()), cursor)) {
          is ThreadReduction.Applied -> state = merged.state
          is ThreadReduction.Rejected -> {
            assertEquals(Rejection.StaleFill(cursor), merged.reason)
            staleFills += 1
          }
          ThreadReduction.Unchanged -> Unit
        }
      }
      for ((section, changes) in step.getValue("digest").jsonObject) expected.getOrPut(section) { LinkedHashMap() }.putAll(changes.jsonObject)
      for ((section, keys) in step["removed"]?.jsonObject.orEmpty()) for (key in keys as JsonArray) expected.getValue(section).remove(key.jsonPrimitive.content)
      assertShows(expected, state, "$name step $index")
    }
    assertSameThread(decodeSnapshot(trace.getValue("expected").toString()), state, name)
    assertEquals(state.timeline.olderCursor != null, state.timeline.isPartial, "$name ends partial only while older history remains")
    if (name == "window") assertEquals(1, staleFills)
    assertTrue(state.cursor.isKnown)
    assertIs<ThreadReduction.Applied>(ThreadReducer.reduce(null, decodeThread(trace.getValue("expected").toString()), T1))
  }

  private fun assertShows(expected: Map<String, Map<String, JsonElement>>, state: ThreadState, step: String) {
    val shown = shows(state)
    for ((section, entries) in expected) assertEquals(JsonObject(entries), shown.getValue(section), "$step $section")
  }

  private fun shows(state: ThreadState): Map<String, JsonObject> {
    val meta = state.meta
    return mapOf(
      "thread" to
        obj(
          "sequence" to json(state.cursor.value),
          "cursor" to json(state.timeline.olderCursor),
          "title" to json(meta.title),
          "deleted" to json(state.isDeleted),
        ),
      "rows" to obj("order" to JsonArray(state.timeline.refs().map { json("${it.visibility.name.lowercase()}:${it.source.value}:${it.item.value}") })),
      "shown" to
        JsonObject(
          state.timeline.refs().associate { ref ->
            val item = state.item(ref)!!
            "${ref.source.value}:${ref.item.value}" to JsonArray(listOf(json(item.header.ordinal), json(wire(item.header.status)), body(item)))
          },
        ),
      "messages" to JsonObject(state.messages.toMap().mapValues { JsonArray(listOf(json(it.value.text.toString()), json(!it.value.complete))) }),
      "runs" to JsonObject(state.runs.toMap().mapValues { json(wire(it.value.status)) }),
      "requests" to
        JsonObject(
          state.requests.toMap().mapValues { (_, request) ->
            val capability = request.capability
            JsonArray(listOf(json(wire(request.status)), json(wire(capability)), if (capability is ResponseCapability.Live) json(capability.supportsFeedback) else JsonNull))
          },
        ),
      "subagents" to
        JsonObject(state.deps.subagents.toMap().mapValues { JsonArray(listOf(json(wire(it.value.status)), json(it.value.prompt), json(it.value.result))) }),
    )
  }

  private fun body(item: TurnItem): JsonElement =
    when (item) {
      is TurnItem.UserMessage -> json(item.text)
      is TurnItem.AssistantMessage -> json(item.text.toString())
      is TurnItem.Reasoning -> json(item.text.toString())
      is TurnItem.ProposedPlan -> json(item.markdown.toString())
      is TurnItem.Subagent -> JsonArray(listOf(json(item.prompt), json(item.result)))
      is TurnItem.Checkpoint -> json(item.files.size.toLong())
      else -> JsonNull
    }

  private fun obj(vararg entries: Pair<String, JsonElement>) = JsonObject(mapOf(*entries))

  private fun json(value: String?): JsonElement = JsonPrimitive(value)

  private fun json(value: Long): JsonElement = JsonPrimitive(value)

  private fun json(value: Boolean): JsonElement = JsonPrimitive(value)

  private fun wire(status: ItemStatus) = status.name.lowercase()

  private fun wire(status: RunStatus) = if (status == RunStatus.RolledBack) "rolled_back" else status.name.lowercase()

  private fun wire(status: RequestStatus) = status.name.lowercase()

  private fun wire(capability: ResponseCapability) =
    when (capability) {
      is ResponseCapability.Live -> "live"
      ResponseCapability.Message -> "message"
      ResponseCapability.NotResumable -> "not_resumable"
      ResponseCapability.Unknown -> "unknown"
    }
}
