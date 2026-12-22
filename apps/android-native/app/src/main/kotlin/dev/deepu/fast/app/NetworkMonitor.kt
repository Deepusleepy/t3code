package dev.deepu.fast.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import dev.deepu.fast.core.runtime.NetworkEvent

internal class NetworkMonitor(
  private val manager: ConnectivityManager,
  private val onEvent: (NetworkEvent) -> Unit,
  private val onMetered: (Boolean) -> Unit,
) {
  private val lock = Any()
  private var active: Network? = null
  private var registered = false

  private val callback =
    object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) {
        val emit =
          synchronized(lock) {
            if (active == network) false
            else {
              active = network
              true
            }
          }
        if (emit) onEvent(NetworkEvent.Available)
      }

      override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
        onMetered(!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))

      override fun onLost(network: Network) {
        val event =
          synchronized(lock) {
            if (active != network) null
            else {
              val current = manager.activeNetwork
              if (current != null && current != network) {
                active = current
                NetworkEvent.Available
              } else {
                active = null
                NetworkEvent.Unavailable
              }
            }
          }
        if (event != null) onEvent(event)
      }
    }

  fun start() {
    val current: Network?
    val usable: Boolean
    synchronized(lock) {
      if (registered) return
      current = manager.activeNetwork
      usable = current != null && manager.getNetworkCapabilities(current)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != false
      active = if (usable) current else null
    }
    if (!usable) onEvent(NetworkEvent.Unavailable)
    try {
      manager.registerDefaultNetworkCallback(callback)
      synchronized(lock) { registered = true }
    } catch (_: SecurityException) {
      synchronized(lock) { active = current }
      if (!usable) onEvent(NetworkEvent.Available)
    } catch (_: RuntimeException) {
      synchronized(lock) { active = current }
      if (!usable) onEvent(NetworkEvent.Available)
    }
  }

  fun stop() {
    val wasRegistered =
      synchronized(lock) {
        if (!registered) false
        else {
          registered = false
          true
        }
      }
    if (!wasRegistered) return
    try {
      manager.unregisterNetworkCallback(callback)
    } catch (_: IllegalArgumentException) {
    }
  }

  companion object {
    fun install(context: Context, onEvent: (NetworkEvent) -> Unit, onMetered: (Boolean) -> Unit): NetworkMonitor? {
      val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
      return NetworkMonitor(manager, onEvent, onMetered).also(NetworkMonitor::start)
    }
  }
}
