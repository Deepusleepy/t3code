package dev.deepu.fast.core.peers

import dev.deepu.fast.core.*
import dev.deepu.fast.core.admin.*
import dev.deepu.fast.core.domain.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*

@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class PeerLinksStoreTest {
  private val request = PeerRequest(ThreadId("thread"), ItemId("item"), "Review")
  private fun PeerRequest.item(status: String = "pending") = TurnItem.LinkRequest(
    ItemHeader(itemId, null, null, null, null, 1, if (status == "pending") ItemStatus.Waiting else ItemStatus.Completed,
      null, Timestamp(1), Timestamp(1), Timestamp.None, false, null),
    reason, takeIf { status == "pending" }, status,
  )
  private val feed = MutableStateFlow(listOf(request.item()))
  private val calls = mutableListOf<String>()
  private var links = """{"links":[{"environmentId":"remote","label":"Studio","access":"full-access","status":"reachable","urls":["https://studio.example"]}]}"""
  private var reply: suspend (String, String) -> String = { _, _ -> "null" }
  private val connection = object : AdminConnection {
    override suspend fun call(method: String, payload: String): String {
      calls.add(method)
      return if (method == "peerLinks.list") links else reply(method, payload)
    }
    override fun subscribe(method: String, payload: String) = emptyFlow<String>()
  }
  private val host = AdminHost(Owner(EnvironmentId("home"), 1), "Home", connection, false,
    canOperate = true, canReadPeers = true, canWritePeers = true, canGrantFullAccess = true)
  private val hosts = MutableStateFlow(host)
  private fun TestScope.store() = PeerLinksStore(this, hosts, StandardTestDispatcher(testScheduler)) { feed }

  @Test fun openObservesOnlyOnDemandAndApprovesExistingOnce() = runTest {
    val store = store()
    assertTrue(calls.isEmpty())
    val old = store.open()
    store.open()
    store.exit(old)
    runCurrent()
    assertEquals(1, feed.subscriptionCount.value)
    reply = { method, payload ->
      assertEquals("peerLinks.answerRequest", method)
      assertEquals("""{"threadId":"thread","turnItemId":"item","answer":{"type":"use-existing","environmentId":"remote"}}""", payload)
      feed.value = listOf(request.item("linked"))
      yield()
      "{}"
    }
    store.approve(request, store.state.value.links.single())
    store.deny(request)
    runCurrent()
    assertTrue(store.state.value.requests.isEmpty())
    assertEquals(PeerAnswer.Linked, store.state.value.outcome)
    assertEquals(1, calls.count { it == "peerLinks.answerRequest" })
    store.exit()
    runCurrent()
    assertEquals(0, feed.subscriptionCount.value)
    assertEquals(0, hosts.subscriptionCount.value)
    assertEquals(PeerLinksState(), store.state.value)
  }

  @Test fun deniedOrStaleCardsCannotBeAnsweredAndDeclineHasNoCredential() = runTest {
    hosts.value = host.copy(canWritePeers = false)
    val store = store()
    store.open()
    runCurrent()
    store.deny(request)
    hosts.value = host
    runCurrent()
    store.deny(request.copy())
    assertFalse(store.state.value.busy)
    reply = { _, payload ->
      assertEquals("""{"threadId":"thread","turnItemId":"item","answer":{"type":"decline"}}""", payload)
      "null"
    }
    store.deny(request)
    runCurrent()
    assertEquals(1, calls.count { it == "peerLinks.answerRequest" })
    store.exit()
  }

  @Test fun answeringDoesNotRequireListingOtherLinks() = runTest {
    hosts.value = host.copy(canOperate = false, canReadPeers = false)
    val store = store()
    store.open()
    runCurrent()
    store.approve(request, "https://studio.example", PeerAccess.Read, "test")
    runCurrent()
    assertEquals(listOf("peerLinks.answerRequest"), calls)
    store.exit()
  }

  @Test fun failedThreadUpdateAfterVoidAnswerKeepsOtherRequests() = runTest {
    val store = store()
    store.open()
    runCurrent()
    links = "invalid"
    val other = request.copy(itemId = ItemId("next"))
    store.approve(request, store.state.value.links.single())
    runCurrent()
    assertNull(store.state.value.outcome)
    feed.value = listOf(other.item(), request.copy(itemId = ItemId("old")).item("failed"))
    runCurrent()
    assertNull(store.state.value.outcome)
    feed.value = listOf(other.item(), request.item("failed"))
    runCurrent()
    assertEquals(PeerAnswer.Failed, store.state.value.outcome)
    assertNotNull(store.state.value.problem)
    assertNull(store.state.value.visibleProblem)
    assertEquals(listOf(other), store.state.value.requests)
    store.deny(request)
    assertEquals(1, calls.count { it == "peerLinks.answerRequest" })
    store.exit()
  }

  @Test fun failedAndRejectedAnswersSurviveRefreshAndHostUpdatesUntilAnotherActionOrDismissal() = runTest {
    for (answer in listOf(PeerAnswer.Failed, PeerAnswer.Rejected)) {
      feed.value = listOf(request.item())
      val store = store()
      store.open()
      runCurrent()
      store.deny(request)
      runCurrent()
      val other = request.copy(itemId = ItemId("other"))
      feed.value = listOf(request.item(answer.name.lowercase()), other.item())
      runCurrent()
      store.refresh()
      runCurrent()
      assertEquals(answer, store.state.value.outcome)
      hosts.value = host.copy(connection = null)
      runCurrent()
      assertEquals(answer, store.state.value.outcome)
      assertNull(store.state.value.visibleProblem)
      hosts.value = host
      runCurrent()
      assertEquals(answer, store.state.value.outcome)
      store.deny(other)
      assertNull(store.state.value.outcome)
      runCurrent()
      feed.value = listOf(other.item(answer.name.lowercase()))
      runCurrent()
      assertEquals(answer, store.state.value.outcome)
      store.exit()
      assertNull(store.state.value.outcome)
    }
  }

  @Test fun pairingOnlyRequiresThePermissionsBeingDelegated() = runTest {
    hosts.value = host.copy(canOperate = false)
    val store = store()
    store.open()
    runCurrent()
    val peer = store.state.value.links.single()
    store.pairLink(peer, PeerAccess.Auto) { _, _, _ -> fail() }
    assertFalse(store.state.value.busy)
    store.pairLink(peer, PeerAccess.Read) { _, _, _ -> fail() }
    runCurrent()
    assertEquals(1, calls.count { it == "peerLinks.pairLink" })
    store.exit()
  }

  @Test fun unconfirmedApprovalsDoNotRepeatOnRefreshOrReconnect() = runTest {
    val store = store()
    store.open()
    runCurrent()
    reply = { _, payload ->
      val answer = payload.fields().child("answer")
      assertEquals("link", answer.text("type"))
      assertEquals("read-only", answer.text("access"))
      assertEquals("test", answer.text("pairingCode"))
      throw AdminFailure(AdminProblem.Unconfirmed)
    }
    store.approve(request, "https://studio.example", PeerAccess.Read, "test")
    runCurrent()
    assertEquals(AdminProblem.Unconfirmed, store.state.value.problem)
    store.deny(request)
    store.refresh()
    runCurrent()
    hosts.value = host.copy(connection = null)
    runCurrent()
    hosts.value = host
    runCurrent()
    assertEquals(1, calls.count { it == "peerLinks.answerRequest" })
    store.exit()
  }

  @Test fun expiredPeerNeedsANewCodeAndAnIdentityBoundLink() = runTest {
    links = links.replace("reachable", "expired")
    val store = store()
    store.open()
    runCurrent()
    val peer = store.state.value.links.single()
    store.approve(request, peer)
    store.relink(peer, " ")
    assertEquals(listOf("peerLinks.list"), calls)
    reply = { method, payload ->
      assertEquals("peerLinks.link", method)
      assertEquals("remote", payload.fields().text("expectedEnvironmentId"))
      assertEquals("full-access", payload.fields().text("access"))
      links = links.replace("expired", "reachable")
      """{"environmentId":"remote","access":"full-access"}"""
    }
    store.relink(peer, "one-time")
    runCurrent()
    assertEquals(PeerStatus.Reachable, store.state.value.links.single().status)
    assertFalse(store.state.value.toString().contains("one-time"))
    store.exit()
  }

  @Test fun pairingRefusesWrongIdentitiesAndExitCancelsOutstandingWrites() = runTest {
    val store = store()
    store.open()
    runCurrent()
    val peer = store.state.value.links.single()
    reply = { _, _ -> """{"type":"credential","environmentId":"wrong"}""" }
    store.pairClient(peer) { _, _, _ -> fail() }
    runCurrent()
    assertEquals(AdminProblem.Invalid, store.state.value.problem)
    store.refresh()
    runCurrent()
    var cancelled = false
    reply = { _, _ -> try { awaitCancellation() } finally { cancelled = true } }
    store.pairLink(store.state.value.links.single(), PeerAccess.Read) { _, _, _ -> fail() }
    runCurrent()
    store.exit()
    runCurrent()
    assertTrue(cancelled)
    assertEquals(PeerLinksState(), store.state.value)
  }
}
