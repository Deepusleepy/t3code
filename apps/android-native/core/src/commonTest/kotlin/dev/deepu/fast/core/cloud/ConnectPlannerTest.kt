package dev.deepu.fast.core.cloud

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.persist.CredentialRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConnectPlannerTest {
  private val account = CloudAccount("owner", "sid")
  private val mac = EnvironmentId("mac")
  private val lan = ConnectRoute(mac, Origin("http", "192.168.1.7", 3773), Provenance.Direct, credential = CredentialRef("lan"))
  private val tail = lan.copy(origin = Origin("https", "mac.ts.net", null))
  private val link = CloudEnvironment(mac, "Mac", Origin("https", "mac.example", null), 42)
  private val membership = Membership("owner", 42)
  private val paired = ConnectRoute(mac, lan.origin, Provenance.PairedOverConnect, membership, CredentialRef("paired"))
  private val learned = paired.copy(source = Provenance.Learned, origin = tail.origin)

  @Test fun eitherPairingOrderPreservesOneEnvironmentAndTwoAuthoritiesAtTheSameAddress() {
    val cloud = ConnectPlanner.reconcile(emptyList(), account, listOf(link)).routes.getValue(mac)
    val direct = lan.copy(origin = link.origin)
    for (routes in listOf(listOf(direct), cloud + direct, listOf(direct) + cloud)) {
      val merged = ConnectPlanner.reconcile(routes, account, listOf(link, link))
      assertEquals(setOf(mac), merged.routes.keys)
      assertEquals(listOf(direct, cloud.single()), merged.routes.getValue(mac))
      assertTrue(merged.removed.isEmpty())
    }
  }

  @Test fun cellularPrefersTheTunnelUntilItFails() {
    val saved = listOf(lan, tail)
    fun routes(cellular: Boolean, failed: Set<EnvironmentId> = emptySet()) =
      ConnectPlanner.reconcile(saved, account, listOf(link), cellular, failed).routes.getValue(mac)
    assertEquals(lan, routes(false).first())
    assertEquals(Provenance.ManagedTunnel, routes(true).first().source)
    assertEquals(listOf(tail, lan), routes(true, setOf(mac)).take(2))
  }

  @Test fun crossDeviceRoutesExcludeLocalAndHostOnlyOriginsWithoutRevokingDirectGrants() {
    val privateLan = Origin("http", "172.28.112.5", 3774)
    val local = listOf("localhost", "LOCALHOST.", "test.localhost.", "127.0.0.1", "::1", "127.0.0.2", "127.1", "0.0.0.0", "[::]", "[::1]",
      "[0:0:0:0:0:0:0:1]", "[::ffff:7f00:1]", "[::ffff:127.0.0.1]", "[::ffff:0:0]")
    val saved = local.map { lan.copy(origin = Origin("http", it, 3773)) } + lan.copy(origin = privateLan) + tail + lan
    val plan = ConnectPlanner.reconcile(saved, account, listOf(link))
    assertEquals(listOf(privateLan, tail.origin, lan.origin, link.origin), plan.routes.getValue(mac).map { it.origin })
    assertTrue(plan.deleteCredentials.isEmpty())
    assertTrue(ConnectPlanner.reconcile(emptyList(), account, listOf(link.copy(origin = Origin("https", "[::1]", null)))).routes.isEmpty())
  }

  @Test fun switchUnlinkAndRelinkRemoveOnlyGrantsFromTheOldMembership() {
    val other = link.copy(id = EnvironmentId("cloud"))
    val independent = listOf(lan, tail, tail.copy(source = Provenance.Learned))
    val saved = ConnectPlanner.reconcile(independent + paired + learned, account, listOf(link, other)).routes.values.flatten()
    val out = ConnectPlanner.signOut(saved)
    assertEquals(setOf(other.id), out.hidden)
    assertEquals(independent, out.routes.getValue(mac))
    for (plan in listOf(out, ConnectPlanner.reconcile(saved, account, emptyList()),
      ConnectPlanner.reconcile(saved, account.copy(userId = "other"), listOf(link)),
      ConnectPlanner.reconcile(saved, account, listOf(link.copy(linkedAtMs = 43))))) {
      assertEquals(setOf(CredentialRef("paired")), plan.deleteCredentials)
      assertTrue(plan.routes.getValue(mac).containsAll(independent))
      assertTrue(plan.removed.containsAll(listOf(paired, learned)))
    }
    val shared = paired.copy(credential = lan.credential)
    assertTrue(ConnectPlanner.signOut(listOf(lan, shared)).deleteCredentials.isEmpty())
  }

  @Test fun deviceCodeMatchesTheHostAlphabet() {
    assertEquals("2345-YZ23", deviceCode("ABCD-_ghmore"))
  }
}
