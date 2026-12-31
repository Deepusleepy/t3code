package dev.deepu.fast.core.access

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.PairingLinks
import dev.deepu.fast.core.auth.PairingParse
import dev.deepu.fast.core.cloud.CloudResponse
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.HttpTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

private const val TIME = "2031-05-04T10:30:00.000Z"
private const val ADMIN = """{"authenticated":true,"sessionId":"self","scopes":[],"permissions":["access:read","access:write","orchestration:read","orchestration:operate","terminal:read","relay:configure"]}"""
private const val CLIENT = """{"sessionId":"other","subject":"browser","client":{"label":"Laptop","deviceType":"desktop","os":"Linux"},"method":"dpop-access-token","current":false,"connected":true,"issuedAt":"$TIME","expiresAt":"$TIME","lastConnectedAt":null,"scopes":["access:write"],"permissions":[]}"""
private const val LINK = """{"id":"one","subject":"pair","scopes":["orchestration:read"],"createdAt":"$TIME","expiresAt":"$TIME"}"""
private const val SNAPSHOT = """{"version":1,"revision":1,"type":"snapshot","payload":{"clientSessions":[$CLIENT],"pairingLinks":[$LINK]}}"""
private const val ISSUED = """{"id":"two","credential":"Q&A=","expiresAt":"$TIME"}"""

@OptIn(ExperimentalCoroutinesApi::class)
class AccessAdminTest {
  private val desk = EnvironmentId("desk")
  private val phone = EnvironmentId("phone")
  private val thread = ThreadId("t")
  private val changes = MutableSharedFlow<String>(extraBufferCapacity = 4)
  private val calls = mutableListOf<Pair<String, String>>()
  private var session = ADMIN
  private var post: suspend (HttpRequest) -> HttpResponse = { HttpResponse(200, """{"revoked":true}""") }
  private var shareId = 0
  private var registration: ServerRegistration? = null

  private fun host(id: EnvironmentId) = AccessHost(id, id.value, Origin("https", id.value, null), HttpTransport {
    calls += it.url to it.body.orEmpty()
    if (it.method == "GET") HttpResponse(200, session) else post(it)
  }, object : AccessRpc {
    override fun events() = changes.onStart { emit(SNAPSHOT) }
    override suspend fun call(method: String, payload: String): String {
      calls += method to payload
      return when (method) {
        "guestShare.list" -> """{"shares":[]}"""
        "guestShare.create" -> {
          shareId++
          """{"url":"https://desk/guest#token$shareId","share":{"id":"s$shareId","host":"desk","guestName":null,"messages":[],"createdAt":"$TIME","expiresAt":"$TIME"}}"""
        }
        "orchestration.dispatchCommand" -> """{"sequence":7}"""
        else -> error("Unexpected call")
      }
    }
  }, registration)

  private fun TestScope.store(ids: List<EnvironmentId> = listOf(desk)) =
    AccessAdminStore(backgroundScope, { ids.map(::host) }, { "command" })

  @Test fun hostedPairingKeepsTheCodeInTheFragmentAndTargetsTheAdvertisedMachine() {
    val raw = """{"httpBaseUrl":"https://desk.test/","status":"available","reachability":"public","compatibility":{"hostedHttpsApp":"compatible"}}"""
    val endpoint = assertNotNull(PairingEndpoint.advertised(raw))
    val url = AccessWire.credential(ISSUED, endpoint).url
    assertTrue(url.startsWith("https://app.t3.codes/pair?host="))
    assertFalse("token" in url.substringBefore('#'))
    assertEquals("desk.test", (PairingLinks.parse(url) as PairingParse.Ok).target.origin.host)
    assertNull(PairingEndpoint.advertised(raw.replace("available", "unavailable")))
    assertNull(PairingEndpoint.advertised(raw.replace("public", "loopback")))
  }

  @Test fun modernPermissionsOverrideLegacyScopesAndUnknownNamesNeverGrantAccess() {
    val legacy = """{"authenticated":true,"auth":{},"scopes":["orchestration:read","review:write"]}"""
    val old = AccessWire.session(legacy)
    assertTrue(Permission.FilesRead in old.effective)
    assertEquals(setOf(Permission.Read), old.delegatable)
    assertFalse(Permission.FilesRead in AccessWire.session(legacy.replace("{}", """{"serverUpdateScope":"environment:maintain"}""")).effective)
    val current = AccessWire.session("""{"authenticated":true,"scopes":["access:write"],"permissions":["new","review:write"]}""")
    assertTrue(current.effective.isEmpty())
    assertFails { AccessWire.session(ADMIN.replace("true", "false")) }
    assertFails { AccessWire.session(ADMIN.replace("permissions", """permissions":[],"permissions""")) }
    val snapshot = AccessWire.event(SNAPSHOT, null)
    assertTrue(snapshot.clients.single().permissions.isEmpty())
    val removed = AccessWire.event("""{"version":1,"revision":2,"type":"clientRemoved","payload":{"sessionId":"other"}}""", snapshot)
    assertTrue(removed.clients.isEmpty())
    val shares = AccessWire.shares("""{"shares":[{"threadId":"t","shareId":"s","title":"Old","guestName":"A"}]}""")
    assertNull(shares.single().expiresAt)
  }

  @Test fun openingIsDemandGatedAndRevokesStayOnTheChosenMachine() = runTest {
    val store = store(listOf(desk, phone))
    assertTrue(calls.isEmpty())
    store.open()
    store.open()
    runCurrent()
    assertEquals(4, calls.size)
    store.revokeClient(desk, "other")
    store.revokeLink(desk, "one")
    runCurrent()
    assertEquals("https://desk/api/auth/clients/revoke" to """{"sessionId":"other"}""", calls.last())
    store.revokeLink(phone, "one")
    runCurrent()
    assertEquals("https://phone/api/auth/pairing-links/revoke" to """{"id":"one"}""", calls.last())
    assertTrue(store.state.value.getValue(desk).clients.isEmpty())
    assertEquals(1, store.state.value.getValue(phone).clients.size)
    assertTrue(store.state.value.getValue(phone).links.isEmpty())
    store.exit()
    runCurrent()
    assertEquals(0, changes.subscriptionCount.value)
    assertTrue(store.state.value.isEmpty())
  }

  @Test fun missingGrantsSelfRevokeAndWiderDelegationNeverReachTheWire() = runTest {
    session = """{"authenticated":true,"scopes":["access:write"],"permissions":[]}"""
    val store = store()
    store.open()
    runCurrent()
    store.mint(desk, setOf(Permission.Read))
    store.revokeClient(desk, "other")
    store.createGuest(desk, thread, "Title")
    runCurrent()
    assertEquals(1, calls.size)
    assertNotNull(store.state.value.getValue(desk).error)
    session = ADMIN.replace("self", "other")
    store.refresh()
    runCurrent()
    val count = calls.size
    store.revokeClient(desk, "other")
    store.mint(desk, emptySet())
    store.mint(desk, setOf(Permission.FilesWrite))
    runCurrent()
    assertEquals(count, calls.size)
  }

  @Test fun onlyCreationReturnsTheSecretAndStreamRemovalClearsIt() = runTest {
    val store = store()
    store.open()
    runCurrent()
    val grant = assertNotNull(store.state.value.getValue(desk).grant)
    assertFalse(Permission.RelayConfigure in grant.full)
    post = { HttpResponse(200, ISSUED) }
    store.mint(desk, grant.readOnly)
    runCurrent()
    assertEquals("https://desk/api/auth/pairing-token" to """{"scopes":["orchestration:read","terminal:read"]}""", calls.last())
    val secret = assertNotNull(store.state.value.getValue(desk).pairing)
    assertEquals(secret.code, (PairingLinks.parse(secret.url) as PairingParse.Ok).target.code)
    assertFalse(secret.toString().contains(secret.code))
    changes.emit("""{"version":1,"revision":2,"type":"pairingLinkUpserted","payload":${LINK.replace("one","two")}}""")
    runCurrent()
    assertNotNull(store.state.value.getValue(desk).pairing)
    changes.emit("""{"version":1,"revision":3,"type":"pairingLinkRemoved","payload":{"id":"two"}}""")
    runCurrent()
    assertNull(store.state.value.getValue(desk).pairing)
  }

  @Test fun lateMutationRepliesNeverCrossAnExitOrRefresh() = runTest {
    val store = store()
    store.open()
    runCurrent()
    for (mint in listOf(true, false)) {
      val reply = CompletableDeferred<HttpResponse>()
      post = { withContext(NonCancellable) { reply.await() } }
      if (mint) store.mint(desk, setOf(Permission.Read)) else store.revokeLink(desk, "one")
      runCurrent()
      assertTrue(store.state.value.getValue(desk).busy)
      store.refresh()
      runCurrent()
      reply.complete(HttpResponse(200, if (mint) ISSUED else """{"revoked":true}"""))
      runCurrent()
      val machine = store.state.value.getValue(desk)
      assertNull(machine.pairing)
      assertEquals("one", machine.links.single().id)
      assertFalse(machine.busy)
    }
  }

  @Test fun closingTheSheetHidesLateCredentialsWithoutLosingPendingLinks() = runTest {
    val store = store()
    store.open()
    runCurrent()
    val reply = CompletableDeferred<HttpResponse>()
    post = { reply.await() }
    store.mint(desk, setOf(Permission.Read))
    runCurrent()
    store.dismiss(desk)
    reply.complete(HttpResponse(200, ISSUED))
    runCurrent()
    val machine = store.state.value.getValue(desk)
    assertNull(machine.pairing)
    assertFalse(machine.busy)
    assertEquals("one", machine.links.single().id)
  }

  @Test fun guestReplacementRequiresTheSeenShareAndCloseCarriesItsId() = runTest {
    val store = store()
    store.open()
    runCurrent()
    store.createGuest(desk, thread, "Title")
    runCurrent()
    assertEquals("guestShare.create" to """{"threadId":"t"}""", calls.last())
    val first = store.state.value.getValue(desk).shares!!.single()
    store.createGuest(desk, thread, "Title", first.shareId)
    runCurrent()
    val next = assertNotNull(store.state.value.getValue(desk).guest)
    assertEquals("https://desk/guest#token2", next.url)
    val count = calls.size
    store.stopGuest(desk, first)
    runCurrent()
    assertEquals(count, calls.size)
    store.stopGuest(desk, next.share)
    runCurrent()
    assertEquals("orchestration.dispatchCommand" to """{"type":"thread.guest-share.close","commandId":"command","threadId":"t","shareId":"s2"}""", calls[calls.lastIndex - 1])
    assertTrue(store.state.value.getValue(desk).shares!!.isEmpty())
    assertNull(store.state.value.getValue(desk).guest)
  }

  @Test fun failedRevokeIsVisibleAndDeniedAccessFailsClosed() = runTest {
    val store = store()
    store.open()
    runCurrent()
    post = { HttpResponse(200, """{"revoked":false}""") }
    store.revokeClient(desk, "other")
    runCurrent()
    assertNotNull(store.state.value.getValue(desk).error)
    assertEquals(1, store.state.value.getValue(desk).clients.size)
    post = { HttpResponse(403, "sensitive server response") }
    store.revokeLink(desk, "one")
    runCurrent()
    val refused = store.state.value.getValue(desk)
    assertNull(refused.grant)
    assertFalse(assertNotNull(refused.error).contains("sensitive"))
    assertTrue(refused.clients.isEmpty())
    changes.emit(SNAPSHOT)
    runCurrent()
    assertTrue(store.state.value.getValue(desk).clients.isEmpty())
  }

  @Test fun deregistrationUsesTheAccountAndLinkTimestampSeenByTheUser() = runTest {
    registration = ServerRegistration("account", desk, TIME, {
      calls += it.method to it.url
      CloudResponse(HttpResponse(200, """{"ok":true}"""))
    }) { if (it == "account") "test" else null }
    val store = store()
    store.open()
    runCurrent()
    store.deregister(desk)
    runCurrent()
    assertEquals("DELETE" to "https://relay.t3.codes/v1/client/environment-links/desk?linkedAt=2031-05-04T10%3A30%3A00.000Z", calls.last())
    assertFalse(store.state.value.getValue(desk).registered)
  }
}
