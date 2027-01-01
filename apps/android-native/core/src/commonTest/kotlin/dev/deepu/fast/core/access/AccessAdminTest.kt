package dev.deepu.fast.core.access

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.PairingLinks
import dev.deepu.fast.core.auth.PairingParse
import dev.deepu.fast.core.cloud.Membership
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.HttpTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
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
  private var expiresAt = TIME
  private var config = """{"settings":{"guestSharingEnabled":true}}"""
  private val share get() = if (shareId == 0) "null" else
    """{"id":"s$shareId","host":"desk","guestName":null,"messages":[],"createdAt":"$TIME","expiresAt":"$expiresAt"}"""
  private var registration: ServerRegistration? = null

  private fun host(id: EnvironmentId) = AccessHost(id, id.value, Origin("https", id.value, null), HttpTransport {
    calls += it.url to it.body.orEmpty()
    when {
      it.url.endsWith("/api/auth/session") -> HttpResponse(200, session)
      it.url.endsWith("/api/orchestration/shell?compactShell=1&compactIds=1") -> {
        assertEquals("GET", it.method)
        assertTrue("x-t3-orchestration-protocol" to "2" in it.headers)
        HttpResponse(200, """{"compactShell":true,"snapshotSequence":7,"threads":[{"id":"t","projectId":"p","title":"Title","createdAt":"$TIME"},{"id":"old","projectId":"p","title":"Old","createdAt":"2020-01-01T00:00:00Z"}]}""")
      }
      else -> post(it)
    }
  }, object : AccessRpc {
    override fun events() = changes.onStart { emit(SNAPSHOT) }
    override suspend fun call(method: String, payload: String): String {
      calls += method to payload
      return when (method) {
        "server.getConfig" -> config
        "orchestration.getThreadProjection" -> {
          assertEquals("""{"threadId":"t","fields":[]}""", payload)
          """{"thread":{"id":"t","title":"Title","guestShare":$share}}"""
        }
        "guestShare.create" -> {
          shareId++
          """{"url":"https://desk/guest#token$shareId","share":$share}"""
        }
        "orchestration.dispatchCommand" -> {
          shareId = 0
          """{"sequence":7}"""
        }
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
    val nullable = SNAPSHOT.replace(""""lastConnectedAt":null,""", "").replace(""""id":"one"""", """"id":"one","connectDeviceRequest":null,"permissions":null""")
    val decoded = AccessWire.event(nullable, null)
    assertNull(decoded.clients.single().lastConnectedAt)
    assertEquals(setOf(Permission.Read), decoded.links.single().permissions)
    assertEquals(old, AccessWire.session(legacy.replace(""""auth":{}""", """"permissions":null,"auth":{"serverUpdateScope":null}""")))
  }

  @Test fun openingIsDemandGatedAndRevokesStayOnTheChosenMachine() = runTest {
    val store = store(listOf(desk, phone))
    assertTrue(calls.isEmpty())
    store.open()
    store.open()
    runCurrent()
    assertEquals(2, calls.count { it.first.endsWith("/session") })
    store.refresh()
    runCurrent()
    store.exit()
    runCurrent()
    assertEquals(2, changes.subscriptionCount.value)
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

  @Test fun unannouncedPairingSurvivesUnrelatedUpdatesAndFailedRevokeCanRetry() = runTest {
    val store = store()
    store.open()
    runCurrent()
    post = { HttpResponse(200, ISSUED) }
    store.mint(desk, setOf(Permission.Read))
    runCurrent()
    changes.emit("""{"version":1,"revision":2,"type":"clientRemoved","payload":{"sessionId":"other"}}""")
    runCurrent()
    assertEquals("two", store.state.value.getValue(desk).pairing?.id)
    post = { HttpResponse(200, """{"revoked":false}""") }
    store.revokeLink(desk, "two")
    runCurrent()
    assertEquals("two", store.state.value.getValue(desk).pairing?.id)
    post = { HttpResponse(200, """{"revoked":true}""") }
    store.revokeLink(desk, "two")
    runCurrent()
    assertNull(store.state.value.getValue(desk).pairing)
    assertEquals(2, calls.count { it.first.endsWith("/pairing-links/revoke") })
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

  @Test fun operatorCanStopWithoutAccessManagement() = runTest {
    session = """{"authenticated":true,"permissions":["access:read","orchestration:read","orchestration:operate"]}"""
    assertTrue(AccessWire.session(session).canStop)
    shareId = 1
    val store = store()
    store.open()
    runCurrent()
    val current = assertNotNull(store.state.value.getValue(desk).shares).single()
    store.stopGuest(desk, current)
    runCurrent()
    assertEquals(0, shareId)
    store.revokeLink(desk, "one")
    store.createGuest(desk, thread, "Title")
    runCurrent()
    assertTrue(calls.none { it.first == "guestShare.create" || it.first.endsWith("/revoke") })
  }

  @Test fun changedLinksRequireAnotherConfirmationBeforeCreateReplaceOrClose() = runTest {
    val store = store()
    store.open()
    runCurrent()
    shareId = 1
    store.createGuest(desk, thread, "Title")
    runCurrent()
    val first = assertNotNull(store.state.value.getValue(desk).shares).single()
    assertEquals("s1", first.shareId)
    shareId = 2
    store.createGuest(desk, thread, "Title", first.shareId)
    runCurrent()
    val second = store.state.value.getValue(desk).shares!!.single()
    assertEquals("s2", second.shareId)
    shareId = 3
    store.stopGuest(desk, second)
    runCurrent()
    assertEquals("s3", store.state.value.getValue(desk).shares!!.single().shareId)
    assertTrue(calls.none { it.first == "guestShare.create" || it.first == "orchestration.dispatchCommand" })
    assertNotNull(store.state.value.getValue(desk).error)
  }

  @Test fun expiredLinksAreInactiveAndMissingOptionalShareFieldsAreSafe() = runTest {
    val projection = """{"thread":{"id":"t","title":"Title","guestShare":{"id":"share","expiresAt":null}}}"""
    val item = assertNotNull(AccessWire.share(projection, thread))
    assertNull(item.expiresAt)
    assertNull(item.guestName)
    assertFails { AccessWire.share(projection, ThreadId("another")) }
    shareId = 1
    expiresAt = "2020-01-01T00:00:00Z"
    val store = store()
    store.open()
    runCurrent()
    assertTrue(assertNotNull(store.state.value.getValue(desk).shares).isEmpty())
  }

  @Test fun labsAndConnectMustStillAllowCreation() = runTest {
    val store = store()
    store.open()
    runCurrent()
    assertNotNull(store.state.value.getValue(desk).shares)
    config = """{"settings":{"guestSharingEnabled":false}}"""
    store.createGuest(desk, thread, "Title")
    runCurrent()
    assertNotNull(store.state.value.getValue(desk).error)
    config = """{"settings":{"guestSharingEnabled":true},"managedPolicy":{"limits":{"connect":false}}}"""
    store.refresh()
    runCurrent()
    store.createGuest(desk, thread, "Title")
    runCurrent()
    assertTrue(calls.none { it.first == "guestShare.create" })
  }

  @Test fun guestReplacementRequiresTheSeenShareAndCloseRefreshesTheProjection() = runTest {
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
    assertEquals("orchestration.dispatchCommand" to """{"type":"thread.guest-share.close","commandId":"command","threadId":"t"}""", calls[calls.lastIndex - 1])
    assertTrue(store.state.value.getValue(desk).shares!!.isEmpty())
    assertNull(store.state.value.getValue(desk).guest)
  }

  @Test fun failedRevokeIsVisibleAndDenialOnlyStopsTheAffectedHost() = runTest {
    val store = store(listOf(desk, phone))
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
    assertEquals(1, changes.subscriptionCount.value)
    assertFalse(assertNotNull(refused.error).contains("sensitive"))
    assertTrue(refused.clients.isEmpty())
    changes.emit("""{"version":1,"revision":2,"type":"pairingLinkRemoved","payload":{"id":"one"}}""")
    runCurrent()
    assertTrue(store.state.value.getValue(desk).clients.isEmpty())
    assertTrue(store.state.value.getValue(phone).links.isEmpty())
    assertNotNull(store.state.value.getValue(phone).grant)
  }

  @Test fun checkingTheExactRegistrationNeverRemovesTheLink() = runTest {
    var confirmations = 0
    var ok = false
    val original = ServerRegistration(desk, Membership("account", 1)) { _, _ -> error("stale") }
    val replacement = ServerRegistration(desk, Membership("account", 2)) { _, _ -> confirmations++; ok }
    registration = original
    val store = store()
    store.open()
    runCurrent()
    registration = replacement
    store.refresh()
    runCurrent()
    store.verifyRegistration(original, { error("unused") }, "test")
    runCurrent()
    assertEquals(0, confirmations)
    store.verifyRegistration(replacement, { error("unused") }, "test")
    runCurrent()
    assertTrue(store.state.value.getValue(desk).registered)
    assertNotNull(store.state.value.getValue(desk).error)
    ok = true
    store.verifyRegistration(replacement, { error("unused") }, "test")
    runCurrent()
    assertSame(replacement, store.state.value.getValue(desk).registration)
    assertNull(store.state.value.getValue(desk).error)
    assertEquals(2, confirmations)
  }
}
