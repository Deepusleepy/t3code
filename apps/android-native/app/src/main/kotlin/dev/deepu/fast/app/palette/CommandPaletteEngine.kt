package dev.deepu.fast.app.palette

import androidx.compose.runtime.Immutable
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.present.LogicalProjectScope
import dev.deepu.fast.core.present.ThreadListRow

@Immutable
internal sealed interface PaletteEntry {
  val key: String
  val title: String
  val detail: String get() = ""

  enum class Command(override val title: String, val aliases: String = "") : PaletteEntry {
    NewChat("New chat", "new thread"),
    SwitchHost("Switch host", "computer environment"),
    CustomizeTabs("Customize tabs", "reorder hide restore"),
    Chats("Open Chats"),
    Inbox("Open Inbox"),
    Pulls("Open Pulls", "pull requests pr"),
    Usage("Open Usage"),
    Issues("Open Issues"),
    Schedules("Open Schedules", "scheduled tasks"),
    Workflows("Open Workflows", "runs"),
    Access("Access & Devices", "sharing pairing"),
    Mcp("MCP servers"),
    Providers("Providers"),
    Projects("Manage projects"),
    SourceControl("Source control", "forge integrations"),
    Settings("Open Settings"),
    Appearance("Open Appearance"),
    Connect("Open Connect", "pair"),
    ToggleTheme("Toggle theme", "light dark");

    override val key = "command:$name"
  }

  class Project(val scope: LogicalProjectScope, override val detail: String) : PaletteEntry {
    override val key = "project:${scope.key}"
    override val title = scope.title
  }

  class Thread(val ref: ThreadRef, override val title: String, override val detail: String) : PaletteEntry {
    override val key = "thread:${ref.environmentId.value.length}:${ref.environmentId.value}:${ref.threadId.value}"
  }
}

internal class CommandPaletteEngine(
  projects: List<LogicalProjectScope>,
  threads: List<ThreadListRow>,
  hostLabels: Map<EnvironmentId, String> = emptyMap(),
  commands: List<PaletteEntry.Command> = PaletteEntry.Command.entries,
) {
  private class Indexed(val entry: PaletteEntry, extra: String = entry.detail) {
    val title = entry.title.lowercase()
    val keywords = extra.lowercase()
  }

  private val actions = commands.map { Indexed(it, it.aliases) }
  private val repositories = projects.map { scope ->
    val checkout = scope.representative
    val host = checkout.ref.environmentId
    val label = hostLabels[host] ?: host.value
    val detail = if (scope.members.size > 1) "$label +${scope.members.size - 1}" else label
    val names = scope.members.joinToString(" ") { hostLabels[it.environmentId] ?: it.environmentId.value }
    Indexed(PaletteEntry.Project(scope, detail), "$names ${checkout.title} ${checkout.workspacePath.orEmpty()}")
  }
  private val chats = threads.filter { it.onHost }.distinctBy { it.ref }.map { row ->
    val host = row.environmentLabel ?: hostLabels[row.ref.environmentId] ?: row.ref.environmentId.value
    val title = row.title?.takeIf { it.isNotBlank() } ?: "Untitled chat"
    Indexed(PaletteEntry.Thread(row.ref, title, "$host · ${row.projectTitle}"))
  }

  class Section(val title: String, val entries: List<PaletteEntry>, val bestScore: Int)

  fun search(input: String): List<Section> {
    val query = input.trim().lowercase()
    return listOfNotNull(
      rank("Commands", actions, query, if (query.isEmpty()) 3 else 6),
      rank("Projects", repositories, query, if (query.isEmpty()) 3 else 5),
      rank("Threads", chats, query, 8),
    ).sortedByDescending { it.bestScore }
  }

  private fun rank(title: String, index: List<Indexed>, query: String, limit: Int): Section? {
    if (index.isEmpty()) return null
    if (query.isEmpty()) return Section(title, List(minOf(limit, index.size)) { index[it].entry }, 0)
    val scores = IntArray(limit)
    val entries = ArrayList<PaletteEntry>(limit)
    for (item in index) {
      val primary = score(item.title, query)
      val value = if (primary >= 300) primary else maxOf(primary, score(item.keywords, query) - 120)
      if (value <= scores.last()) continue
      var slot = minOf(entries.size, limit - 1)
      while (slot > 0 && scores[slot - 1] < value) {
        scores[slot] = scores[slot - 1]
        slot--
      }
      scores[slot] = value
      if (entries.size == limit) entries.removeAt(limit - 1)
      entries.add(slot, item.entry)
    }
    return if (entries.isEmpty()) null else Section(title, entries, scores.first())
  }

  private fun score(text: String, query: String): Int {
    if (query.length > text.length) return 0
    val start = text.indexOf(query)
    if (start == 0) return if (text.length == query.length) 600 else 500
    if (start > 0) {
      var hit = start
      while (hit > 0) {
        if (!Character.isLetterOrDigit(text.codePointBefore(hit))) return 400 - minOf(hit, 80)
        hit = text.indexOf(query, hit + 1)
      }
      return 300 - minOf(start, 80)
    }
    var index = 0
    var next = 0
    var gaps = 0
    while (index < query.length) {
      val point = query.codePointAt(index)
      var found = text.indexOf(query[index], next)
      while (found >= 0 && text.codePointAt(found) != point) found = text.indexOf(query[index], found + 1)
      if (found < 0) return 0
      gaps += found - next
      val width = Character.charCount(point)
      next = found + width
      index += width
    }
    return 200 - minOf(gaps, 100)
  }
}
