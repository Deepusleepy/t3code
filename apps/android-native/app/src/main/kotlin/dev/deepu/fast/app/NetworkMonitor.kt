package dev.deepu.fast.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import dev.deepu.fast.core.runtime.NetworkEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

internal class NetworkMonitor(
  private val manager: ConnectivityManager,
  private val onEvent: (NetworkEvent) -> Unit,
  private val onMetered: (Boolean) -> Unit,
  private val app: FastApp? = null,
  private val onRouteChange: (Boolean) -> Unit = {},
  private val onSlow: (Boolean) -> Unit = {},
) {
  private val lock = Any()
  private var callback: Listener? = null

  private inner class Listener : ConnectivityManager.NetworkCallback() {
    val main = CoroutineScope(SupervisorJob() + Dispatchers.Main + reportFailure)
    private var active: Network? = null
    private var preferTunnel = false
    private var metered = false
    private var slow = false
    private var validated = false

    fun sync(network: Network?, caps: NetworkCapabilities?, initial: Boolean = false, previous: Network? = null) {
      val nextValidated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
      val nextMetered = caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
      val nextSlow = isSlowBandwidth(caps)
      val nextTunnel = nextMetered || caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
      val routeChanged: Boolean
      val meteredChanged: Boolean
      val slowChanged: Boolean
      val validatedBecameReady: Boolean
      val event: NetworkEvent?
      synchronized(lock) {
        if (callback !== this || previous != null && previous != active) return
        routeChanged = initial || preferTunnel != nextTunnel
        meteredChanged = initial || metered != nextMetered
        slowChanged = initial || slow != nextSlow
        val handleChanged = active != network
        validatedBecameReady = !initial && network != null && !handleChanged && !routeChanged && nextValidated && !validated
        event = when {
          initial && network != null -> null
          network == null -> NetworkEvent.Unavailable
          handleChanged || routeChanged -> NetworkEvent.Available
          else -> null
        }
        validated = nextValidated
        active = network
        preferTunnel = nextTunnel
        metered = nextMetered
        slow = nextSlow
      }
      if (routeChanged) onRouteChange(nextTunnel)
      if (meteredChanged) onMetered(nextMetered)
      if (slowChanged) onSlow(nextSlow)
      if (event != null) {
        onEvent(event)
        if (event == NetworkEvent.Available && app != null) {
          main.launch { app.retryConnectStartup() }
        }
      } else if (validatedBecameReady && app != null) {
        main.launch { app.connect.retryStartup() }
      }
    }

    override fun onAvailable(network: Network) {
      sync(network, manager.getNetworkCapabilities(network))
    }

    override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
      sync(network, capabilities, previous = network)
    }

    override fun onLost(network: Network) {
      val current = manager.activeNetwork?.takeUnless { it == network }
      sync(current, current?.let(manager::getNetworkCapabilities), previous = network)
    }
  }

  fun start() {
    val listener = synchronized(lock) {
      if (callback != null) return
      Listener().also { callback = it }
    }
    val current = manager.activeNetwork
    val caps = current?.let(manager::getNetworkCapabilities)
    val usable = current != null && caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != false
    listener.sync(current.takeIf { usable }, caps, initial = true)
    try {
      manager.registerDefaultNetworkCallback(listener)
      if (synchronized(lock) { callback !== listener }) {
        unregister(listener)
        return
      }
    } catch (_: RuntimeException) {
      if (!usable) onEvent(NetworkEvent.Available)
    }
  }

  fun stop() {
    val listener = synchronized(lock) {
      val current = callback ?: return
      callback = null
      current
    }
    listener.main.cancel()
    unregister(listener)
  }

  private fun unregister(listener: Listener) {
    try {
      manager.unregisterNetworkCallback(listener)
    } catch (_: IllegalArgumentException) {
    }
  }

  companion object {
    private const val SLOW_DOWN_KBPS = 1_000
    private const val SLOW_UP_KBPS = 500

    @Volatile var cellular = false
      private set
    @Volatile var metered = false
      private set
    @Volatile var slowLink = false
      private set
    val conserveData: Boolean
      get() = metered || slowLink

    private fun isSlowBandwidth(caps: NetworkCapabilities?): Boolean {
      if (caps == null) return false
      val down = caps.linkDownstreamBandwidthKbps
      val up = caps.linkUpstreamBandwidthKbps
      return down in 1..SLOW_DOWN_KBPS || up in 1..SLOW_UP_KBPS
    }

    fun install(
      context: Context,
      onEvent: (NetworkEvent) -> Unit,
      onMetered: (Boolean) -> Unit,
      onSlow: (Boolean) -> Unit = {},
    ): NetworkMonitor? {
      val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
      val app = context.applicationContext as? FastApp
      return NetworkMonitor(
        manager,
        onEvent,
        onMetered = { value ->
          metered = value
          onMetered(value)
        },
        app = app,
        onRouteChange = { cellular = it },
        onSlow = { value ->
          slowLink = value
          onSlow(value)
        },
      ).also(NetworkMonitor::start)
    }
  }
}
