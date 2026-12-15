package dev.deepu.fast.core.sync

import dev.deepu.fast.core.net.MalformedWire
import dev.deepu.fast.core.net.array
import dev.deepu.fast.core.net.bool
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.requireString
import dev.deepu.fast.core.net.string
import kotlinx.serialization.json.JsonObject

/**
 * Merges an older history page into a held projection: rows the projection already holds stay
 * (they are newer), truly older rows are prepended in page order, and records are added only when
 * missing so a page never rolls back a live update. Never touches the live sequence.
 */
object HistoryMerge {
  private class PageRow(val visibility: String, val sourceThreadId: String, val sourceItemId: String, val item: JsonObject)

  /** Parses the whole page before changing anything, so a malformed page leaves the projection untouched. */
  fun apply(projection: ThreadProjection, rawPage: JsonObject): Int {
    val page = WireCompaction.restoreHistoryPage(rawPage)
    val messages = page.array("messages").orEmpty().mapNotNull { it as? JsonObject }.map { it.requireString("id") to it }
    val subagentRecords = page.array("subagents").orEmpty().mapNotNull { it as? JsonObject }.map { it.requireString("id") to it }
    val rows = ArrayList<PageRow>()
    for (element in page.array("items").orEmpty()) {
      val row = element as? JsonObject ?: throw MalformedWire("history row")
      val item = row.obj("item") ?: throw MalformedWire("history row without item")
      if (item.string("type") !in ThreadReducer.knownItemTypes) continue
      rows.add(PageRow(row.requireString("visibility"), row.requireString("sourceThreadId"), row.requireString("sourceItemId"), item))
    }
    val nextCursor = page.string("nextCursor")
    val hasMore = page.bool("hasMoreHistory") ?: false

    val threadId = projection.threadId
    for ((id, message) in messages) if (projection.messages[id] == null) projection.messages.put(id, message)
    val subagents = projection[Collection.Subagents]
    for ((id, subagent) in subagentRecords) if (subagents[id] == null) subagents.put(id, subagent)
    val held = HashSet<String>(projection.visible.size * 2)
    for (row in projection.visible) held.add(row.sourceThreadId + "\u0000" + row.sourceItemId)
    val older = ArrayList<VisibleRow>()
    for (row in rows) {
      if (!held.add(row.sourceThreadId + "\u0000" + row.sourceItemId)) continue
      val local = row.visibility == "local" && row.sourceThreadId == threadId
      val shared =
        if (local) projection.turnItems[row.sourceItemId] ?: row.item.also { projection.turnItems.put(row.sourceItemId, it) } else row.item
      if (local && !ThreadReducer.isVisible(projection, shared)) continue
      older.add(VisibleRow(row.visibility, row.sourceThreadId, row.sourceItemId, shared))
    }
    if (older.isNotEmpty()) {
      projection.visible.addAll(0, older)
      projection.invalidateVisibleIndex()
      projection.visibleDirty = true
    }
    projection.historyCursor = nextCursor
    projection.hasMoreHistory = hasMore && nextCursor != null
    projection.metaDirty = true
    return older.size
  }

  /** Merges a `view=work` expansion page in place at [anchorItemId], clearing or advancing its deferredWork cursor. */
  fun applyWork(projection: ThreadProjection, anchorItemId: String, rawPage: JsonObject): Int {
    val page = WireCompaction.restoreHistoryPage(rawPage)
    val anchorIdx = projection.visibleIndexOf(anchorItemId)
    if (anchorIdx < 0) return 0
    val anchorRow = projection.visible[anchorIdx]
    val deferred = anchorRow.item.obj("deferredWork") ?: return 0
    if (deferred.bool("deferredTurn") == true && page.bool("deferredTurn") != true) return 0

    val messages = page.array("messages").orEmpty().mapNotNull { it as? JsonObject }.map { it.requireString("id") to it }
    val subagentRecords = page.array("subagents").orEmpty().mapNotNull { it as? JsonObject }.map { it.requireString("id") to it }
    val rows = ArrayList<PageRow>()
    for (element in page.array("items").orEmpty()) {
      val row = element as? JsonObject ?: throw MalformedWire("work row")
      val item = row.obj("item") ?: throw MalformedWire("work row without item")
      if (item.string("type") !in ThreadReducer.knownItemTypes) continue
      rows.add(PageRow(row.requireString("visibility"), row.requireString("sourceThreadId"), row.requireString("sourceItemId"), item))
    }
    val nextCursor = page.string("nextCursor")
    val threadId = projection.threadId
    for ((id, message) in messages) if (projection.messages[id] == null) projection.messages.put(id, message)
    val subagents = projection[Collection.Subagents]
    for ((id, subagent) in subagentRecords) if (subagents[id] == null) subagents.put(id, subagent)

    val cleanedAnchor =
      if (nextCursor == null) JsonObject(anchorRow.item - "deferredWork")
      else JsonObject(anchorRow.item + ("deferredWork" to JsonObject(deferred + ("cursor" to kotlinx.serialization.json.JsonPrimitive(nextCursor)))))
    projection.turnItems.put(anchorItemId, cleanedAnchor)
    projection.visible[anchorIdx] = anchorRow.withItem(cleanedAnchor)

    val held = HashSet<String>(projection.visible.size * 2)
    for (row in projection.visible) held.add(row.sourceThreadId + "\u0000" + row.sourceItemId)
    val added = ArrayList<VisibleRow>()
    for (row in rows) {
      if (!held.add(row.sourceThreadId + "\u0000" + row.sourceItemId)) continue
      val local = row.visibility == "local" && row.sourceThreadId == threadId
      val shared =
        if (local) projection.turnItems[row.sourceItemId] ?: row.item.also { projection.turnItems.put(row.sourceItemId, it) } else row.item
      if (local && !ThreadReducer.isVisible(projection, shared)) continue
      added.add(VisibleRow(row.visibility, row.sourceThreadId, row.sourceItemId, shared))
    }
    if (added.isNotEmpty()) {
      val merged = ArrayList<VisibleRow>(projection.visible.size + added.size)
      var next = 0
      for (row in projection.visible) {
        while (next < added.size && added[next].ordinal < row.ordinal) merged.add(added[next++])
        merged.add(row)
      }
      while (next < added.size) merged.add(added[next++])
      projection.visible.clear()
      projection.visible.addAll(merged)
      projection.invalidateVisibleIndex()
    }
    projection.visibleDirty = true
    return added.size
  }
}
