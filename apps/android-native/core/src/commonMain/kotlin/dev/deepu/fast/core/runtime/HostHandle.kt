package dev.deepu.fast.core.runtime

import kotlinx.coroutines.flow.StateFlow

interface HostHandle {
  val model: StateFlow<HostModel>
  fun addRoute(address: String)
  fun removeRoute(origin: String)
  fun reconnect()
}

data class HostModel(val routes: List<HostRoute>, val activeOrigin: String?, val edit: RouteEdit = RouteEdit.Idle)

data class HostRoute(val origin: String, val kind: RouteKind, val paired: Boolean, val state: RouteState = RouteState.Standby)

enum class RouteKind { Lan, Tailnet, Tunnel, Other }
enum class RouteState { Standby, Active, WrongHost, Unreachable, Blocked }
enum class RouteEdit { Idle, Checking, Added, Removed, InvalidAddress, Duplicate, WrongHost, Unreachable, WouldDowngrade, LastRoute, Missing, StorageFailed }
