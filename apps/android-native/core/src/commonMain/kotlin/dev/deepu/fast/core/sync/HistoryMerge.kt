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
  fun apply(projection: ThreadProjection, page: JsonObject): Int {
    val threadId = projection.threadId
    val held = HashSet<String>(projection.visible.size * 2)
    for (row in projection.visible) held.add(row.sourceThreadId + "\u0000" + row.sourceItemId)
    for (element in page.array("messages").orEmpty()) {
      val message = element as? JsonObject ?: continue
      val id = message.requireString("id")
      if (projection.messages[id] == null) projection.messages.put(id, message)
    }
    for (element in page.array("subagents").orEmpty()) {
      val subagent = element as? JsonObject ?: continue
      val id = subagent.requireString("id")
      val subagents = projection[Collection.Subagents]
      if (subagents[id] == null) subagents.put(id, subagent)
    }
    val older = ArrayList<VisibleRow>()
    for (element in page.array("items").orEmpty()) {
      val row = element as? JsonObject ?: throw MalformedWire("history row")
      val item = row.obj("item") ?: throw MalformedWire("history row without item")
      if (item.string("type") !in ThreadReducer.knownItemTypes) continue
      val sourceThreadId = row.requireString("sourceThreadId")
      val sourceItemId = row.requireString("sourceItemId")
      if (!held.add(sourceThreadId + "\u0000" + sourceItemId)) continue
      val visibility = row.requireString("visibility")
      val local = visibility == "local" && sourceThreadId == threadId
      val shared =
        if (local) projection.turnItems[sourceItemId] ?: item.also { projection.turnItems.put(sourceItemId, it) } else item
      if (local && !ThreadReducer.isVisible(projection, shared)) continue
      older.add(VisibleRow(visibility, sourceThreadId, sourceItemId, shared))
    }
    if (older.isNotEmpty()) {
      projection.visible.addAll(0, older)
      projection.visibleDirty = true
    }
    projection.historyCursor = page.string("nextCursor")
    projection.hasMoreHistory = (page.bool("hasMoreHistory") ?: false) && projection.historyCursor != null
    projection.metaDirty = true
    return older.size
  }
}
