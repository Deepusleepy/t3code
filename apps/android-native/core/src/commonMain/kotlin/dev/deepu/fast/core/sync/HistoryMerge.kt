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
  fun apply(projection: ThreadProjection, page: JsonObject): Int {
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
      projection.visibleDirty = true
    }
    projection.historyCursor = nextCursor
    projection.hasMoreHistory = hasMore && nextCursor != null
    projection.metaDirty = true
    return older.size
  }
}
