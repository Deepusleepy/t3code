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

  val top: Route
    get() = routes.last()

  fun newId(): String = (nextId++).toString()

  fun push(make: (id: String) -> Route) {
    routes = routes + make(newId())
  }

  fun replaceAll(make: (id: String) -> Route): List<String> {
    val dropped = routes.map(Route::id)
    routes = listOf(make(newId()))
    return dropped
  }

  fun pop(): Boolean {
    if (routes.size <= 1) return false
    routes = routes.dropLast(1)
    return true
  }

  companion object {
    val Saver: Saver<BackStack, List<String>> =
      Saver(
        save = { stack -> listOf(stack.nextId.toString()) + stack.routes.map(Route::encode) },
        restore = { saved -> BackStack(saved.drop(1).map(Route::decode), saved.first().toLong()) },
      )
  }
}
