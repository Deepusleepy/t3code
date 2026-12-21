package dev.deepu.fast.app.nav

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef

sealed interface Route {
  val id: String

  data class Pair(override val id: String, val link: String? = null) : Route

  data class Home(override val id: String) : Route

  data class Thread(override val id: String, val ref: ThreadRef) : Route

  data class Unsupported(override val id: String, val title: String) : Route

  data class HostNotPaired(override val id: String) : Route

  data class Archived(override val id: String) : Route

  companion object {
    private const val SEP = '\u001F'

    fun encode(route: Route): String =
      when (route) {
        is Pair -> listOfNotNull("pair", route.id, route.link)
        is Home -> listOf("home", route.id)
        is Thread -> listOf("thread", route.id, route.ref.environmentId.value, route.ref.threadId.value)
        is Unsupported -> listOf("unsupported", route.id, route.title)
        is HostNotPaired -> listOf("host-not-paired", route.id)
        is Archived -> listOf("archived", route.id)
      }.joinToString(SEP.toString())

    fun decode(raw: String): Route {
      val parts = raw.split(SEP)
      return when (parts[0]) {
        "pair" -> Pair(parts[1], parts.getOrNull(2))
        "home" -> Home(parts[1])
        "thread" -> Thread(parts[1], ThreadRef(EnvironmentId(parts[2]), ThreadId(parts[3])))
        "unsupported" -> Unsupported(parts[1], parts[2])
        "host-not-paired" -> HostNotPaired(parts[1])
        "archived" -> Archived(parts[1])
        else -> Home(parts.getOrElse(1) { "0" })
      }
    }
  }
}
