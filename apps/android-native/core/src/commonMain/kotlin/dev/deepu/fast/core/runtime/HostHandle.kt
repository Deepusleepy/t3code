package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.allows
import dev.deepu.fast.core.auth.routeAddress
import dev.deepu.fast.core.auth.routesPairedAt
import dev.deepu.fast.core.facts.RouteHint
import kotlinx.coroutines.flow.StateFlow

interface HostHandle {
  val model: StateFlow<HostModel>
  fun addRoute(address: String)
  fun removeRoute(origin: String)
  fun reconnect()
}

data class HostModel(val routes: List<HostRoute>, val activeOrigin: String?, val edit: RouteEdit = RouteEdit.Idle) {
  /**
   * The addresses [hints] advertise that this host could take as a route: readable, not already a
   * route, and not plain http for a host paired over https. Adding one still proves it is the same host.
   */
  fun suggestions(hints: List<RouteHint>): List<RouteHint> {
    val paired = routes.firstOrNull { it.paired }?.let { routeAddress(it.origin) }
    val seen = routes.mapTo(HashSet()) { it.origin }
    return hints.filter { hint ->
      val origin = routeAddress(hint.url) ?: return@filter false
      (paired == null || paired.allows(origin)) && seen.add(origin.value)
    }
  }
}

/** The routes that pairing this host again at [origin], one of them, would drop: a sign-in made there may not use them. */
fun HostModel.droppedByPairingAt(origin: Origin): List<HostRoute> {
  val kept = routesPairedAt(origin, routes.map { it.origin })
  return routes.filter { it.origin !in kept }
}

data class HostRoute(val origin: String, val kind: RouteKind, val paired: Boolean, val state: RouteState = RouteState.Standby)

enum class RouteKind { Lan, Tailnet, Tunnel, Other }
enum class RouteState { Standby, Active, WrongHost, Unreachable, Blocked }
enum class RouteEdit { Idle, Checking, Added, Removed, InvalidAddress, Duplicate, WrongHost, Unreachable, WouldDowngrade, LastRoute, Missing, StorageFailed }
