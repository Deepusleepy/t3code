package dev.deepu.fast.core.cloud

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.kind
import dev.deepu.fast.core.persist.CredentialRef
import dev.deepu.fast.core.runtime.RouteKind

enum class Provenance { Direct, Learned, PairedOverConnect, ManagedTunnel }

data class Membership(val accountId: String, val linkedAtMs: Long)

data class ConnectRoute(
  val id: EnvironmentId,
  val origin: Origin,
  val source: Provenance,
  val membership: Membership? = null,
  val credential: CredentialRef? = null,
) {
  init {
    when (source) {
      Provenance.Direct -> require(membership == null)
      Provenance.Learned -> Unit
      Provenance.PairedOverConnect, Provenance.ManagedTunnel -> require(membership != null)
    }
  }
}

class ConnectPlan internal constructor(
  val routes: Map<EnvironmentId, List<ConnectRoute>>,
  val removed: List<ConnectRoute>,
  val deleteCredentials: Set<CredentialRef>,
  val hidden: Set<EnvironmentId>,
)

internal fun Origin.reachableFromDevice(hostOnly: Origin? = null): Boolean {
  if (this == hostOnly || (scheme != "http" && scheme != "https")) return false
  val name = host.removeSuffix(".")
  if (name == "localhost" || name.endsWith(".localhost")) return false
  if (name.startsWith("[")) {
    val address = name.removeSurrounding("[", "]").trimStart('0', ':')
    if (address.isEmpty() || address == "1") return false
    if (!address.startsWith("ffff:")) return true
    val mapped = address.removePrefix("ffff:")
    if ('.' in mapped) return !mapped.localIpv4()
    return mapped.substringBefore(':').toIntOrNull(16) !in 0x7f00..0x7fff && mapped.trim('0', ':').isNotEmpty()
  }
  return !name.localIpv4()
}

private fun String.localIpv4(): Boolean {
  if (firstOrNull()?.isDigit() != true) return false
  val parts = split('.').map { it.toLongOrNull() ?: return false }
  return parts.all { it == 0L } ||
    if (parts.size == 1) parts.single() in 0x7f000000L..0x7fffffffL else parts.first() == 127L
}

object ConnectPlanner {
  fun reconcile(
    saved: Collection<ConnectRoute>,
    account: CloudAccount?,
    discovered: Collection<CloudEnvironment>,
    cellular: Boolean = false,
    tunnelFailed: Set<EnvironmentId> = emptySet(),
    hostOnly: Origin? = null,
  ): ConnectPlan {
    val links = discovered.filter { it.origin.reachableFromDevice(it.hostOnly ?: hostOnly) }.associateBy { it.id }
    val routes = linkedSetOf<ConnectRoute>()
    val tunnels = mutableSetOf<EnvironmentId>()
    val removed = mutableListOf<ConnectRoute>()
    for (route in saved.distinct()) {
      val link = links[route.id]
      val keep = route.membership == null || (account != null && route.membership.accountId == account.userId &&
        route.membership.linkedAtMs == link?.linkedAtMs &&
        (route.source != Provenance.ManagedTunnel || route.origin == link.origin))
      if (keep && (route.source != Provenance.ManagedTunnel || tunnels.add(route.id))) routes.add(route)
      else removed.add(route)
    }
    if (account != null) {
      for (link in links.values) {
        if (link.id !in tunnels) {
          routes.add(ConnectRoute(link.id, link.origin, Provenance.ManagedTunnel, Membership(account.userId, link.linkedAtMs)))
        }
      }
    }
    val grouped = routes.filter { it.origin.reachableFromDevice(links[it.id]?.hostOnly ?: hostOnly) }.groupBy { it.id }.mapValues { (id, entries) ->
      entries.sortedBy {
        when {
          it.source == Provenance.ManagedTunnel -> if (id in tunnelFailed) 4 else if (cellular) 0 else 3
          cellular && it.origin.kind == RouteKind.Lan -> 2
          else -> 1
        }
      }
    }
    val deleted = removed.mapNotNull { it.credential }.toSet() - routes.mapNotNull { it.credential }.toSet()
    return ConnectPlan(grouped, removed, deleted, removed.map { it.id }.toSet() - grouped.keys)
  }

  fun signOut(saved: Collection<ConnectRoute>) = reconcile(saved, null, emptyList())
}
