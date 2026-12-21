package dev.deepu.fast.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import dev.deepu.fast.core.runtime.NetworkEvent

internal class NetworkMonitor(
  private val manager: ConnectivityManager,
  private val onEvent: (NetworkEvent) -> Unit,
) {
  private var active: Network? = null
  private var registered = false

  private val callback =
    object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) {
        if (active == network) return
        active = network
        onEvent(NetworkEvent.Available)
      }

      override fun onLost(network: Network) {
        if (active != network) return
        val current = manager.activeNetwork
        if (current != null && current != network) {
          active = current
          onEvent(NetworkEvent.Available)
        } else {
          active = null
          onEvent(NetworkEvent.Unavailable)
        }
      }
    }

  fun start() {
    if (registered) return
    val current = manager.activeNetwork
    val usable = current != null && manager.getNetworkCapabilities(current)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    active = if (usable) current else null
    if (!usable) onEvent(NetworkEvent.Unavailable)
    try {
      manager.registerDefaultNetworkCallback(callback)
      registered = true
    } catch (_: SecurityException) {
      active = current
      if (!usable) onEvent(NetworkEvent.Available)
    } catch (_: RuntimeException) {
      active = current
      if (!usable) onEvent(NetworkEvent.Available)
    }
  }

  fun stop() {
    if (!registered) return
    registered = false
    try {
      manager.unregisterNetworkCallback(callback)
    } catch (_: IllegalArgumentException) {
    }
  }

  companion object {
    fun install(context: Context, onEvent: (NetworkEvent) -> Unit): NetworkMonitor? {
      val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
      return NetworkMonitor(manager, onEvent).also(NetworkMonitor::start)
    }
  }
}
