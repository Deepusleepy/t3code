package dev.deepu.fast.core.sync

import dev.deepu.fast.core.net.MalformedWire
import dev.deepu.fast.core.net.array
import dev.deepu.fast.core.net.bool
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.string
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

object WireCompaction {
  private val emptyJsonArray = JsonArray(emptyList())

  private val threadShellNullKeys =
    arrayOf(
      "branch", "worktreePath", "forkedFrom", "activeProviderThreadId", "latestRunId", "latestRunRequestedAt",
      "latestRunStartedAt", "latestRunCompletedAt", "activeRunId", "activityRunStartedAt", "activityRunStatus",
      "lastError", "lastErrorClass", "lastErrorCode", "usageLimitResetAt", "pendingRuntimeRequest",
      "latestVisibleMessage", "latestUserMessageAt", "latestUserAuthoredMessageAt", "goal", "archivedAt",
      "settledOverride", "settledAt", "unsettledAt", "snoozedUntil", "snoozedAt", "limitRecovery", "pinnedAt",
      "autoSettleDisabledAt", "pinOrderKey", "lastVisitedAt", "opens", "titleRegeneration", "lastTitleRegeneration",
      "deletedAt",
    )

  private val threadShellScalarDefaults: List<Pair<String, JsonPrimitive>> =
    listOf(
      "createdBy" to JsonPrimitive("user"),
      "creationSource" to JsonPrimitive("web"),
      "runtimeMode" to JsonPrimitive("full-access"),
      "interactionMode" to JsonPrimitive("default"),
      "latestRunStopRequested" to JsonPrimitive(false),
      "latestRunBackgroundWake" to JsonPrimitive(false),
      "latestRunQuiet" to JsonPrimitive(false),
      "blockedOnThreadWait" to JsonPrimitive(false),
      "status" to JsonPrimitive("idle"),
      "pendingGuestMessageCount" to JsonPrimitive(0),
      "hasActionableProposedPlan" to JsonPrimitive(false),
      "itemCount" to JsonPrimitive(0),
    )

  private val threadShellEmptyArrays = arrayOf("pendingBackgroundTasks", "providerInstanceHistory")
  private val projectInternKeys = arrayOf("id", "workspaceRoot")
  private val threadInternKeys =
    arrayOf("id", "projectId", "providerInstanceId", "branch", "worktreePath", "activeProviderThreadId", "latestRunId", "activeRunId")

  fun expandRecordIdTable(value: JsonObject, containerKey: String?): JsonObject {
    val ids = value["ids"] as? JsonArray ?: return value
    if (containerKey == null) {
      val stripped = LinkedHashMap<String, JsonElement>(value.size * 2)
      for ((k, v) in value) {
        if (k == "ids") continue
        stripped[k] = expandContainerEntry(v, ids)
      }
      return JsonObject(stripped)
    }
    val target = value[containerKey] as? JsonObject
    val out = LinkedHashMap<String, JsonElement>(value.size * 2)
    for ((k, v) in value) {
      if (k == "ids") continue
      out[k] = if (k == containerKey && target != null) expandContainer(target, ids) else v
    }
    return JsonObject(out)
  }

  private fun expandContainer(container: JsonObject, ids: JsonArray): JsonObject {
    val out = LinkedHashMap<String, JsonElement>(container.size * 2)
    for ((k, v) in container) out[k] = expandContainerEntry(v, ids)
    return JsonObject(out)
  }

  private fun expandContainerEntry(value: JsonElement, ids: JsonArray): JsonElement =
    when (value) {
      is JsonArray -> JsonArray(value.map { if (it is JsonObject) expandRecord(it, ids) else it })
      is JsonObject -> expandRecord(value, ids)
      else -> value
    }

  private fun resolveId(element: JsonElement, ids: JsonArray): JsonElement {
    val prim = element as? JsonPrimitive ?: return element
    if (prim.isString) return element
    val idx = prim.intOrNull ?: return element
    return if (idx in 0 until ids.size) ids[idx] else element
  }

  private fun expandRecord(record: JsonObject, ids: JsonArray): JsonObject {
    var changed = false
    val out = LinkedHashMap<String, JsonElement>(record.size * 2)
    for ((k, v) in record) {
      val next =
        when {
          (k == "id" || k.endsWith("Id")) && v is JsonPrimitive && !v.isString -> resolveId(v, ids)
          k.endsWith("Ids") && v is JsonArray -> {
            var arrChanged = false
            val mapped =
              v.map { elem ->
                val resolved = if (elem is JsonPrimitive && !elem.isString) resolveId(elem, ids) else elem
                if (resolved !== elem) arrChanged = true
                resolved
              }
            if (arrChanged) JsonArray(mapped) else v
          }
          k == "item" && v is JsonObject -> expandRecord(v, ids)
          else -> v
        }
      if (next !== v) changed = true
      out[k] = next
    }
    return if (changed) JsonObject(out) else record
  }

  fun expandShellStreamItem(value: JsonObject): JsonObject {
    val compactMarker = value["compactShell"]
    if (compactMarker != null && compactMarker != JsonNull && compactMarker != JsonPrimitive(true)) {
      throw MalformedWire("unsupported compactShell marker: $compactMarker")
    }
    val hasCompact = compactMarker == JsonPrimitive(true)
    val ids = value["ids"] as? JsonArray
    if (!hasCompact && ids == null) return value

    val kind = value.string("kind")
    val out = LinkedHashMap<String, JsonElement>(value.size * 2)
    for ((k, v) in value) {
      if (k == "ids" || k == "compactShell") continue
      out[k] = v
    }
    when (kind) {
      "snapshot" -> {
        val container = out["snapshot"] as? JsonObject ?: return JsonObject(out)
        var current = if (ids != null) expandShellSnapshotStrings(container, ids) else container
        if (hasCompact) current = expandShellSnapshotContainer(current, listOf("projects", "threads", "archivedThreads"))
        out["snapshot"] = current
      }
      "thread.updated" -> {
        if (hasCompact) {
          val thread = out["thread"] as? JsonObject
          if (thread != null) out["thread"] = expandThreadShell(thread)
        }
      }
      "project.updated" -> {
        if (hasCompact) {
          val project = out["project"] as? JsonObject
          if (project != null) out["project"] = expandProjectShell(project)
        }
      }
      null -> {
        var current = JsonObject(out)
        if (ids != null) current = expandShellSnapshotStrings(current, ids)
        if (hasCompact) current = expandShellSnapshotContainer(current, listOf("threads"))
        return current
      }
    }
    return JsonObject(out)
  }

  private fun resolveShellString(element: JsonElement, ids: JsonArray): JsonElement {
    val prim = element as? JsonPrimitive ?: return element
    if (prim.isString) return element
    val idx = prim.intOrNull ?: return element
    if (idx !in 0 until ids.size) return element
    val target = ids[idx]
    return if (target is JsonPrimitive && target.isString) target else element
  }

  private fun expandShellModelSelection(element: JsonElement, ids: JsonArray): JsonElement {
    val obj = element as? JsonObject ?: return element
    val inst = obj["instanceId"]?.let { resolveShellString(it, ids) }
    val model = obj["model"]?.let { resolveShellString(it, ids) }
    if (inst === obj["instanceId"] && model === obj["model"]) return element
    val m = LinkedHashMap(obj)
    if (inst != null) m["instanceId"] = inst
    if (model != null) m["model"] = model
    return JsonObject(m)
  }

  private fun expandShellProjectStrings(project: JsonObject, ids: JsonArray): JsonObject {
    val m = LinkedHashMap(project)
    for (k in projectInternKeys) m[k]?.let { m[k] = resolveShellString(it, ids) }
    m["defaultModelSelection"]?.let { m["defaultModelSelection"] = expandShellModelSelection(it, ids) }
    return JsonObject(m)
  }

  private fun expandShellThreadStrings(thread: JsonObject, ids: JsonArray): JsonObject {
    val m = LinkedHashMap(thread)
    for (k in threadInternKeys) m[k]?.let { m[k] = resolveShellString(it, ids) }
    m["modelSelection"]?.let { m["modelSelection"] = expandShellModelSelection(it, ids) }
    (m["lineage"] as? JsonObject)?.let { lineage ->
      val lm = LinkedHashMap(lineage)
      lm["parentThreadId"]?.let { lm["parentThreadId"] = resolveShellString(it, ids) }
      lm["rootThreadId"]?.let { lm["rootThreadId"] = resolveShellString(it, ids) }
      m["lineage"] = JsonObject(lm)
    }
    (m["providerInstanceHistory"] as? JsonArray)?.let { arr ->
      m["providerInstanceHistory"] = JsonArray(arr.map { resolveShellString(it, ids) })
    }
    return JsonObject(m)
  }

  private fun expandShellCountsStrings(entries: JsonArray, ids: JsonArray): JsonArray =
    JsonArray(
      entries.map { entry ->
        val obj = entry as? JsonObject ?: return@map entry
        val pid = obj["projectId"] ?: return@map entry
        val resolved = resolveShellString(pid, ids)
        if (resolved === pid) entry else JsonObject(obj + ("projectId" to resolved))
      }
    )

  private fun expandShellSnapshotStrings(container: JsonObject, ids: JsonArray): JsonObject {
    val out = LinkedHashMap(container)
    (out["projects"] as? JsonArray)?.let { arr ->
      out["projects"] = JsonArray(arr.map { if (it is JsonObject) expandShellProjectStrings(it, ids) else it })
    }
    (out["threads"] as? JsonArray)?.let { arr ->
      out["threads"] = JsonArray(arr.map { if (it is JsonObject) expandShellThreadStrings(it, ids) else it })
    }
    (out["archivedThreads"] as? JsonArray)?.let { arr ->
      out["archivedThreads"] = JsonArray(arr.map { if (it is JsonObject) expandShellThreadStrings(it, ids) else it })
    }
    (out["olderSettled"] as? JsonObject)?.let { older ->
      (older["counts"] as? JsonArray)?.let { counts ->
        out["olderSettled"] = JsonObject(older + ("counts" to expandShellCountsStrings(counts, ids)))
      }
    }
    (out["counts"] as? JsonArray)?.let { counts ->
      out["counts"] = expandShellCountsStrings(counts, ids)
    }
    return JsonObject(out)
  }

  private fun expandShellSnapshotContainer(container: JsonObject, emptyArrays: List<String>): JsonObject {
    val out = LinkedHashMap(container)
    for (key in emptyArrays) if (key !in out) out[key] = emptyJsonArray
    (out["projects"] as? JsonArray)?.let { arr ->
      out["projects"] = JsonArray(arr.map { if (it is JsonObject) expandProjectShell(it) else it })
    }
    (out["threads"] as? JsonArray)?.let { arr ->
      out["threads"] = JsonArray(arr.map { if (it is JsonObject) expandThreadShell(it) else it })
    }
    (out["archivedThreads"] as? JsonArray)?.let { arr ->
      out["archivedThreads"] = JsonArray(arr.map { if (it is JsonObject) expandThreadShell(it) else it })
    }
    return JsonObject(out)
  }

  private fun expandProjectShell(project: JsonObject): JsonObject {
    val out = LinkedHashMap<String, JsonElement>(project.size + 4)
    out.putAll(project)
    if ("defaultModelSelection" !in out) out["defaultModelSelection"] = JsonNull
    if ("scripts" !in out) out["scripts"] = emptyJsonArray
    if ("updatedAt" !in out) {
      val created = project["createdAt"]
      if (created is JsonPrimitive && created.isString) out["updatedAt"] = created
    }
    return JsonObject(out)
  }

  private fun expandThreadShell(thread: JsonObject): JsonObject {
    val out = LinkedHashMap<String, JsonElement>(thread.size + 52)
    out.putAll(thread)
    for (k in threadShellNullKeys) if (k !in out) out[k] = JsonNull
    for ((k, def) in threadShellScalarDefaults) if (k !in out) out[k] = def
    for (k in threadShellEmptyArrays) if (k !in out) out[k] = emptyJsonArray
    if ("providerInstanceId" !in out) {
      val inst = (out["modelSelection"] as? JsonObject)?.get("instanceId")
      if (inst is JsonPrimitive && inst.isString) out["providerInstanceId"] = inst
    }
    if ("visibleItemCount" !in out) {
      val count = out["itemCount"]
      if (count is JsonPrimitive && !count.isString) out["visibleItemCount"] = count
    }
    if ("updatedAt" !in out) {
      val settled = out["settledAt"]
      val baseline = if (settled is JsonPrimitive && settled.isString) settled else out["createdAt"]
      if (baseline is JsonPrimitive && baseline.isString) out["updatedAt"] = baseline
    }
    val idElem = out["id"]
    if ("lineage" !in out) {
      if (idElem is JsonPrimitive && idElem.isString) {
        out["lineage"] =
          JsonObject(
            mapOf(
              "parentThreadId" to JsonNull,
              "relationshipToParent" to JsonNull,
              "rootThreadId" to idElem,
            )
          )
      }
    } else {
      val lineage = out["lineage"] as? JsonObject
      if (lineage != null) {
        val lm = LinkedHashMap<String, JsonElement>(lineage.size + 3)
        lm.putAll(lineage)
        if ("parentThreadId" !in lm) lm["parentThreadId"] = JsonNull
        if ("relationshipToParent" !in lm) lm["relationshipToParent"] = JsonNull
        if ("rootThreadId" !in lm && idElem is JsonPrimitive && idElem.isString) lm["rootThreadId"] = idElem
        out["lineage"] = JsonObject(lm)
      }
    }
    return JsonObject(out)
  }

  fun restoreSnapshotProjection(snapshotValue: JsonObject): JsonObject {
    val expanded = expandRecordIdTable(snapshotValue, "projection")
    val source = expanded.obj("projection") ?: return expanded
    val threadId = source.obj("thread")?.string("id")
    val omitLocal = expanded.bool("turnItemsOmitLocalVisible") == true

    val visibleArr = source.array("visibleTurnItems").orEmpty()
    val rawTurnItems = source.array("turnItems").orEmpty()
    val fullTurnItems =
      if (omitLocal && visibleArr.isNotEmpty()) {
        val restored = ArrayList<JsonElement>(visibleArr.size + rawTurnItems.size)
        for (el in visibleArr) {
          val row = el as? JsonObject ?: continue
          if (row.string("visibility") == "local" || (threadId != null && row.string("sourceThreadId") == threadId)) {
            row.obj("item")?.let(restored::add)
          }
        }
        restored.addAll(rawTurnItems)
        JsonArray(restored)
      } else null

    val projectionWithItems =
      if (fullTurnItems != null) JsonObject(source + ("turnItems" to fullTurnItems)) else source
    val restoredProjection = restoreSnapshotBodies(projectionWithItems, threadId)
    return if (restoredProjection === source && expanded === snapshotValue) {
      snapshotValue
    } else {
      JsonObject(expanded + ("projection" to restoredProjection))
    }
  }

  private fun restoreSnapshotBodies(projection: JsonObject, threadId: String?): JsonObject {
    val visibleArr = projection.array("visibleTurnItems").orEmpty()
    val turnItemsArr = projection.array("turnItems").orEmpty()
    var anyOmitted = false
    for (el in visibleArr) {
      val item = (el as? JsonObject)?.obj("item") ?: continue
      if (hasOmittedBody(item)) {
        anyOmitted = true
        break
      }
    }
    if (!anyOmitted) {
      for (el in turnItemsArr) {
        val item = el as? JsonObject ?: continue
        if (hasOmittedBody(item)) {
          anyOmitted = true
          break
        }
      }
    }
    if (!anyOmitted) return projection

    var messageTexts: HashMap<String, String>? = null
    var checkpointFiles: HashMap<String, JsonArray>? = null
    var subagentRecords: HashMap<String, JsonObject>? = null

    fun messageText(id: String): String? {
      val map =
        messageTexts
          ?: HashMap<String, String>().also { m ->
            for (el in projection.array("messages").orEmpty()) {
              val o = el as? JsonObject ?: continue
              val mid = o.string("id") ?: continue
              o.string("text")?.let { m[mid] = it }
            }
            messageTexts = m
          }
      return map[id]
    }

    fun checkpointFileList(id: String): JsonArray? {
      val map =
        checkpointFiles
          ?: HashMap<String, JsonArray>().also { m ->
            for (el in projection.array("checkpoints").orEmpty()) {
              val o = el as? JsonObject ?: continue
              val cid = o.string("id") ?: continue
              o.array("files")?.let { m[cid] = it }
            }
            checkpointFiles = m
          }
      return map[id]
    }

    fun subagentRecord(id: String): JsonObject? {
      val map =
        subagentRecords
          ?: HashMap<String, JsonObject>().also { m ->
            for (el in projection.array("subagents").orEmpty()) {
              val o = el as? JsonObject ?: continue
              val sid = o.string("id") ?: continue
              m[sid] = o
            }
            subagentRecords = m
          }
      return map[id]
    }

    val cache = HashMap<String, JsonObject>()
    fun restoreOnce(item: JsonObject): JsonObject {
      if (!hasOmittedBody(item)) return item
      val id = item.string("id")
      if (id != null) cache[id]?.let { return it }
      val restored = restoreTurnItemBody(item, ::messageText, ::checkpointFileList, ::subagentRecord)
      if (id != null) cache[id] = restored
      return restored
    }

    var changed = false
    val nextVisible =
      visibleArr.map { el ->
        val row = el as? JsonObject ?: return@map el
        val isLocal = row.string("visibility") == "local" || (threadId != null && row.string("sourceThreadId") == threadId)
        if (!isLocal) return@map el
        val item = row.obj("item") ?: return@map el
        val restored = restoreOnce(item)
        if (restored === item) el
        else {
          changed = true
          JsonObject(row + ("item" to restored))
        }
      }
    val nextTurnItems =
      turnItemsArr.map { el ->
        val item = el as? JsonObject ?: return@map el
        val restored = restoreOnce(item)
        if (restored !== item) changed = true
        restored
      }
    if (!changed) return projection
    return JsonObject(
      projection +
        mapOf(
          "visibleTurnItems" to JsonArray(nextVisible),
          "turnItems" to JsonArray(nextTurnItems),
        )
    )
  }

  fun restoreLiveEvent(projection: ThreadProjection, event: JsonObject): JsonObject {
    val type = event.string("type") ?: return event
    val payload = event.obj("payload") ?: return event
    val restored =
      when (type) {
        "turn-item.updated" -> {
          if (!hasOmittedBody(payload)) return event
          restoreTurnItemBody(
            payload,
            messageText = { id -> projection.messages[id]?.string("text") },
            checkpointFiles = { id -> projection[Collection.Checkpoints][id]?.array("files") },
            subagent = { id -> projection[Collection.Subagents][id] },
          )
        }
        "subagent.updated" -> {
          if (payload.bool("promptOmitted") != true && payload.bool("resultOmitted") != true) return event
          val id = payload.string("id") ?: return event
          restoreSubagentBodies(payload, projection[Collection.Subagents][id])
        }
        else -> return event
      }
    return if (restored === payload) event else JsonObject(event + ("payload" to restored))
  }

  fun restoreHistoryPage(page: JsonObject): JsonObject {
    val expanded = expandRecordIdTable(page, null)
    val items = expanded.array("items").orEmpty()
    val messages = expanded.array("messages").orEmpty()
    val subagents = expanded.array("subagents").orEmpty()
    if (messages.isEmpty() && subagents.isEmpty()) return expanded

    var messageMap: HashMap<String, String>? = null
    var subagentMap: HashMap<String, JsonObject>? = null

    fun msgText(id: String): String? {
      if (messages.isEmpty()) return null
      val m =
        messageMap
          ?: HashMap<String, String>(messages.size * 2).also { out ->
            for (el in messages) {
              val o = el as? JsonObject ?: continue
              val mid = o.string("id") ?: continue
              o.string("text")?.let { out[mid] = it }
            }
            messageMap = out
          }
      return m[id]
    }

    fun subRecord(id: String): JsonObject? {
      if (subagents.isEmpty()) return null
      val m =
        subagentMap
          ?: HashMap<String, JsonObject>(subagents.size * 2).also { out ->
            for (el in subagents) {
              val o = el as? JsonObject ?: continue
              val sid = o.string("id") ?: continue
              out[sid] = o
            }
            subagentMap = out
          }
      return m[id]
    }

    var changed = false
    val nextItems =
      items.map { el ->
        val row = el as? JsonObject ?: return@map el
        val item = row.obj("item") ?: return@map el
        if (!hasOmittedBody(item)) return@map el
        val restored = restoreTurnItemBody(item, ::msgText, { null }, ::subRecord)
        if (restored === item) el
        else {
          changed = true
          JsonObject(row + ("item" to restored))
        }
      }
    return if (!changed) expanded else JsonObject(expanded + ("items" to JsonArray(nextItems)))
  }

  private fun hasOmittedBody(item: JsonObject): Boolean =
    item.bool("textOmitted") == true ||
      item.bool("filesOmitted") == true ||
      item.bool("promptOmitted") == true ||
      item.bool("resultOmitted") == true

  private fun restoreTurnItemBody(
    item: JsonObject,
    messageText: (String) -> String?,
    checkpointFiles: (String) -> JsonArray?,
    subagent: (String) -> JsonObject?,
  ): JsonObject {
    return when (item.string("type")) {
      "user_message", "assistant_message" -> {
        if (item.bool("textOmitted") != true) item
        else {
          val mid = item.string("messageId") ?: return item
          val text = messageText(mid) ?: return item
          val m = LinkedHashMap(item)
          m.remove("textOmitted")
          m["text"] = JsonPrimitive(text)
          JsonObject(m)
        }
      }
      "checkpoint" -> {
        if (item.bool("filesOmitted") != true) item
        else {
          val cid = item.string("checkpointId") ?: return item
          val files = checkpointFiles(cid) ?: return item
          val totalCount = item.obj("filesTotal")?.long("count")?.toInt()
          if (files.isEmpty() && (totalCount ?: 0) > 0) return item
          val m = LinkedHashMap(item)
          m["files"] = files
          if (totalCount == null || files.size >= totalCount) {
            m.remove("filesOmitted")
            m.remove("filesTotal")
          }
          JsonObject(m)
        }
      }
      "subagent" -> {
        if (item.bool("promptOmitted") != true && item.bool("resultOmitted") != true) item
        else {
          val sid = item.string("subagentId") ?: return item
          restoreSubagentBodies(item, subagent(sid))
        }
      }
      else -> item
    }
  }

  private fun restoreSubagentBodies(value: JsonObject, previous: JsonObject?): JsonObject {
    if (previous == null) return value
    val prevPrompt = previous.string("prompt")
    val prevResult = previous["result"]
    val restorePrompt = value.bool("promptOmitted") == true && value.string("prompt").orEmpty().isEmpty() && !prevPrompt.isNullOrEmpty()
    val restoreResult = value.bool("resultOmitted") == true && (value["result"] == null || value["result"] == JsonNull) && prevResult != null && prevResult != JsonNull
    if (!restorePrompt && !restoreResult) return value
    val keepPromptOmitted = if (restorePrompt) previous.bool("promptOmitted") == true else value.bool("promptOmitted") == true
    val keepResultOmitted = if (restoreResult) previous.bool("resultOmitted") == true else value.bool("resultOmitted") == true
    val m = LinkedHashMap(value)
    m.remove("promptOmitted")
    m.remove("resultOmitted")
    if (restorePrompt) m["prompt"] = JsonPrimitive(prevPrompt!!)
    if (keepPromptOmitted) m["promptOmitted"] = JsonPrimitive(true)
    if (restoreResult) m["result"] = prevResult!!
    if (keepResultOmitted) m["resultOmitted"] = JsonPrimitive(true)
    return JsonObject(m)
  }
}
