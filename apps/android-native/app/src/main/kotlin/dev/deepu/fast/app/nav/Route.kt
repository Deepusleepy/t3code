package dev.deepu.fast.app.nav

import androidx.compose.runtime.Immutable
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.changes.ChangeScope
import dev.deepu.fast.core.files.Workspace

@Immutable
sealed interface ThreadAnchor {
  data class Message(val id: MessageId) : ThreadAnchor
  data class Item(val id: ItemId) : ThreadAnchor
}

enum class RootTab(val key: String) { Chats("home"), Inbox("inbox"), Pulls("pulls"), Usage("usage"), Issues("issues"), Schedules("schedules"), Settings("settings") }

enum class AdminPage(val title: String) {
  Workflows("Workflow runs"), Access("Access & Devices"), Mcp("MCP servers"), Providers("Providers"),
  Projects("Projects"), SourceControl("Source control"),
}

sealed interface Route {
  val id: String

  /** The thread this screen is, or shows something of. */
  val within: ThreadRef?
    get() =
      when (this) {
        is Thread -> ref
        is Terminal -> ThreadRef(workspace.environment, workspace.thread)
        is Changes -> ThreadRef(workspace.environment, workspace.thread)
        is Files -> ThreadRef(workspace.environment, workspace.thread)
        is File -> ThreadRef(workspace.environment, workspace.thread)
        else -> null
      }

  /** The pairing form. [thread] is the link it was opened for, waiting right below it. */
  data class Pair(override val id: String, val thread: ThreadRef? = null) : Route

  data class Home(override val id: String, val tab: RootTab = RootTab.Chats, val selected: ThreadRef? = null) : Route

  data class Thread(override val id: String, val ref: ThreadRef, val anchor: ThreadAnchor? = null) : Route

  data class NewThread(override val id: String, val draft: String) : Route

  data class Unsupported(override val id: String, val title: String) : Route

  /** A link to [thread], whose host is not paired yet. */
  data class HostNotPaired(override val id: String, val thread: ThreadRef) : Route

  data class Archived(override val id: String) : Route

  data class Terminal(override val id: String, val workspace: Workspace, val worktree: String? = null, val terminalId: String? = null) : Route

  data class Usage(override val id: String, val environmentId: EnvironmentId? = null, val returnToThread: Boolean = false) : Route

  data class Connect(override val id: String) : Route

  enum class SettingsPage(val key: String) {
    Index("settings"), Appearance("appearance"), Computers("computers"), Notifications("notifications"),
    General("general"), Rows("rows"), Navigation("navigation"), CustomizeTabs("customize-tabs"), Chat("chat"), Keyboard("keyboard"),
    Voice("voice"), Threads("threads"), Scheduled("scheduled"), Widgets("widgets"), Source("source"),
    Worktrees("worktrees"), Diffs("diffs"), Maintenance("maintenance"), About("about"), Archive("archive"),
  }

  data class Settings(override val id: String, val page: SettingsPage = SettingsPage.Index) : Route

  data class Admin(override val id: String, val page: AdminPage) : Route

  data class Host(override val id: String, val environment: EnvironmentId, val peers: Boolean = false) : Route

  data class Labs(override val id: String) : Route

  data class Licenses(override val id: String) : Route

  data class Changes(override val id: String, val workspace: Workspace, val scope: ChangeScope = ChangeScope.Turn()) : Route

  data class Files(override val id: String, val workspace: Workspace, val project: String?, val branch: String?) : Route

  /** [path] is relative to [workspace] when inside it. Lines count from 1. */
  data class File(override val id: String, val workspace: Workspace, val path: String, val project: String?, val line: Int? = null, val endLine: Int? = null) : Route

  companion object {
    /** [route] as separate fields, so an id restores exactly whatever characters it holds. */
    fun encode(route: Route): List<String> =
      when (route) {
        is Pair -> listOfNotNull("pair", route.id, route.thread?.environmentId?.value, route.thread?.threadId?.value)
        is Home -> listOfNotNull(if (route.tab == RootTab.Settings) "settings-tab" else route.tab.key, route.id, route.selected?.environmentId?.value, route.selected?.threadId?.value)
        is Usage -> listOfNotNull("usage-page", route.id, route.returnToThread.toString(), route.environmentId?.value)
        is Connect -> listOf("connect", route.id)
        is Terminal -> listOf("terminal", route.id) + fieldsOf(route.workspace) + listOf(route.worktree.orEmpty(), route.terminalId.orEmpty())
        is Thread -> listOf("thread", route.id, route.ref.environmentId.value, route.ref.threadId.value) + when (val anchor = route.anchor) {
          is ThreadAnchor.Message -> listOf("message", anchor.id.value)
          is ThreadAnchor.Item -> listOf("item", anchor.id.value)
          null -> emptyList()
        }
        is NewThread -> listOf("new-thread", route.id, route.draft)
        is Unsupported -> listOf("unsupported", route.id, route.title)
        is HostNotPaired -> listOf("host-not-paired", route.id, route.thread.environmentId.value, route.thread.threadId.value)
        is Archived -> listOf("archived", route.id)
        is Settings -> listOf("settings", route.id, route.page.key)
        is Admin -> listOf("admin", route.id, route.page.name)
        is Host -> listOf(if (route.peers) "linked-computers" else "host", route.id, route.environment.value)
        is Labs -> listOf("labs", route.id)
        is Licenses -> listOf("licenses", route.id)
        is Changes -> listOf("changes", route.id) + fieldsOf(route.workspace) + when (val scope = route.scope) {
          is ChangeScope.Turn -> listOfNotNull("turn", scope.number?.toString())
          ChangeScope.Uncommitted -> listOf("uncommitted")
          ChangeScope.Branch -> listOf("branch")
        }
        is Files -> listOf("files", route.id) + fieldsOf(route.workspace) + listOf(route.project.orEmpty(), route.branch.orEmpty())
        is File -> listOf("file", route.id) + fieldsOf(route.workspace) + listOf(route.path, route.project.orEmpty(), route.line?.toString().orEmpty(), route.endLine?.toString().orEmpty())
      }

    /** Null for a route this build did not write, such as one an earlier build saved before an update. */
    fun decode(fields: List<String>): Route? {
      val id = fields.getOrNull(1) ?: return null
      val given = fields.drop(2)
      return when (fields[0]) {
        "pair" -> if (given.isEmpty()) Pair(id) else threadOf(given)?.let { Pair(id, it) }
        "usage-page" -> if (given.size in 1..2) given[0].toBooleanStrictOrNull()?.let { Usage(id, given.getOrNull(1)?.let(::EnvironmentId), it) } else null
        "connect" -> Connect(id)
        "terminal" -> if (given.size in 3..5 && given.take(3).none(String::isBlank))
          Terminal(id, workspaceOf(given), given.getOrNull(3)?.ifEmpty { null }, given.getOrNull(4)?.ifEmpty { null }) else null
        "thread" -> {
          val anchor = when {
            given.size == 2 -> null
            given.size != 4 || given[3].isBlank() -> return null
            given[2] == "message" -> ThreadAnchor.Message(MessageId(given[3]))
            given[2] == "item" -> ThreadAnchor.Item(ItemId(given[3]))
            else -> return null
          }
          threadOf(given.take(2))?.let { Thread(id, it, anchor) }
        }
        "new-thread" -> when {
          given.size == 1 -> NewThread(id, given[0])
          given.size == 2 && given[1].toBooleanStrictOrNull() != null -> NewThread(id, given[0])
          else -> null
        }
        "unsupported" -> given.singleOrNull()?.let { Unsupported(id, it) }
        "host-not-paired" -> threadOf(given)?.let { HostNotPaired(id, it) }
        "archived" -> Archived(id)
        "settings-tab" -> Home(id, RootTab.Settings, threadOf(given))
        "settings" -> if (given.isEmpty()) Settings(id) else
          SettingsPage.entries.find { it.key == given.singleOrNull() }?.let { Settings(id, it) }
        "appearance" -> Settings(id, SettingsPage.Appearance)
        "computers" -> Settings(id, SettingsPage.Computers)
        "admin" -> AdminPage.entries.find { it.name == given.singleOrNull() }?.let { Admin(id, it) }
        "host", "linked-computers" -> given.singleOrNull()?.let { Host(id, EnvironmentId(it), fields[0] == "linked-computers") }
        "labs" -> Labs(id)
        "licenses" -> Licenses(id)
        "changes" -> {
          if (given.size !in 4..5 || given.take(3).any(String::isBlank)) return null
          val scope = when {
            given.size == 5 && given[3] == "turn" -> ChangeScope.Turn(given[4].toLongOrNull()?.takeIf { it > 0 } ?: return null)
            given.size != 4 -> return null
            given[3] == "turn" -> ChangeScope.Turn()
            given[3] == "uncommitted" -> ChangeScope.Uncommitted
            given[3] == "branch" -> ChangeScope.Branch
            else -> return null
          }
          Changes(id, workspaceOf(given), scope)
        }
        "files" -> if (given.size == 5) Files(id, workspaceOf(given), given[3].ifEmpty { null }, given[4].ifEmpty { null }) else null
        "file" -> if (given.size == 7) File(id, workspaceOf(given), given[3], given[4].ifEmpty { null }, given[5].toIntOrNull(), given[6].toIntOrNull()) else null
        else -> RootTab.entries.firstOrNull { it.key == fields[0] }?.let { Home(id, it, threadOf(given)) }
      }
    }

    private fun threadOf(fields: List<String>): ThreadRef? = if (fields.size == 2) ThreadRef(EnvironmentId(fields[0]), ThreadId(fields[1])) else null

    private fun fieldsOf(workspace: Workspace) = listOf(workspace.environment.value, workspace.thread.value, workspace.root)

    private fun workspaceOf(fields: List<String>) = Workspace(EnvironmentId(fields[0]), ThreadId(fields[1]), fields[2])
  }
}
