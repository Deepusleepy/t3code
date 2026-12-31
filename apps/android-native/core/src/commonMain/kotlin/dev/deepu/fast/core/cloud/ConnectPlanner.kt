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

object ConnectPlanner {
  fun reconcile(
    saved: Collection<ConnectRoute>,
    account: CloudAccount?,
    discovered: Collection<CloudEnvironment>,
    cellular: Boolean = false,
    tunnelFailed: Set<EnvironmentId> = emptySet(),
  ): ConnectPlan {
    val links = discovered.associateBy { it.id }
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
    val grouped = routes.groupBy { it.id }.mapValues { (id, entries) ->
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
