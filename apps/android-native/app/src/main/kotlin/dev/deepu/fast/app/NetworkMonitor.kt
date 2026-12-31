package dev.deepu.fast.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.sqlite.driver.AndroidSQLiteDriver
import dev.deepu.fast.core.persist.UserStore
import dev.deepu.fast.core.runtime.NetworkEvent
import dev.deepu.fast.core.runtime.Startup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal class NetworkMonitor(
  private val manager: ConnectivityManager,
  private val onEvent: (NetworkEvent) -> Unit,
  private val onMetered: (Boolean) -> Unit,
  private val onRouteChange: (Boolean) -> Unit = {},
) {
  private val lock = Any()
  private var active: Network? = null
  private var registered = false

  private var preferTunnel = false

  private fun route(capabilities: NetworkCapabilities?): Boolean {
    val next = capabilities != null && (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
      !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    if (next == preferTunnel) return false
    preferTunnel = next
    onRouteChange(next)
    return true
  }

  private val callback =
    object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) {
        val emit =
          synchronized(lock) {
            if (active == network) false
            else {
              active = network
              route(manager.getNetworkCapabilities(network))
              true
            }
          }
        if (emit) onEvent(NetworkEvent.Available)
      }

      override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
        val changed = synchronized(lock) {
          if (network != active) return
          route(capabilities)
        }
        onMetered(!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        if (changed) onEvent(NetworkEvent.Available)
      }

      override fun onLost(network: Network) {
        val event =
          synchronized(lock) {
            if (active != network) null
            else {
              val current = manager.activeNetwork
              if (current != null && current != network) {
                active = current
                route(manager.getNetworkCapabilities(current))
                NetworkEvent.Available
              } else {
                active = null
                route(null)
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
      val caps = current?.let(manager::getNetworkCapabilities)
      route(caps)
      usable = current != null && caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != false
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
    @Volatile var cellular = false
      private set

    fun install(context: Context, onEvent: (NetworkEvent) -> Unit, onMetered: (Boolean) -> Unit): NetworkMonitor? {
      val app = context.applicationContext as? FastApp
      val main = CoroutineScope(Dispatchers.Main + reportFailure)
      if (app != null) main.launch {
        app.firstFrame.await()
        app.core.startup.first { it == Startup.Ready }
        app.connect.start {
          UserStore.connectSelections(AndroidSQLiteDriver(), app.getDatabasePath("user.db").path)
        }
      }
      val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
      return NetworkMonitor(manager, { event ->
        onEvent(event)
        if (event == NetworkEvent.Available && app != null && app.firstFrame.isCompleted) {
          main.launch { app.connect.retryStartup() }
        }
      }, onMetered) { cellular = it }.also(NetworkMonitor::start)
    }
  }
}
