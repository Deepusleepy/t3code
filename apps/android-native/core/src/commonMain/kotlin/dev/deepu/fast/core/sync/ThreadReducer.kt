package dev.deepu.fast.core.sync

import dev.deepu.fast.core.net.MalformedWire
import dev.deepu.fast.core.net.array
import dev.deepu.fast.core.net.bool
import dev.deepu.fast.core.net.isNullOrAbsent
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.requireString
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.net.with
import dev.deepu.fast.core.net.withAll
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

enum class Applied { Changed, Skipped }

/** A delta whose base record, kind, status or offset did not match. The stream must resync. */
class DeltaMismatch(message: String) : RuntimeException(message)

/**
 * Pure reduction rules for one thread projection, ported from the reference client
 * (client-runtime orchestrationV2Projection.ts and shared orchestrationV2Timeline.ts).
 */
object ThreadReducer {
  val knownEventTypes =
    setOf(
      "checkpoint-scope.created", "checkpoint.captured", "checkpoint.rollback-requested", "context-handoff.updated",
      "context-transfer.created", "context-transfer.updated", "message.updated", "node.updated", "plan.updated",
      "provider-session.attached", "provider-session.detached", "provider-session.updated", "provider-thread.updated",
      "provider-turn.updated", "run-attempt.created", "run-attempt.updated", "run.background-work-cancelled",
      "run.created", "run.output-submitted", "run.updated", "runtime-request.updated", "subagent.updated",
      "thread.active-reordered", "thread.archived", "thread.auto-settle-set", "thread.created", "thread.deleted",
      "thread.guest-share-updated", "thread.interaction-mode-updated", "thread.issue-synced", "thread.marked-unread",
      "thread.metadata-updated", "thread.model-selection-updated", "thread.pin-reordered", "thread.pinned",
      "thread.provider-switched", "thread.pull-request-link-updated", "thread.pull-request-synced",
      "thread.runtime-mode-updated", "thread.settled", "thread.snoozed", "thread.tags-updated",
      "thread.tool-overrides-updated", "thread.unarchived", "thread.unpinned", "thread.unsettled", "thread.unsnoozed",
      "thread.visit-recorded", "thread.visited", "turn-item.updated",
    )

  val knownItemTypes =
    setOf(
      "approval_request", "assistant_message", "checkpoint", "command_execution", "compaction", "dynamic_tool", "error",
      "feedback_request", "file_change", "file_search", "fork", "handoff", "handoff_request", "link_request",
      "notification", "proposed_plan", "reasoning", "run_interrupt_request", "run_interrupt_result", "secret_request",
      "subagent", "system_notice", "thread_created", "todo_list", "user_input_request", "user_message", "web_search",
    )

  private val unfinishedRunStatuses = setOf("preparing", "queued", "starting", "running", "waiting")

  private val threadReplacingEvents =
    setOf(
      "thread.created", "thread.archived", "thread.unarchived", "thread.deleted", "thread.settled", "thread.unsettled",
      "thread.snoozed", "thread.unsnoozed", "thread.auto-settle-set", "thread.pinned", "thread.unpinned",
      "thread.pin-reordered", "thread.metadata-updated", "thread.runtime-mode-updated",
      "thread.interaction-mode-updated", "thread.model-selection-updated", "thread.provider-switched",
      "thread.guest-share-updated",
    )

  private val collectionUpserts =
    mapOf(
      "run-attempt.created" to Collection.Attempts,
      "run-attempt.updated" to Collection.Attempts,
      "node.updated" to Collection.Nodes,
      "subagent.updated" to Collection.Subagents,
      "runtime-request.updated" to Collection.RuntimeRequests,
      "message.updated" to Collection.Messages,
      "plan.updated" to Collection.Plans,
      "checkpoint-scope.created" to Collection.CheckpointScopes,
      "checkpoint.captured" to Collection.Checkpoints,
      "context-handoff.updated" to Collection.ContextHandoffs,
      "context-transfer.created" to Collection.ContextTransfers,
      "context-transfer.updated" to Collection.ContextTransfers,
    )

  fun snapshot(value: JsonObject): ThreadProjection {
    val restored = WireCompaction.restoreSnapshotProjection(value)
    val source = restored.obj("projection") ?: throw MalformedWire("snapshot without projection")
    val projection = projectionFrom(source)
    projection.historyCursor = restored.string("historyCursor")
    projection.hasMoreHistory = restored.bool("hasMoreHistory") ?: false
    projection.latestLocalTurnOrdinal = restored.long("latestLocalTurnOrdinal")
    projection.partialTimeline = projection.hasMoreHistory
    return projection
  }

  fun projectionFrom(source: JsonObject): ThreadProjection {
    val thread = source.obj("thread") ?: throw MalformedWire("projection without thread")
    val projection = ThreadProjection(thread, source.requireString("updatedAt"))
    val threadId = thread.requireString("id")
    for (collection in Collection.entries) {
      val list = projection[collection]
      for (element in source.array(collection.wireKey).orEmpty()) {
        val record = element as? JsonObject ?: throw MalformedWire("${collection.wireKey} element")
        if (collection == Collection.TurnItems && record.string("type") !in knownItemTypes) continue
        list.upsert(record)
      }
    }
    for (element in source.array("visibleTurnItems").orEmpty()) {
      val row = element as? JsonObject ?: throw MalformedWire("visible row")
      val item = row.obj("item") ?: throw MalformedWire("visible row without item")
      if (item.string("type") !in knownItemTypes) continue
      val visibility = row.requireString("visibility")
      val sourceThreadId = row.requireString("sourceThreadId")
      val sourceItemId = row.requireString("sourceItemId")
      val shared =
        if (visibility == "local" && sourceThreadId == threadId) {
          projection.turnItems[sourceItemId] ?: item.also { projection.turnItems.upsert(it) }
        } else item
      projection.appendVisible(VisibleRow(visibility, sourceThreadId, sourceItemId, shared))
    }
    return projection
  }

  /** Applies one domain event. Unknown types are skipped so the cursor can advance. */
  fun apply(projection: ThreadProjection, rawEvent: JsonObject): Applied {
    val type = rawEvent.requireString("type")
    if (type !in knownEventTypes) return Applied.Skipped
    if (rawEvent.string("threadId") != projection.threadId) return Applied.Skipped
    val event = WireCompaction.restoreLiveEvent(projection, rawEvent)
    val payload = event.obj("payload") ?: throw MalformedWire("$type without payload")
    if (type == "turn-item.updated" && payload.string("type") !in knownItemTypes) return Applied.Skipped
    val occurredAt = event.requireString("occurredAt")
    val bumpsActivity = event.bool("cleanup") != true
    fun touch() {
      if (bumpsActivity) setUpdatedAt(projection, occurredAt)
    }
    when (type) {
      in threadReplacingEvents -> {
        requireRecord(payload, "id")
        projection.thread = payload
        projection.metaDirty = true
        touch()
      }
      "thread.active-reordered", "thread.pull-request-synced", "thread.issue-synced" -> {
        projection.thread = payload
        projection.metaDirty = true
        payload.string("updatedAt")?.let { setUpdatedAt(projection, it) }
      }
      "thread.visited", "thread.tags-updated", "thread.tool-overrides-updated", "thread.marked-unread" -> {
        projection.thread = payload
        projection.metaDirty = true
      }
      "thread.visit-recorded" -> {
        val lastVisitedAt = payload["lastVisitedAt"] ?: throw MalformedWire("visit without lastVisitedAt")
        val updates = linkedMapOf<String, JsonElement>("lastVisitedAt" to lastVisitedAt)
        payload["opens"]?.let { updates["opens"] = it }
        projection.thread = projection.thread.withAll(updates)
        projection.metaDirty = true
      }
      "thread.pull-request-link-updated" -> applyPullRequestLink(projection, payload)
      "run.created", "run.updated" -> {
        val id = requireRecord(payload, "id")
        val known = projection.runs[id]
        val run = if (payload["output"] == null && known?.get("output") != null) payload.with("output", known.getValue("output")) else payload
        touch()
        projection.runs.upsert(run)
        val status = run.string("status")
        if (status == "rolled_back" || status == "queued" || status == "cancelled" || projection.hasInterruptResult) {
          recheckVisibility(projection)
        }
        if (known?.string("status") == "queued" && status != "queued") restoreQueuedUserItems(projection, id)
      }
      "run.background-work-cancelled" -> {
        touch()
        patchRun(projection, payload, "restartCancelledBackgroundWork")
      }
      "run.output-submitted" -> {
        touch()
        patchRun(projection, payload, "output")
      }
      "run-attempt.created", "run-attempt.updated" -> {
        requireRecord(payload, "id")
        touch()
        projection[Collection.Attempts].upsert(payload)
        if (projection.hasInterruptResult) recheckVisibility(projection)
      }
      "provider-session.attached", "provider-session.updated" -> {
        requireRecord(payload, "id")
        projection[Collection.ProviderSessions].upsert(payload)
      }
      "provider-session.detached" -> projection[Collection.ProviderSessions].remove(payload.requireString("providerSessionId"))
      "provider-thread.updated" -> {
        val id = requireRecord(payload, "id")
        touch()
        if (payload.string("appThreadId") == projection.threadId && !isQueuedPlaceholder(payload)) {
          projection.thread = projection.thread.with("activeProviderThreadId", JsonPrimitive(id))
          projection.metaDirty = true
        }
        projection[Collection.ProviderThreads].upsert(payload)
      }
      "provider-turn.updated" -> {
        val id = requireRecord(payload, "id")
        touch()
        val turns = projection[Collection.ProviderTurns]
        val keepsOwnUsage =
          payload["tokenUsage"] != null ||
            (payload.obj("nativeTurnRef")?.string("driver") == "opencode" && !payload.isNullOrAbsent("completedAt") && payload["turnTokenUsage"] != null)
        val previousUsage = turns[id]?.get("tokenUsage")
        turns.upsert(if (keepsOwnUsage || previousUsage == null) payload else payload.with("tokenUsage", previousUsage))
      }
      "turn-item.updated" -> applyTurnItem(projection, payload, occurredAt, bumpsActivity)
      "checkpoint.rollback-requested" -> touch()
      else -> {
        val collection = collectionUpserts[type] ?: return Applied.Skipped
        requireRecord(payload, "id")
        touch()
        projection[collection].upsert(payload)
      }
    }
    return Applied.Changed
  }

  private fun setUpdatedAt(projection: ThreadProjection, value: String) {
    if (projection.updatedAt != value) {
      projection.updatedAt = value
      projection.metaDirty = true
    }
  }

  private fun requireRecord(payload: JsonObject, key: String): String =
    payload.string(key) ?: throw MalformedWire("payload without $key")

  private fun patchRun(projection: ThreadProjection, payload: JsonObject, field: String) {
    val runId = payload.requireString("runId")
    val run = projection.runs[runId] ?: return
    projection.runs.upsert(run.with(field, payload[field] ?: JsonNull))
  }

  private fun isQueuedPlaceholder(providerThread: JsonObject): Boolean =
    providerThread.string("status") == "not_loaded" &&
      providerThread.isNullOrAbsent("firstRunOrdinal") &&
      providerThread.isNullOrAbsent("nativeThreadRef") &&
      providerThread.isNullOrAbsent("providerSessionId")

  private fun applyPullRequestLink(projection: ThreadProjection, payload: JsonObject) {
    val links = projection.thread.array("pullRequests") ?: return
    val link = payload.obj("link") ?: payload
    fun identity(candidate: JsonObject) = listOf(candidate.string("host"), candidate.string("repository"), candidate.long("number"))
    val target = identity(link)
    if (target.any { it == null }) return
    var replaced = false
    val next =
      links.mapNotNull { element ->
        val existing = element as? JsonObject ?: return@mapNotNull element
        if (identity(existing) != target) existing else if (replaced) null else link.also { replaced = true }
      }
    if (!replaced) return
    projection.thread = projection.thread.with("pullRequests", kotlinx.serialization.json.JsonArray(next))
    projection.metaDirty = true
  }

  private fun applyTurnItem(projection: ThreadProjection, incoming: JsonObject, occurredAt: String, bumpsActivity: Boolean) {
    val id = requireRecord(incoming, "id")
    incoming.long("ordinal") ?: throw MalformedWire("turn item without ordinal")
    val previous = projection.turnItems[id]
    var payload = incoming
    previous?.get("deferredWork")?.let { payload = payload.with("deferredWork", it) }
    if (
      payload.string("type") == "reasoning" &&
        payload.bool("textOmitted") == true &&
        previous?.string("type") == "reasoning" &&
        previous.bool("textOmitted") != true
    ) {
      val previousText = previous.string("text").orEmpty()
      val previewText = payload.string("text").orEmpty()
      if (previousText.length > previewText.length && reasoningPreviewMatches(previewText, previousText)) {
        payload = payload.with("text", JsonPrimitive(previousText))
      }
    }
    if (projection.partialTimeline && previous == null && shouldDropMissingPartialItem(projection, payload)) return
    projection.turnItems.put(id, payload)
    if (bumpsActivity) setUpdatedAt(projection, occurredAt)
    if (payload.string("type") == "run_interrupt_request" || previous?.string("type") == "run_interrupt_request") {
      recheckVisibility(projection)
    }
    if (isVisible(projection, payload)) upsertVisible(projection, payload, projection.partialTimeline)
    else removeVisible(projection, id)
  }

  private fun reasoningPreviewMatches(preview: String, text: String): Boolean {
    fun collapse(value: String) = value.replace(Regex("\\s+"), " ").trim()
    return collapse(text).startsWith(collapse(if (preview.endsWith("…")) preview.dropLast(1) else preview))
  }

  private fun isHeldRun(run: JsonObject): Boolean {
    val status = run.string("status")
    return status == "queued" || (status == "cancelled" && run.isNullOrAbsent("startedAt"))
  }

  fun isVisible(projection: ThreadProjection, item: JsonObject): Boolean {
    val runId = item.string("runId")
    val run = runId?.let { projection.runs[it] }
    if (run?.string("status") == "rolled_back") return false
    if (item.string("type") == "user_message" && item.string("inputIntent") == "queued_turn" && run != null && isHeldRun(run)) return false
    return !isSupersededInterrupt(projection, item)
  }

  private fun isSupersededInterrupt(projection: ThreadProjection, item: JsonObject): Boolean {
    if (item.string("type") != "run_interrupt_result") return false
    val runId = item.string("runId") ?: return false
    val nodeId = item.string("nodeId") ?: return false
    val superseded =
      projection[Collection.Attempts].values.any {
        it.string("runId") == runId && it.string("rootNodeId") == nodeId && it.string("status") == "superseded"
      }
    if (!superseded) return false
    return projection.turnItems.values.none {
      it.string("type") == "run_interrupt_request" && it.string("status") != "cancelled" && it.string("runId") == runId
    }
  }

  private fun recheckVisibility(projection: ThreadProjection) {
    val rows = projection.visible
    var write = 0
    for (read in rows.indices) {
      val row = rows[read]
      if (row.isLocal && !isVisible(projection, row.item)) continue
      rows[write++] = row
    }
    if (write != rows.size) {
      while (rows.size > write) rows.removeAt(rows.size - 1)
      projection.invalidateVisibleIndex()
      projection.visibleDirty = true
    }
  }

  private fun restoreQueuedUserItems(projection: ThreadProjection, runId: String) {
    for (item in projection.turnItems.values.toList()) {
      if (item.string("runId") != runId || item.string("type") != "user_message" || item.string("inputIntent") != "queued_turn") continue
      if (!isVisible(projection, item)) continue
      upsertVisible(projection, item, partial = false)
    }
  }

  private fun oldestLocalOrdinal(projection: ThreadProjection): Long? {
    var oldest: Long? = null
    for (row in projection.visible) if (row.isLocal && (oldest == null || row.ordinal < oldest)) oldest = row.ordinal
    return oldest
  }

  private fun isBelowPartialWindow(projection: ThreadProjection, ordinal: Long): Boolean {
    val watermark = projection.latestLocalTurnOrdinal
    if (watermark != null && ordinal <= watermark) return true
    val oldest = oldestLocalOrdinal(projection)
    return oldest != null && ordinal < oldest
  }

  private fun shouldDropMissingPartialItem(projection: ThreadProjection, item: JsonObject): Boolean {
    val id = item.requireString("id")
    if (projection.hasVisibleItem(id)) return false
    val ordinal = item.long("ordinal") ?: 0L
    val runId = item.string("runId") ?: return isBelowPartialWindow(projection, ordinal)
    if (projection.runs[runId]?.string("status") in unfinishedRunStatuses) return false
    if (projection.visible.any { it.isLocal && it.runId == runId && it.ordinal <= ordinal }) return false
    return isBelowPartialWindow(projection, ordinal)
  }

  internal fun upsertVisible(projection: ThreadProjection, item: JsonObject, partial: Boolean) {
    val rows = projection.visible
    val id = item.requireString("id")
    val ordinal = item.long("ordinal") ?: 0L
    val index = projection.visibleIndexOf(id)
    val threadId = item.requireString("threadId")
    val next = VisibleRow("local", threadId, id, item)
    val previous = if (index == -1) null else rows[index]
    if (previous != null && previous.isLocal && previous.sourceThreadId == threadId) {
      if (previous.item === item) return
      if (previous.ordinal == ordinal) {
        rows[index] = next
        if (item.string("type") == "run_interrupt_result") projection.hasInterruptResult = true
        return
      }
    }
    if (index == -1 && partial && shouldDropMissingPartialItem(projection, item)) return
    projection.visibleDirty = true
    val canAppend =
      if (index != -1) false
      else {
        var appendable = true
        for (i in rows.size - 1 downTo 0) {
          val r = rows[i]
          if (r.isLocal) {
            appendable = r.ordinal < ordinal
            break
          }
        }
        appendable
      }
    if (index == -1 && canAppend) {
      projection.appendVisible(next)
      advanceWatermark(projection, ordinal)
      return
    }
    if (index >= 0) rows.removeAt(index)
    var insertion = rows.size
    for (candidate in rows.indices) {
      val row = rows[candidate]
      if (row.isLocal && (row.ordinal > ordinal || (row.ordinal == ordinal && row.sourceItemId > id))) {
        insertion = candidate
        break
      }
    }
    rows.add(insertion, next)
    if (item.string("type") == "run_interrupt_result") projection.hasInterruptResult = true
    projection.invalidateVisibleIndex()
    advanceWatermark(projection, ordinal)
  }

  private fun advanceWatermark(projection: ThreadProjection, ordinal: Long) {
    val watermark = projection.latestLocalTurnOrdinal ?: return
    if (ordinal > watermark) {
      projection.latestLocalTurnOrdinal = ordinal
      projection.metaDirty = true
    }
  }

  private fun removeVisible(projection: ThreadProjection, itemId: String) {
    val index = projection.visibleIndexOf(itemId)
    if (index == -1) return
    projection.visible.removeAt(index)
    projection.invalidateVisibleIndex()
    projection.visibleDirty = true
  }

  /** Validates both sides of a delta before changing anything; throws [DeltaMismatch] instead of applying partly. */
  fun applyTextDelta(projection: ThreadProjection, delta: JsonObject) {
    val target = delta.requireString("target")
    val id = delta.requireString("id")
    val offset = delta.long("offset") ?: throw MalformedWire("delta without offset")
    val chunk = delta.string("chunk") ?: throw MalformedWire("delta without chunk")
    val occurredAt = delta.requireString("occurredAt")
    val done = delta.bool("done") == true
    val mirrorId = delta.string("mirrorItemId")
    when (target) {
      "message" -> {
        val message = projection.messages[id] ?: throw DeltaMismatch("no message $id")
        val text = message.string("text") ?: throw DeltaMismatch("message $id without text")
        if (message.bool("streaming") != true || text.length.toLong() != offset) throw DeltaMismatch("message $id at ${text.length} not $offset")
        val messageUpdatedAt = delta.string("updatedAt") ?: occurredAt
        val mirror = mirrorId?.let { checkItemDelta(projection, it, "assistant_message", id, offset) }
        val joined = text + chunk
        val updates = linkedMapOf<String, JsonElement>("text" to JsonPrimitive(joined), "updatedAt" to JsonPrimitive(messageUpdatedAt))
        if (done) updates["streaming"] = JsonPrimitive(false)
        projection.messages.put(id, message.withAll(updates))
        setUpdatedAt(projection, occurredAt)
        if (mirror != null) {
          val shared = if (mirror.string("text") == text) joined else null
          commitItemDelta(projection, mirror, chunk, delta.string("mirrorUpdatedAt") ?: messageUpdatedAt, done, shared)
        }
      }
      "turn-item" -> {
        val item = checkItemDelta(projection, id, null, null, offset)
        setUpdatedAt(projection, occurredAt)
        commitItemDelta(projection, item, chunk, delta.string("updatedAt") ?: occurredAt, done)
      }
      "plan" -> {
        val plans = projection[Collection.Plans]
        val plan = plans[id] ?: throw DeltaMismatch("no plan $id")
        val markdown = plan.string("markdown") ?: throw DeltaMismatch("plan $id without markdown")
        val status = plan.string("status")
        if (plan.string("kind") != "proposed_plan" || (status != "draft" && status != "active") || markdown.length.toLong() != offset) {
          throw DeltaMismatch("plan $id at ${markdown.length} not $offset")
        }
        val mirror = mirrorId?.let { checkItemDelta(projection, it, "proposed_plan", id, offset) }
        val joined = markdown + chunk
        plans.put(id, plan.with("markdown", JsonPrimitive(joined)))
        setUpdatedAt(projection, occurredAt)
        if (mirror != null) {
          val shared = if (mirror.string("markdown") == markdown) joined else null
          commitItemDelta(projection, mirror, chunk, delta.string("mirrorUpdatedAt") ?: occurredAt, done = false, shared)
        }
      }
      else -> throw DeltaMismatch("unknown delta target $target")
    }
  }

  private fun checkItemDelta(projection: ThreadProjection, itemId: String, expectedType: String?, recordId: String?, offset: Long): JsonObject {
    val item = projection.turnItems[itemId] ?: throw DeltaMismatch("no item $itemId")
    val type = item.string("type")
    if (type != "assistant_message" && type != "reasoning" && type != "proposed_plan") throw DeltaMismatch("item $itemId is $type")
    if (expectedType != null && type != expectedType) throw DeltaMismatch("item $itemId is $type not $expectedType")
    if (expectedType == "assistant_message" && item.string("messageId") != recordId) throw DeltaMismatch("item $itemId mirrors another message")
    if (expectedType == "proposed_plan" && item.string("planId") != recordId) throw DeltaMismatch("item $itemId mirrors another plan")
    if (item.bool("streaming") != true || item.string("status") != "running") throw DeltaMismatch("item $itemId is not streaming")
    val text = item.string(if (type == "proposed_plan") "markdown" else "text") ?: throw DeltaMismatch("item $itemId without text")
    if (text.length.toLong() != offset) throw DeltaMismatch("item $itemId at ${text.length} not $offset")
    return item
  }

  private fun commitItemDelta(projection: ThreadProjection, item: JsonObject, chunk: String, updatedAt: String, done: Boolean, joined: String? = null) {
    val textKey = if (item.string("type") == "proposed_plan") "markdown" else "text"
    val updates = linkedMapOf<String, JsonElement>(textKey to JsonPrimitive(joined ?: (item.string(textKey).orEmpty() + chunk)), "updatedAt" to JsonPrimitive(updatedAt))
    if (done) {
      updates["status"] = JsonPrimitive("completed")
      updates["streaming"] = JsonPrimitive(false)
      updates["completedAt"] = JsonPrimitive(updatedAt)
    }
    val next = item.withAll(updates)
    projection.turnItems.put(item.requireString("id"), next)
    if (isVisible(projection, next)) upsertVisible(projection, next, projection.partialTimeline)
    else removeVisible(projection, item.requireString("id"))
  }
}
