package dev.deepu.fast.core.testing

import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.string
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A synthetic thread shaped like a long agent session: twelve turns, the last one holding ninety
 * tool calls, fifteen 2 KB reasoning blocks, two subagents and a 4 KB answer. Records are the
 * server's own encodings from the goldens with ids, ordinals and bodies replaced.
 */
object HeavyThread {
  const val THREAD = "0000002a-7468-4000-8000-00000000002a"
  private const val TURNS = 12
  private val tools = listOf("command_execution", "file_change", "file_search", "web_search", "dynamic_tool")
  private val words =
    "the scroll handler writes the index before layout so the second write lands on a stale offset and the list jumps back \u2014 keep the anchor"
      .split(" ")

  private fun id(kind: String, number: Int): String = number.toString(16).padStart(8, '0') + "-" + kind + "-4000-8000-" + number.toString(16).padStart(12, '0')

  private fun prose(length: Int, seed: Int): String {
    val text = StringBuilder(length + 16)
    var word = seed
    while (text.length < length) {
      text.append(words[word % words.size]).append(if (word % 17 == 16) ".\n" else " ")
      word += 1
    }
    return text.substring(0, length)
  }

  private fun item(type: String): JsonObject = Golden.values("events/B-$type").single().obj("event")!!.obj("payload")!!

  private fun record(type: String): JsonObject = Golden.values("events/A-$type").single().obj("event")!!.obj("payload")!!

  private fun JsonObject.with(vararg members: Pair<String, Any?>): JsonObject =
    JsonObject(
      this +
        members.associate { (key, value) ->
          key to
            when (value) {
              null -> JsonNull
              is JsonElement -> value
              is String -> JsonPrimitive(value)
              is Number -> JsonPrimitive(value)
              is Boolean -> JsonPrimitive(value)
              else -> error("unsupported member $key")
            }
        },
    )

  /** The id of the reply that is still streaming in [conversation], and of the item that mirrors it. */
  val STREAMING_MESSAGE = id("6d73", 0xfffff)
  val STREAMING_ITEM = id("6974", 0xfffff)

  /**
   * [turns] turns of one user message and one assistant reply each, nothing that groups or folds.
   * The last reply is open and empty: it streams [STREAMING_MESSAGE], mirrored by [STREAMING_ITEM].
   */
  fun conversation(turns: Int): JsonObject {
    val items = ArrayList<JsonObject>()
    val runs = ArrayList<JsonObject>()
    val messages = ArrayList<JsonObject>()
    for (turn in 1..turns) {
      val last = turn == turns
      val run = id("7275", turn)
      val asked = id("6d73", turn * 2)
      val answered = if (last) STREAMING_MESSAGE else id("6d73", turn * 2 + 1)
      val question = prose(120, turn)
      val answer = if (last) "" else prose(240, turn * 7)
      messages.add(record("message.updated").with("id" to asked, "threadId" to THREAD, "runId" to run, "role" to "user", "text" to question))
      messages.add(record("message.updated").with("id" to answered, "threadId" to THREAD, "runId" to run, "role" to "assistant", "text" to answer, "streaming" to last))
      runs.add(record("run.created").with("id" to run, "threadId" to THREAD, "ordinal" to turn, "userMessageId" to asked, "status" to if (last) "running" else "completed"))
      items.add(item("user_message").with("id" to id("6974", turn * 2), "threadId" to THREAD, "runId" to run, "nodeId" to id("6e6f", turn * 2), "ordinal" to turn * 2, "messageId" to asked, "text" to question))
      val reply = item("assistant_message").with("id" to if (last) STREAMING_ITEM else id("6974", turn * 2 + 1), "threadId" to THREAD, "runId" to run, "nodeId" to id("6e6f", turn * 2 + 1), "ordinal" to turn * 2 + 1, "messageId" to answered, "text" to answer)
      items.add(if (last) reply.with("streaming" to true, "status" to "running", "completedAt" to null) else reply)
    }
    val template = Golden.json("dialect/thread-plain")
    val projection =
      template.obj("projection")!!.with(
        "thread" to template.obj("projection")!!.obj("thread")!!.with("id" to THREAD),
        "runs" to JsonArray(runs),
        "attempts" to JsonArray(emptyList()),
        "subagents" to JsonArray(emptyList()),
        "runtimeRequests" to JsonArray(emptyList()),
        "messages" to JsonArray(messages),
        "plans" to JsonArray(emptyList()),
        "checkpoints" to JsonArray(emptyList()),
        "turnItems" to JsonArray(items),
        "visibleTurnItems" to
          JsonArray(
            items.mapIndexed { position, item ->
              JsonObject(
                mapOf(
                  "position" to JsonPrimitive(position),
                  "visibility" to JsonPrimitive("local"),
                  "sourceThreadId" to JsonPrimitive(THREAD),
                  "sourceItemId" to item.getValue("id"),
                  "item" to item,
                ),
              )
            },
          ),
      )
    return template.with("projection" to projection, "latestLocalTurnOrdinal" to turns * 2 + 1)
  }

  /** The plain dialect: every local item appears in `turnItems` and again in its row. */
  fun plain(): JsonObject {
    val items = ArrayList<JsonObject>()
    val runs = ArrayList<JsonObject>()
    val messages = ArrayList<JsonObject>()
    val subagents = ArrayList<JsonObject>()
    var ordinal = 0
    fun add(type: String, run: String, vararg members: Pair<String, Any?>) {
      ordinal += 1
      items.add(item(type).with("id" to id("6974", ordinal), "threadId" to THREAD, "runId" to run, "nodeId" to id("6e6f", ordinal), "ordinal" to ordinal, *members))
    }
    fun message(run: String, number: Int, role: String, text: String): String {
      val messageId = id("6d73", number)
      messages.add(record("message.updated").with("id" to messageId, "threadId" to THREAD, "runId" to run, "role" to role, "text" to text))
      return messageId
    }
    for (turn in 1..TURNS) {
      val last = turn == TURNS
      val run = id("7275", turn)
      val question = prose(120, turn)
      val answer = prose(if (last) 4096 else 1024, turn * 7)
      val asked = message(run, turn * 2, "user", question)
      runs.add(record("run.created").with("id" to run, "threadId" to THREAD, "ordinal" to turn, "userMessageId" to asked, "status" to if (last) "running" else "completed"))
      add("user_message", run, "messageId" to asked, "text" to question)
      if (last) {
        repeat(15) { block ->
          add("reasoning", run, "text" to prose(2048, block * 13))
          repeat(6) { call -> add(tools[(block * 6 + call) % tools.size], run) }
        }
        repeat(2) { agent ->
          val agentId = id("7361", agent + 1)
          val prompt = prose(500, agent + 3)
          val result = prose(500, agent + 11)
          subagents.add(record("subagent.updated").with("id" to agentId, "threadId" to THREAD, "runId" to run, "prompt" to prompt, "result" to result, "status" to "completed"))
          add("subagent", run, "subagentId" to agentId, "prompt" to prompt, "result" to result)
        }
      } else {
        add("reasoning", run, "text" to prose(600, turn * 3))
        repeat(6) { call -> add(tools[call % tools.size], run) }
      }
      add("assistant_message", run, "messageId" to message(run, turn * 2 + 1, "assistant", answer), "text" to answer)
    }
    val template = Golden.json("dialect/thread-plain")
    val projection =
      template.obj("projection")!!.with(
        "thread" to template.obj("projection")!!.obj("thread")!!.with("id" to THREAD),
        "runs" to JsonArray(runs),
        "attempts" to JsonArray(emptyList()),
        "subagents" to JsonArray(subagents),
        "runtimeRequests" to JsonArray(emptyList()),
        "messages" to JsonArray(messages),
        "plans" to JsonArray(emptyList()),
        "checkpoints" to JsonArray(emptyList()),
        "turnItems" to JsonArray(items),
        "visibleTurnItems" to
          JsonArray(
            items.mapIndexed { position, item ->
              JsonObject(
                mapOf(
                  "position" to JsonPrimitive(position),
                  "visibility" to JsonPrimitive("local"),
                  "sourceThreadId" to JsonPrimitive(THREAD),
                  "sourceItemId" to item.getValue("id"),
                  "item" to item,
                ),
              )
            },
          ),
      )
    return template.with("projection" to projection, "latestLocalTurnOrdinal" to ordinal)
  }

  /** The same thread in the form the client asks for: items only in rows, repeated bodies left out, ids in a table. */
  fun compact(plain: JsonObject): JsonObject {
    val projection = plain.obj("projection")!!
    val messageText = (projection.getValue("messages") as JsonArray).associate { (it as JsonObject).string("id") to it.string("text") }
    val agents = (projection.getValue("subagents") as JsonArray).associate { (it as JsonObject).string("id") to it }
    val rows =
      (projection.getValue("visibleTurnItems") as JsonArray).map { row ->
        val item = (row as JsonObject).obj("item")!!
        val held = agents[item.string("subagentId")]
        val lean =
          when {
            item.string("messageId") != null && messageText[item.string("messageId")] == item.string("text") -> item.with("text" to "", "textOmitted" to true)
            held != null && held.string("prompt") == item.string("prompt") && held.string("result") == item.string("result") ->
              item.with("prompt" to "", "promptOmitted" to true, "result" to null, "resultOmitted" to true)
            else -> item
          }
        row.with("item" to lean)
      }
    val ids = ArrayList<JsonPrimitive>()
    val interned = internIds(projection.with("turnItems" to JsonArray(emptyList()), "visibleTurnItems" to JsonArray(rows)), ids)
    return plain.with("projection" to interned, "turnItemsOmitLocalVisible" to true, "ids" to JsonArray(ids))
  }

  /** The server's id table rule: on each record, and its nested `item`, values under `id`, `*Id` and `*Ids` become table indexes. */
  private fun internIds(container: JsonObject, ids: MutableList<JsonPrimitive>): JsonObject {
    val positions = HashMap<String, Int>()
    fun reference(value: JsonElement): JsonElement {
      if (value !is JsonPrimitive || value is JsonNull) return value
      return JsonPrimitive(positions.getOrPut(value.content) { ids.add(value).let { ids.size - 1 } })
    }
    fun intern(record: JsonObject): JsonObject =
      JsonObject(
        record.mapValues { (key, value) ->
          when {
            key == "id" || key.endsWith("Id") -> reference(value)
            key.endsWith("Ids") && value is JsonArray -> JsonArray(value.map(::reference))
            key == "item" && value is JsonObject -> intern(value)
            else -> value
          }
        },
      )
    return JsonObject(
      container.mapValues { (_, value) ->
        when (value) {
          is JsonArray -> JsonArray(value.map { if (it is JsonObject) intern(it) else it })
          is JsonObject -> intern(value)
          else -> value
        }
      },
    )
  }
}
