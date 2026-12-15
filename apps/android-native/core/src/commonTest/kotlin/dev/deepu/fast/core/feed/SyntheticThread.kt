package dev.deepu.fast.core.feed

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.RunId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

class SyntheticThread(turns: Int, private val liveTail: Boolean, private val liveRunExtraCommands: Int = 0) {
  private val items = ArrayList<JsonObject>()
  private val runs = LinkedHashMap<RunId, RunInfo>()

  init {
    repeat(turns) { turn -> addTurn(turn, live = liveTail && turn == turns - 1) }
  }

  val size: Int
    get() = items.size

  fun input(): FeedInput = FeedFixtures.input(JsonObject(emptyMap())).copy(visible = items.map(::visible), runs = runs.toMap())

  fun appendToTail(delta: String): FeedInput {
    val last = items.last()
    val text = (last["text"] as JsonPrimitive).content + delta
    items[items.lastIndex] = JsonObject(last + ("text" to JsonPrimitive(text)))
    return input()
  }

  private fun visible(item: JsonObject) = VisibleItem(FeedFixtures.THREAD, ItemId((item["id"] as JsonPrimitive).content), "visible", item)

  private fun addTurn(turn: Int, live: Boolean) {
    val run = "r$turn"
    val base = turn * 60L
    runs[RunId(run)] =
      RunInfo(
        id = RunId(run),
        ordinal = turn + 1L,
        status = if (live) "running" else "completed",
        userMessageId = null,
        providerInstanceId = "codex",
        requestedAtEpochMs = FeedFixtures.BASE_MS + base * 1000,
        startedAtEpochMs = FeedFixtures.BASE_MS + base * 1000,
        completedAtEpochMs = if (live) null else FeedFixtures.BASE_MS + (base + 55) * 1000,
      )
    fun add(type: String, offset: Long, fields: Map<String, Any>) {
      val shorthand = buildJsonObject {
        put("id", JsonPrimitive("t$turn-${items.size}"))
        put("runId", JsonPrimitive(run))
        put("type", JsonPrimitive(type))
        put("at", JsonPrimitive(base + offset))
        for ((key, value) in fields) {
          put(
            key,
            when (value) {
              is String -> JsonPrimitive(value)
              is Number -> JsonPrimitive(value)
              is Boolean -> JsonPrimitive(value)
              is JsonArray -> value
              else -> error("unsupported $value")
            },
          )
        }
      }
      items.add(FeedFixtures.item(shorthand, items.size))
    }
    add("user_message", 0, mapOf("messageId" to "u$turn", "text" to "Turn $turn: tidy up module $turn and run the tests"))
    add("reasoning", 1, mapOf("text" to "**Looking around**\n\nChecking module $turn before editing."))
    add("command_execution", 2, mapOf("input" to "rg -n TODO module$turn", "exitCode" to 0))
    add("command_execution", 3, mapOf("input" to "cat module$turn/Main.kt", "exitCode" to 0))
    add("file_change", 5, mapOf("fileName" to "Main.kt", "changes" to JsonArray(listOf(buildJsonObject { put("path", JsonPrimitive("module$turn/Main.kt")) }))))
    add("command_execution", 8, mapOf("input" to "./gradlew :module$turn:test", "exitCode" to if (turn % 7 == 0) 1 else 0))
    add("assistant_message", 9, mapOf("messageId" to "c$turn", "text" to "Tests pass, now updating docs.", "phase" to "commentary"))
    add("file_change", 10, mapOf("fileName" to "README.md", "changes" to JsonArray(listOf(buildJsonObject { put("path", JsonPrimitive("module$turn/README.md")) }))))
    add("command_execution", 12, mapOf("input" to "git diff --stat", "exitCode" to 0))
    if (live) repeat(liveRunExtraCommands) { add("command_execution", 13, mapOf("input" to "rg -n item$it module$turn", "exitCode" to 0)) }
    val reply =
      "## Module $turn\n\nI removed the **dead code** in `Main.kt` and ran the suite.\n\n" +
        "- Deleted 3 unused helpers\n- Renamed `doThing` to `refresh`\n\n```kotlin\nfun refresh(x: Int) = x + $turn\n```\n"
    if (live) {
      add("assistant_message", 50, mapOf("messageId" to "a$turn", "text" to reply, "streaming" to true, "status" to "running"))
    } else {
      add("assistant_message", 50, mapOf("messageId" to "a$turn", "text" to reply, "phase" to "final_answer"))
    }
  }
}
