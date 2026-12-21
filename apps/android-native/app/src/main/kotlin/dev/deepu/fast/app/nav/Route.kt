package dev.deepu.fast.app.nav

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.files.Workspace

sealed interface Route {
  val id: String

  data class Pair(override val id: String, val link: String? = null) : Route

  data class Home(override val id: String) : Route

  data class Thread(override val id: String, val ref: ThreadRef) : Route

  data class NewThread(override val id: String) : Route

  data class Unsupported(override val id: String, val title: String) : Route

  data class HostNotPaired(override val id: String) : Route

  data class Archived(override val id: String) : Route
  data class Settings(override val id: String) : Route

  data class Host(override val id: String, val environment: EnvironmentId) : Route

  data class Licenses(override val id: String) : Route

  data class Files(override val id: String, val workspace: Workspace, val project: String?, val branch: String?) : Route

  /** [path] is relative to [workspace] when inside it. Lines count from 1. */
  data class File(override val id: String, val workspace: Workspace, val path: String, val project: String?, val line: Int? = null, val endLine: Int? = null) : Route

  companion object {
    private const val SEP = '\u001F'

    fun encode(route: Route): String =
      when (route) {
        is Pair -> listOfNotNull("pair", route.id, route.link)
        is Home -> listOf("home", route.id)
        is Thread -> listOf("thread", route.id, route.ref.environmentId.value, route.ref.threadId.value)
        is NewThread -> listOf("new-thread", route.id)
        is Unsupported -> listOf("unsupported", route.id, route.title)
        is HostNotPaired -> listOf("host-not-paired", route.id)
        is Archived -> listOf("archived", route.id)
        is Settings -> listOf("settings", route.id)
        is Host -> listOf("host", route.id, route.environment.value)
        is Licenses -> listOf("licenses", route.id)
        is Files -> listOf("files", route.id) + parts(route.workspace) + listOf(route.project.orEmpty(), route.branch.orEmpty())
        is File -> listOf("file", route.id) + parts(route.workspace) + listOf(route.path, route.project.orEmpty(), route.line?.toString().orEmpty(), route.endLine?.toString().orEmpty())
      }.joinToString(SEP.toString())

    fun decode(raw: String): Route {
      val parts = raw.split(SEP)
      return when (parts[0]) {
        "pair" -> Pair(parts[1], parts.getOrNull(2))
        "home" -> Home(parts[1])
        "thread" -> Thread(parts[1], ThreadRef(EnvironmentId(parts[2]), ThreadId(parts[3])))
        "new-thread" -> NewThread(parts[1])
        "unsupported" -> Unsupported(parts[1], parts[2])
        "host-not-paired" -> HostNotPaired(parts[1])
        "archived" -> Archived(parts[1])
        "settings" -> Settings(parts[1])
        "host" -> Host(parts[1], EnvironmentId(parts[2]))
        "licenses" -> Licenses(parts[1])
        "files" -> Files(parts[1], workspace(parts), parts[5].ifEmpty { null }, parts[6].ifEmpty { null })
        "file" -> File(parts[1], workspace(parts), parts[5], parts[6].ifEmpty { null }, parts[7].toIntOrNull(), parts[8].toIntOrNull())
        else -> Home(parts.getOrElse(1) { "0" })
      }
    }

    private fun parts(workspace: Workspace) = listOf(workspace.environment.value, workspace.thread.value, workspace.root)

    private fun workspace(parts: List<String>) = Workspace(EnvironmentId(parts[2]), ThreadId(parts[3]), parts[4])
  }
}
