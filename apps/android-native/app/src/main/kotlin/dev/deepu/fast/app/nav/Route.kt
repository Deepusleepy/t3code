package dev.deepu.fast.app.nav

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef

sealed interface Route {
  val id: String

  data class Pair(override val id: String, val link: String? = null) : Route

  data class Home(override val id: String) : Route

  data class Thread(override val id: String, val ref: ThreadRef) : Route

  /** [shared] is text another app shared, put into the draft once. */
  data class NewThread(override val id: String, val shared: String? = null) : Route

  data class Unsupported(override val id: String, val title: String) : Route

  data class HostNotPaired(override val id: String) : Route

  data class Archived(override val id: String) : Route
  data class Settings(override val id: String) : Route

  data class Host(override val id: String, val environment: EnvironmentId) : Route

  data class Licenses(override val id: String) : Route

  companion object {
    private const val SEP = '\u001F'

    fun encode(route: Route): String =
      when (route) {
        is Pair -> listOfNotNull("pair", route.id, route.link)
        is Home -> listOf("home", route.id)
        is Thread -> listOf("thread", route.id, route.ref.environmentId.value, route.ref.threadId.value)
        is NewThread -> listOfNotNull("new-thread", route.id, route.shared?.replace(SEP, ' '))
        is Unsupported -> listOf("unsupported", route.id, route.title)
        is HostNotPaired -> listOf("host-not-paired", route.id)
        is Archived -> listOf("archived", route.id)
        is Settings -> listOf("settings", route.id)
        is Host -> listOf("host", route.id, route.environment.value)
        is Licenses -> listOf("licenses", route.id)
      }.joinToString(SEP.toString())

    fun decode(raw: String): Route {
      val parts = raw.split(SEP)
      return when (parts[0]) {
        "pair" -> Pair(parts[1], parts.getOrNull(2))
        "home" -> Home(parts[1])
        "thread" -> Thread(parts[1], ThreadRef(EnvironmentId(parts[2]), ThreadId(parts[3])))
        "new-thread" -> NewThread(parts[1], parts.getOrNull(2))
        "unsupported" -> Unsupported(parts[1], parts[2])
        "host-not-paired" -> HostNotPaired(parts[1])
        "archived" -> Archived(parts[1])
        "settings" -> Settings(parts[1])
        "host" -> Host(parts[1], EnvironmentId(parts[2]))
        "licenses" -> Licenses(parts[1])
        else -> Home(parts.getOrElse(1) { "0" })
      }
    }
  }
}
