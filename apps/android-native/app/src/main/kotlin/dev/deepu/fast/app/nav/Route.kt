package dev.deepu.fast.app.nav

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef

sealed interface Route {
  val id: String

  data class Pair(override val id: String, val link: String? = null) : Route

  data class Home(override val id: String) : Route

  data class Thread(override val id: String, val ref: ThreadRef) : Route

  data class Web(override val id: String, val environmentId: EnvironmentId, val path: String, val title: String) : Route

  companion object {
    private const val SEP = '\u001F'

    fun encode(route: Route): String =
      when (route) {
        is Pair -> listOfNotNull("pair", route.id, route.link)
        is Home -> listOf("home", route.id)
        is Thread -> listOf("thread", route.id, route.ref.environmentId.value, route.ref.threadId.value)
        is Web -> listOf("web", route.id, route.environmentId.value, route.path, route.title)
      }.joinToString(SEP.toString())

    fun decode(raw: String): Route {
      val parts = raw.split(SEP)
      return when (parts[0]) {
        "pair" -> Pair(parts[1], parts.getOrNull(2))
        "home" -> Home(parts[1])
        "thread" -> Thread(parts[1], ThreadRef(EnvironmentId(parts[2]), ThreadId(parts[3])))
        "web" -> Web(parts[1], EnvironmentId(parts[2]), parts[3], parts[4])
        else -> error("Unknown route $raw")
      }
    }
  }
}
