package dev.deepu.fast.app.nav

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef

sealed interface Route {
  val id: String

  /** The pairing form. [thread] is the link it was opened for, waiting right below it. */
  data class Pair(override val id: String, val thread: ThreadRef? = null) : Route

  data class Home(override val id: String) : Route

  data class Thread(override val id: String, val ref: ThreadRef) : Route

  /** Writing the new thread [draft], on the whole screen when [full] and otherwise over the screen below. */
  data class NewThread(override val id: String, val draft: String, val full: Boolean) : Route

  data class Unsupported(override val id: String, val title: String) : Route

  /** A link to [thread], whose host is not paired yet. */
  data class HostNotPaired(override val id: String, val thread: ThreadRef) : Route

  data class Archived(override val id: String) : Route

  data class Settings(override val id: String) : Route

  data class Host(override val id: String, val environment: EnvironmentId) : Route

  data class Licenses(override val id: String) : Route

  companion object {
    /** [route] as separate fields, so an id restores exactly whatever characters it holds. */
    fun encode(route: Route): List<String> =
      when (route) {
        is Pair -> listOfNotNull("pair", route.id, route.thread?.environmentId?.value, route.thread?.threadId?.value)
        is Home -> listOf("home", route.id)
        is Thread -> listOf("thread", route.id, route.ref.environmentId.value, route.ref.threadId.value)
        is NewThread -> listOf("new-thread", route.id, route.draft, route.full.toString())
        is Unsupported -> listOf("unsupported", route.id, route.title)
        is HostNotPaired -> listOf("host-not-paired", route.id, route.thread.environmentId.value, route.thread.threadId.value)
        is Archived -> listOf("archived", route.id)
        is Settings -> listOf("settings", route.id)
        is Host -> listOf("host", route.id, route.environment.value)
        is Licenses -> listOf("licenses", route.id)
      }

    /** Null for a route this build did not write, such as one an earlier build saved before an update. */
    fun decode(fields: List<String>): Route? {
      val id = fields.getOrNull(1) ?: return null
      val given = fields.drop(2)
      return when (fields[0]) {
        "pair" -> if (given.isEmpty()) Pair(id) else threadOf(given)?.let { Pair(id, it) }
        "home" -> Home(id)
        "thread" -> threadOf(given)?.let { Thread(id, it) }
        "new-thread" -> if (given.size == 2) NewThread(id, given[0], given[1].toBoolean()) else null
        "unsupported" -> given.singleOrNull()?.let { Unsupported(id, it) }
        "host-not-paired" -> threadOf(given)?.let { HostNotPaired(id, it) }
        "archived" -> Archived(id)
        "settings" -> Settings(id)
        "host" -> given.singleOrNull()?.let { Host(id, EnvironmentId(it)) }
        "licenses" -> Licenses(id)
        else -> null
      }
    }

    private fun threadOf(fields: List<String>): ThreadRef? = if (fields.size == 2) ThreadRef(EnvironmentId(fields[0]), ThreadId(fields[1])) else null
  }
}
