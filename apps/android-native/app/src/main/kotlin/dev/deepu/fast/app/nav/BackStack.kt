package dev.deepu.fast.app.nav

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue

@Stable
class BackStack(initial: List<Route>, private var nextId: Long) {
  var routes by mutableStateOf(initial)
    private set

  var popping by mutableStateOf(false)
    private set

  val top: Route
    get() = routes.last()

  fun newId(): String = (nextId++).toString()

  fun push(make: (id: String) -> Route) {
    popping = false
    routes = routes + make(newId())
  }

  /** Puts [route] in the place of the top one, which has the same id. */
  fun change(route: Route) {
    routes = routes.dropLast(1) + route
  }

  fun replaceAll(make: (id: String) -> Route): List<String> {
    popping = false
    val dropped = routes.map(Route::id)
    routes = listOf(make(newId()))
    return dropped
  }

  fun putUnder(make: (id: String) -> Route) {
    routes = listOf(make(newId())) + routes
  }

  fun pop(): Boolean {
    if (routes.size <= 1) return false
    popping = true
    routes = routes.dropLast(1)
    return true
  }

  companion object {
    val Saver: Saver<BackStack, List<Any>> =
      Saver(
        save = { stack -> listOf<Any>(stack.nextId) + stack.routes.map { ArrayList(Route.encode(it)) } },
        restore = { saved ->
          val nextId = saved.firstOrNull() as? Long
          val routes = saved.drop(1).map { route -> (route as? List<*>)?.filterIsInstance<String>()?.let(Route::decode) }
          val orphan = routes.withIndex().any { (index, route) ->
            (route is Route.Changes || route is Route.Terminal) && (routes.getOrNull(index - 1) as? Route.Thread)?.ref != route.within
          }
          if (nextId == null || routes.isEmpty() || null in routes || orphan) null else BackStack(routes.filterNotNull(), nextId)
        },
      )
  }
}
