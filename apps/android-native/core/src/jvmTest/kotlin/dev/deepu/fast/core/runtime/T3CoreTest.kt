package dev.deepu.fast.core.runtime

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.Grant
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.ProofKeyLost
import dev.deepu.fast.core.auth.ProofKeys
import dev.deepu.fast.core.auth.SessionAuthority
import dev.deepu.fast.core.auth.TokenBinding
import dev.deepu.fast.core.engine.ConnectFailure
import dev.deepu.fast.core.engine.Link
import dev.deepu.fast.core.engine.LinkEvents
import dev.deepu.fast.core.engine.StreamAsk
import dev.deepu.fast.core.engine.LinkState
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.WireConnector
import dev.deepu.fast.core.fakehost.CommandLedger
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.auth.PairFailure
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.TransportUnreachable
import dev.deepu.fast.core.net.WireListener
import dev.deepu.fast.core.net.WireSocket
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.persist.DatabaseFiles
import dev.deepu.fast.core.persist.JvmDatabaseFiles
import dev.deepu.fast.core.persist.Registration
import dev.deepu.fast.core.persist.withConnection
import dev.deepu.fast.core.present.ApprovalCard
import dev.deepu.fast.core.present.MessageAuthor
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadStatus
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@OptIn(ExperimentalCoroutinesApi::class)
class T3CoreTest {
  private val env = EnvironmentId(FakeWorld.ENVIRONMENT)

  private suspend fun TestScope.paired(): CoreRig {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    return rig
  }

  private fun CoreRig.visits(): List<String?> = world.ledger.committed.values.filter { it.string("type") == "thread.visit" }.map { it.string("threadId") }

  private fun CoreRig.openConnections(): Int = host.connections.count { it.open }

  private val descriptor = HttpResponse(200, """{"environmentId":"${FakeWorld.ENVIRONMENT}","label":"host","orchestrationProtocolVersion":2}""")

  @Test
  fun aStalledLocalAddressDoesNotHoldUpTheTunnelOrKeepDialingAfterHandoff() = runTest {
    val rig = CoreRig(this)
    var stuck = false
    var waiting = 0
    val lanWs = FakeWorld.ORIGIN.replace("http://", "ws://")
    rig.http = HttpTransport { request ->
      if (stuck && request.url.startsWith(FakeWorld.ORIGIN)) {
        waiting++
        try {
          kotlinx.coroutines.awaitCancellation()
        } finally {
          waiting--
        }
      }
      rig.host.execute(request)
    }
    rig.sockets = WireSocketFactory { url, headers, listener ->
      if (stuck && url.startsWith(lanWs)) {
        waiting++
        var closed = false
        object : WireSocket {
          override fun send(text: String) = false
          override fun close() {
            if (!closed) {
              closed = true
              waiting--
            }
          }
          override fun cancel() = close()
        }
      } else {
        rig.host.open(url, headers, listener)
      }
    }
    rig.start()
    rig.pair()
    rig.pass()
    val routes = checkNotNull(rig.core.host(env))
    val tunnel = "https://away.example"
    routes.addRoute(tunnel)
    rig.pass()
    stuck = true
    rig.core.network(NetworkEvent.Available)
    rig.pass(10)
    assertEquals(1, waiting)
    rig.core.network(NetworkEvent.Unavailable)
    rig.pass(10)
    assertEquals(0, waiting)
    rig.core.network(NetworkEvent.Available)
    rig.pass(200)
    assertEquals(tunnel, routes.model.value.activeOrigin)
    assertEquals(0, waiting)
    assertEquals(1, rig.openConnections())
    rig.assertQuiet()
  }

  @Test
  fun aStalledNonLanRouteFailsOverWithinHeadStartInsteadOfWaitingFullTimeout() = runTest {
    val rig = CoreRig(this)
    var stuck = false
    val tunnelA = "https://slow-tail.example"
    val tunnelB = "https://fast-tunnel.example"
    rig.sockets = WireSocketFactory { url, headers, listener ->
      if (stuck && url.startsWith("wss://slow-tail.example")) {
        object : WireSocket {
          override fun send(text: String) = false
          override fun close() = Unit
          override fun cancel() = Unit
        }
      } else {
        rig.host.open(url, headers, listener)
      }
    }
    rig.start()
    assertIs<PairResult.Paired>(rig.core.pair(FakeWorld.PAIRING_LINK.replace(FakeWorld.ORIGIN, tunnelA)))
    rig.pass()
    val routes = checkNotNull(rig.core.host(env))
    routes.addRoute(tunnelB)
    rig.pass()
    stuck = true
    rig.core.network(NetworkEvent.Available)
    rig.pass(300)
    assertEquals(tunnelB, routes.model.value.activeOrigin)
    assertEquals(1, rig.openConnections())
    rig.assertQuiet()
  }

  @Test
  fun aProxyRefusalDoesNotSignOutTheOtherRoutes() = runTest {
    val rig = CoreRig(this)
    var proxyRefusing = false
    val primaryWs = FakeWorld.ORIGIN.replace("http://", "ws://")
    rig.sockets = WireSocketFactory { url, headers, listener ->
      if (proxyRefusing && url.startsWith(primaryWs)) {
        listener.onClosed(null, 403)
        object : WireSocket {
          override fun send(text: String) = false
          override fun close() = Unit
          override fun cancel() = Unit
        }
      } else {
        rig.host.open(url, headers, listener)
      }
    }
    rig.start()
    rig.pair()
    rig.pass()
    val routes = checkNotNull(rig.core.host(env))
    val alternate = "https://alternate.example"
    routes.addRoute(alternate)
    rig.pass()
    proxyRefusing = true
    rig.host.onHttp {
      if (it.url.endsWith("/environment")) descriptor else HttpResponse(403, "")
    }
    routes.reconnect()
    rig.pass()
    assertEquals(alternate, routes.model.value.activeOrigin)
    assertEquals(SessionModel.Renewing, rig.core.environments.value.single().session)
    rig.assertQuiet()
  }

  @Test
  fun handoffChecksIdentityBeforeRenewalAndRemembersTheWinnerAcrossRestarts() = runTest {
    val rig = paired()
    val routes = checkNotNull(rig.core.host(env))
    val tunnel = "https://away.example"
    val lan = FakeWorld.ORIGIN
    routes.addRoute(tunnel)
    rig.pass()
    assertEquals(listOf(lan, tunnel), routes.model.value.routes.map { it.origin })
    val visits = mutableListOf<String>()
    rig.host.onHttp { request ->
      visits.add(request.url)
      when {
        request.url.startsWith(lan) -> HttpResponse(200, """{"environmentId":"other","label":"other","orchestrationProtocolVersion":2}""")
        request.url.endsWith("/oauth/token") -> HttpResponse(200, """{"access_token":"renewed","token_type":"DPoP","expires_in":3600}""")
        else -> descriptor
      }
    }
    rig.wallAheadMs += 3_600_000
    rig.core.network(NetworkEvent.Available)
    rig.pass()
    val path = "/.well-known/t3/environment"
    assertEquals(listOf("$lan/oauth/token", lan + path, "$tunnel/oauth/token", tunnel + path), visits)
    assertEquals(tunnel, routes.model.value.activeOrigin)
    assertEquals(RouteState.WrongHost, routes.model.value.routes.first().state)
    assertEquals(tunnel, rig.core.environments.value.single().origin)
    assertTrue(rig.host.connections.last().url.startsWith("wss://away.example/"))
    assertEquals(1, rig.openConnections())
    visits.clear()
    rig.restart()
    rig.pass()
    assertEquals(emptyList(), visits)
    assertEquals(LinkStatus.Online, rig.core.environments.value.single().link)
    val restored = checkNotNull(rig.core.host(env))
    rig.host.onHttp { descriptor }
    restored.removeRoute(tunnel)
    rig.pass()
    assertEquals(lan, restored.model.value.activeOrigin)
    assertEquals(1, rig.openConnections())
    restored.removeRoute(lan)
    rig.pass()
    assertEquals(RouteEdit.LastRoute, restored.model.value.edit)
    rig.restart()
    rig.pass()
    assertEquals(listOf(lan), rig.core.host(env)!!.model.value.routes.map { it.origin })
    rig.assertQuiet()
  }

  @Test
  fun httpsGrantBlocksDowngradesEvenAfterItsOriginalRouteIsRemoved() = runTest {
    val rig = CoreRig(this)
    rig.start()
    val original = "https://desktop.test"
    assertIs<PairResult.Paired>(rig.core.pair(FakeWorld.PAIRING_LINK.replace(FakeWorld.ORIGIN, original)))
    rig.pass()
    val handle = checkNotNull(rig.core.host(env))
    val visits = mutableListOf<HttpRequest>()
    rig.host.onHttp {
      visits.add(it)
      if (it.url.startsWith("https://other.")) HttpResponse(200, """{"environmentId":"other","label":"other","orchestrationProtocolVersion":2}""") else descriptor
    }
    for (bad in listOf("http://192.168.1.2", "http://100.64.0.4", "http://tail.ts.net.example", "http://[fd7a:115c:a1e1::1]")) {
      handle.addRoute(bad)
      rig.pass()
      assertEquals(RouteEdit.WouldDowngrade, handle.model.value.edit)
    }
    assertTrue(visits.isEmpty())
    handle.addRoute("https://other.test")
    rig.pass()
    assertEquals(RouteEdit.WrongHost, handle.model.value.edit)
    assertTrue(visits.single().headers.isEmpty() && visits.single().body == null)
    val tail = "http://laptop.private.ts.net:3773"
    handle.addRoute(tail)
    rig.pass()
    handle.removeRoute(original)
    rig.pass()
    assertEquals(tail, handle.model.value.activeOrigin)
    rig.restart()
    rig.pass()
    val again = checkNotNull(rig.core.host(env))
    assertEquals(tail, again.model.value.activeOrigin)
    again.addRoute("http://192.168.1.2")
    rig.pass()
    assertEquals(RouteEdit.WouldDowngrade, again.model.value.edit)
    assertEquals(listOf(tail), again.model.value.routes.map { it.origin })
    rig.assertQuiet()
  }

  @Test
  fun aQueuedMessageStillNamesItsSenderWhenTheThreadComesBackFromTheCache() = runTest {
    val rig = paired()
    val busy = rig.ref(2)
    val sender = ThreadId("thread-sender")
    val first = rig.screen(busy)
    rig.pass(1_000)
    rig.world.ask(busy.threadId.value, listOf("rq-busy" to "Run ls?"))
    rig.world.queue(busy.threadId.value, listOf("Rebase first"), paused = false, JsonObject(mapOf("createdBy" to JsonPrimitive("agent"), "creationSource" to JsonPrimitive("mcp"), "senderThreadId" to JsonPrimitive(sender.value))))
    rig.pass(1_000)
    val queued = listOf("Rebase first" to MessageAuthor.Agent(sender, null, null))
    assertEquals(queued, first.model.queue.messages.map { it.text to it.author })
    first.leave()
    rig.pass(30_000)
    rig.kill()
    rig.host.faults.httpDown = true
    rig.host.refuseUpgrades = 503
    rig.start()
    val again = rig.screen(busy)
    rig.pass(1_000)
    assertEquals(queued, again.model.queue.messages.map { it.text to it.author })
  }

  @Test
  fun reusedLanAddressMarksWrongHostWithoutSigningOutWhenTokenExpired() = runTest {
    val rig = paired()
    rig.wallAheadMs += 3_600_000
    val requests = mutableListOf<HttpRequest>()
    rig.host.onHttp {
      requests.add(it)
      if (it.url.endsWith("/.well-known/t3/environment")) {
        HttpResponse(200, """{"environmentId":"other","label":"other","orchestrationProtocolVersion":2}""")
      } else {
        HttpResponse(401, """{"error":"invalid_credential"}""")
      }
    }
    rig.restart()
    rig.pass()
    assertEquals(listOf("${FakeWorld.ORIGIN}/oauth/token", "${FakeWorld.ORIGIN}/.well-known/t3/environment"), requests.map { it.url })
    assertTrue(requests.last().headers.isEmpty() && requests.last().body == null)
    assertEquals(1, rig.host.connections.size)
    assertEquals(LinkStatus.Offline, rig.core.environments.value.single().link)
    assertEquals(SessionModel.Renewing, rig.core.environments.value.single().session)
    assertEquals(RouteState.WrongHost, rig.core.host(env)!!.model.value.routes.single().state)
  }

  @Test
  fun reusedLanAddressWithValidTokenDetectsWrongHostOnUpgradeRefusalWithoutSigningOut() = runTest {
    val rig = paired()
    val requests = mutableListOf<HttpRequest>()
    rig.host.refuseUpgrades = 401
    rig.host.onHttp {
      requests.add(it)
      HttpResponse(200, """{"environmentId":"other","label":"other","orchestrationProtocolVersion":2}""")
    }
    rig.restart()
    rig.pass()
    assertEquals(listOf("${FakeWorld.ORIGIN}/.well-known/t3/environment"), requests.map { it.url })
    assertEquals(LinkStatus.Offline, rig.core.environments.value.single().link)
    assertEquals(SessionModel.Renewing, rig.core.environments.value.single().session)
    assertEquals(RouteState.WrongHost, rig.core.host(env)!!.model.value.routes.single().state)
  }

  @Test
  fun aThreadStopsSayingCurrentAsSoonAsTheNetworkGoesOrChanges() = runTest {
    val rig = paired()
    val screen = rig.screen(rig.ref(0))
    rig.pass()
    for (event in listOf(NetworkEvent.Available, NetworkEvent.Unavailable)) {
      screen.assertStatus(ThreadStatus.Current)
      rig.core.network(event)
      rig.settle()
      assertFalse(screen.model.status == ThreadStatus.Current, "$event left the thread saying it is current")
      rig.pass(1_000)
    }
    screen.assertStatus(ThreadStatus.Offline)
  }

  @Test
  fun onlyTheHostWithMatchingConfigReceivesQueuedWork() = runTest {
    val rig = CoreRig(this)
    val wrong = FakeHost(backgroundScope)
    FakeWorld(wrong, backgroundScope, environment = "other-env")
    wrong.faults.delay(80) { it.text.contains("other-env") }
    var reassigned = false
    rig.sockets = WireSocketFactory { url, headers, listener ->
      if (reassigned && url.startsWith("ws://")) wrong.open(url, headers, listener)
      else rig.host.open(url, headers, listener)
    }
    rig.start()
    rig.pair()
    rig.pass()
    val routes = checkNotNull(rig.core.host(env))
    val alternate = "https://away.example"
    routes.addRoute(alternate)
    val screen = rig.screen(rig.ref(1))
    rig.pass()
    rig.core.network(NetworkEvent.Unavailable)
    rig.pass()
    screen.type("private message")
    assertTrue(screen.send())
    rig.pass()
    reassigned = true
    rig.core.network(NetworkEvent.Available)
    rig.pass(20)
    checkNotNull(rig.core.perform(rig.ref(2), ThreadCommand.Rename("private title")))
    rig.pass(40)
    assertEquals(emptyList(), wrong.requestsFor("orchestration.dispatchCommand"))
    assertNull(routes.model.value.activeOrigin)
    rig.pass(500)
    assertEquals(RouteState.WrongHost, routes.model.value.routes.first().state)
    assertEquals(alternate, routes.model.value.activeOrigin)
    assertEquals(listOf("private message"), rig.world.ledger.texts())
    assertEquals(emptyList(), wrong.requestsFor("orchestration.dispatchCommand"))
    assertFalse(wrong.connections.single().open)
    rig.restart()
    rig.pass()
    assertEquals(alternate, rig.core.host(env)!!.model.value.activeOrigin)
    assertEquals(1, wrong.connections.size)
    rig.assertQuiet()
  }

  @Test
  fun aRouteThatOpensAndSaysNothingNeverHoldsBackAHealthyOne() = runTest {
    val rig = CoreRig(this)
    val mute = FakeHost(backgroundScope)
    mute.onStream("subscribeServerConfig") {}
    var broken = false
    rig.sockets = WireSocketFactory { url, headers, listener -> (if (broken && url.startsWith("ws://")) mute else rig.host).open(url, headers, listener) }
    rig.start()
    rig.pair()
    rig.pass()
    val routes = checkNotNull(rig.core.host(env))
    routes.addRoute("https://away.example")
    rig.pass()
    broken = true
    repeat(3) { round ->
      rig.host.killAll()
      rig.pass(1_000)
      assertEquals(LinkStatus.Online, rig.core.environments.value.single().link, "round $round")
      assertEquals("https://away.example", routes.model.value.activeOrigin)
      assertEquals(0, mute.connections.count { it.open })
      rig.pass(20_000)
    }
    assertTrue(mute.connections.isNotEmpty())
    assertEquals(emptyList(), mute.requests.filter { it.tag == "orchestration.dispatchCommand" })
    rig.assertQuiet()
  }

  @Test
  fun anAddressThatRefusesIsLeftAloneWhileADeadOneIsTriedEverySecond() = runTest {
    val rig = CoreRig(this)
    var isAway = false
    val tries = mutableMapOf("ws" to 0, "wss" to 0)
    rig.sockets = WireSocketFactory { url, headers, listener ->
      val scheme = url.substringBefore(':')
      tries[scheme] = tries.getValue(scheme) + 1
      if (isAway && scheme == "ws") throw TransportUnreachable("not at home")
      rig.host.open(url, headers, listener)
    }
    rig.start()
    rig.pair()
    rig.pass()
    val routes = checkNotNull(rig.core.host(env))
    routes.addRoute("https://away.example")
    val screen = rig.screen(rig.ref(1))
    rig.pass(3_000)
    isAway = true
    rig.host.refuseUpgrades = 429
    rig.host.killAll()
    tries.keys.forEach { tries[it] = 0 }
    repeat(600) {
      rig.core.touched()
      rig.pass(100)
    }
    assertTrue(tries.getValue("wss") in 5..9, "$tries")
    assertTrue(tries.getValue("ws") >= 50, "$tries")
    val before = tries.getValue("wss")
    routes.reconnect()
    rig.pass(200)
    assertEquals(before + 1, tries.getValue("wss"), "an explicit retry asks every address")
    isAway = false
    rig.host.refuseUpgrades = null
    rig.pass(1_100)
    assertEquals(FakeWorld.ORIGIN, routes.model.value.activeOrigin)
    screen.assertStatus(ThreadStatus.Current)
  }

  @Test
  fun anAddressRemovedWhileItsHostProvesItselfNeverCarriesTheConnection() = runTest {
    val rig = CoreRig(this)
    val away = "https://away.example"
    var isHomeGone = false
    rig.sockets = WireSocketFactory { url, headers, listener ->
      if (isHomeGone && url.startsWith("ws://")) throw TransportUnreachable("gone") else rig.host.open(url, headers, listener)
    }
    rig.start()
    rig.pair()
    rig.pass()
    val routes = checkNotNull(rig.core.host(env))
    routes.addRoute(away)
    val screen = rig.screen(rig.ref(1))
    rig.pass(3_000)
    val home = rig.host.connections.single { it.open }
    assertEquals(FakeWorld.ORIGIN, routes.model.value.activeOrigin)
    isHomeGone = true
    rig.host.faults.drop { it.connection == home.index }
    rig.host.faults.delay(500) { it.connection != home.index }
    rig.pass(1_100)
    rig.core.touched()
    rig.pass(300)
    val spare = rig.host.connections.last()
    assertTrue(spare.open && spare.url.startsWith("wss://away.example/"))
    routes.removeRoute(away)
    rig.pass(1_000)
    assertEquals(listOf(FakeWorld.ORIGIN), routes.model.value.routes.map { it.origin })
    assertFalse(spare.open)
    assertNotEquals(away, routes.model.value.activeOrigin)
    screen.type("not over the removed address")
    screen.send()
    rig.pass(1_000)
    assertEquals(emptyList(), rig.host.requestsFor("orchestration.dispatchCommand").filter { it.connection != home.index })
  }

  @Test
  fun aHostThatIsDownIsAskedOnceForEachTryAlsoWithAnExpiredToken() = runTest {
    val rig = paired()
    rig.kill()
    rig.wallAheadMs += 3_600_000
    var asked = 0
    rig.http = HttpTransport {
      asked++
      throw TransportUnreachable("down")
    }
    rig.start()
    rig.core.metered(false)
    rig.pass(30_000)
    assertTrue(asked in 28..33, "$asked requests in 30 s of a try a second")
  }

  @Test
  fun aSignInPageInTheWayIsNotAskedEverySecond() = runTest {
    for (page in listOf(HttpResponse(302, ""), HttpResponse(200, "<html>sign in</html>"), HttpResponse(403, "<html>sign in</html>"))) {
      for (expired in listOf(true, false)) {
        val rig = paired()
        rig.kill()
        if (expired) rig.wallAheadMs += 3_600_000
        var asked = 0
        rig.host.refuseUpgrades = page.code
        rig.host.onHttp {
          asked++
          page
        }
        val sockets = rig.host.connections.size
        rig.start()
        rig.pass(60_000)
        val tries = maxOf(asked / 2, rig.host.connections.size - sockets)
        assertTrue(tries in 3..9, "${page.code}, expired $expired: $asked requests and ${rig.host.connections.size - sockets} sockets in a minute")
        assertEquals(SessionModel.Renewing, rig.core.environments.value.single().session, "a sign-in page never ends the pairing")
      }
    }
  }

  @Test
  fun missingEnvironmentIdCannotWin() = runTest {
    val rig = paired()
    rig.host.onStream("subscribeServerConfig") { stream ->
      stream.emit(Json.parseToJsonElement("""{"version":1,"type":"snapshot","config":{"environment":{"serverVersion":"0.9.0"}}}"""))
    }
    rig.restart()
    rig.pass()
    assertEquals(RouteState.WrongHost, rig.core.host(env)!!.model.value.routes.single().state)
    assertEquals(0, rig.openConnections())
  }

  @Test
  fun anExpiredTokenCannotBeReplacedOrInvalidatedByAnotherHost() = runTest {
    for (reply in listOf(
      HttpResponse(200, """{"access_token":"replacement","token_type":"DPoP","expires_in":3600}"""),
      HttpResponse(401, """{"credentialFailureReason":"session_revoked"}"""),
      HttpResponse(403, """{"credentialFailureReason":"session_expired"}"""),
      HttpResponse(401, """{"dpopFailureReason":"time_window"}"""),
    )) {
      val rig = paired()
      val before = rig.vault.secrets.toMap()
      rig.wallAheadMs += 3_600_000
      rig.host.onHttp { if (it.url.endsWith("/environment")) descriptor.copy(body = descriptor.body.replace(FakeWorld.ENVIRONMENT, "other")) else reply }
      rig.restart()
      rig.pass()
      assertTrue(before == rig.vault.secrets)
      assertEquals(SessionModel.Renewing, rig.core.environments.value.single().session)
      assertEquals(RouteState.WrongHost, rig.core.host(env)!!.model.value.routes.single().state)
      rig.kill()
    }
  }

  @Test
  fun aStalledRenewalCannotBlockAnotherRoute() = runTest {
    val rig = CoreRig(this)
    var away = false
    rig.http = HttpTransport {
      if (away && it.url.startsWith(FakeWorld.ORIGIN)) kotlinx.coroutines.awaitCancellation()
      rig.host.execute(it)
    }
    rig.start()
    rig.pair()
    rig.pass()
    val routes = checkNotNull(rig.core.host(env))
    val alternate = "https://away.example"
    routes.addRoute(alternate)
    rig.pass()
    away = true
    rig.wallAheadMs += 3_600_000
    routes.reconnect()
    rig.pass(200)
    assertEquals(alternate, routes.model.value.activeOrigin)
    rig.assertQuiet()
  }

  @Test
  fun aRememberedTicketRouteCannotRevokeTheGrantAfterReassignment() = runTest {
    val rig = paired()
    rig.host.refuseUpgrades = 401
    rig.host.onHttp {
      if (it.url.endsWith("/environment")) descriptor
      else {
        rig.host.refuseUpgrades = null
        HttpResponse(200, """{"ticket":"test"}""")
      }
    }
    val routes = checkNotNull(rig.core.host(env))
    routes.reconnect()
    rig.pass()
    assertTrue("wsTicket=" in rig.host.connections.last().url)
    rig.host.onHttp {
      if (it.url.endsWith("/environment")) descriptor.copy(body = descriptor.body.replace(FakeWorld.ENVIRONMENT, "other"))
      else HttpResponse(401, """{"credentialFailureReason":"session_revoked"}""")
    }
    routes.reconnect()
    rig.pass()
    assertEquals(RouteState.WrongHost, routes.model.value.routes.single().state)
    assertEquals(SessionModel.Renewing, rig.core.environments.value.single().session)
  }

  @Test
  fun awayFromHomeOnlyAConfirmedTunnelRefusingTheGrantAsksToPairAgain() = runTest {
    val rig = CoreRig(this)
    var away = false
    rig.sockets = WireSocketFactory { url, headers, listener ->
      if (away && url.startsWith("ws://")) throw TransportUnreachable("away")
      rig.host.open(url, headers, listener)
    }
    rig.start()
    rig.pair()
    rig.pass()
    val routes = checkNotNull(rig.core.host(env))
    routes.addRoute("https://away.example")
    rig.pass()
    away = true
    rig.host.refuseUpgrades = 401
    rig.host.onHttp { if (it.url.endsWith("/environment")) descriptor else HttpResponse(403, "") }
    routes.reconnect()
    rig.pass()
    assertEquals(LinkStatus.Offline, rig.core.environments.value.single().link)
    assertEquals(SessionModel.Renewing, rig.core.environments.value.single().session)

    rig.host.onHttp { if (it.url.endsWith("/environment")) descriptor else HttpResponse(401, "") }
    routes.reconnect()
    rig.pass()
    val model = rig.core.environments.value.single()
    assertEquals(LinkStatus.NeedsPairing, model.link)
    assertEquals(SessionModel.SignedOut(SignOutReason.Refused), model.session)
  }

  @Test
  fun allConfirmedRoutesRefusingTheSessionAskToPairAgain() = runTest {
    val rig = paired()
    val routes = checkNotNull(rig.core.host(env))
    routes.addRoute("https://alternate.example")
    rig.pass()
    rig.host.refuseUpgrades = 401
    rig.host.onHttp { if (it.url.endsWith("/environment")) descriptor else HttpResponse(401, "") }
    routes.reconnect()
    rig.pass()
    val model = rig.core.environments.value.single()
    assertEquals(LinkStatus.NeedsPairing, model.link)
    assertEquals(SessionModel.SignedOut(SignOutReason.Refused), model.session)
  }

  @Test
  fun confirmedRevocationCancelsAStalledAlternate() = runTest {
    val rig = CoreRig(this)
    var refusing = false
    rig.sockets = WireSocketFactory { url, headers, listener ->
      if (refusing && url.startsWith("wss://")) {
        object : WireSocket {
          override fun send(text: String) = false
          override fun close() = Unit
          override fun cancel() = Unit
        }
      } else rig.host.open(url, headers, listener)
    }
    rig.http = HttpTransport {
      if (refusing && it.url.endsWith("/environment")) delay(200)
      rig.host.execute(it)
    }
    rig.start()
    rig.pair()
    rig.pass()
    val routes = checkNotNull(rig.core.host(env))
    routes.addRoute("https://alternate.example")
    rig.pass()
    refusing = true
    rig.host.refuseUpgrades = 401
    rig.host.onHttp { if (it.url.endsWith("/environment")) descriptor else HttpResponse(401, """{"credentialFailureReason":"session_revoked"}""") }
    routes.reconnect()
    rig.pass(300)
    assertEquals(LinkStatus.NeedsPairing, rig.core.environments.value.single().link)
    assertEquals(SessionModel.SignedOut(SignOutReason.Revoked), rig.core.environments.value.single().session)
  }

  @Test
  fun aRevokedPhoneStaysQuietWhateverTheUserDoes() = runTest {
    val rig = paired()
    var asked = 0
    rig.host.refuseUpgrades = 401
    rig.host.onHttp {
      asked++
      if (it.url.endsWith("/environment")) descriptor else HttpResponse(401, """{"credentialFailureReason":"session_revoked"}""")
    }
    rig.host.killAll()
    rig.pass(2_000)
    assertEquals(LinkStatus.NeedsPairing, rig.core.environments.value.single().link)
    val before = asked to rig.host.connections.size
    repeat(5) {
      rig.core.touched()
      rig.core.network(NetworkEvent.Available)
      rig.core.lifecycle(AppLifecycle.Background)
      rig.pass(30_000)
      rig.core.lifecycle(AppLifecycle.Foreground)
      rig.core.touched()
      rig.pass(60_000)
    }
    assertEquals(before, asked to rig.host.connections.size)
    assertEquals(LinkStatus.NeedsPairing, rig.core.environments.value.single().link)
    assertEquals(SessionModel.SignedOut(SignOutReason.Revoked), rig.core.environments.value.single().session)
  }

  @Test
  fun aSlowPreferredTunnelCanStillWinWhenLanFails() = runTest {
    val rig = CoreRig(this)
    val tunnel = "https://slow-tail.example"
    var away = false
    rig.sockets = WireSocketFactory { url, headers, listener ->
      when {
        !away -> rig.host.open(url, headers, listener)
        url.startsWith("ws://") -> throw TransportUnreachable("away")
        else -> rig.host.open(url, headers, object : WireListener by listener {
          override fun onOpen() {
            backgroundScope.launch {
              delay(2_000)
              listener.onOpen()
            }
          }
        })
      }
    }
    rig.start()
    rig.pair()
    rig.pass()
    val routes = checkNotNull(rig.core.host(env))
    routes.addRoute(tunnel)
    rig.pass()
    away = true
    routes.reconnect()
    rig.pass(2_100)
    assertEquals(tunnel, routes.model.value.activeOrigin)
    routes.reconnect()
    rig.pass(2_100)
    assertEquals(tunnel, routes.model.value.activeOrigin)
    assertEquals(1, rig.openConnections())
  }

  @Test
  fun anInternationalHostPairsAndReconnectsWithTheSameAddress() = runTest {
    val rig = CoreRig(this)
    rig.start()
    assertIs<PairResult.Paired>(rig.core.pair(FakeWorld.PAIRING_LINK.replace(FakeWorld.ORIGIN, "https://bücher.example")))
    repeat(2) {
      rig.pass()
      assertEquals("https://xn--bcher-kva.example", rig.core.host(env)?.model?.value?.activeOrigin)
      assertTrue(rig.host.connections.last().url.startsWith("wss://xn--bcher-kva.example/"))
      if (it == 0) rig.restart()
    }
    rig.assertQuiet()
  }

  @Test
  fun pairingAgainDiscardsTheOldHostsActions() = runTest {
    val rig = paired()
    rig.host.faults.delay(3_000) { it.text.contains("thread.updated") }
    checkNotNull(rig.core.perform(rig.ref(2), ThreadCommand.Archive))
    rig.pass()
    CommandLedger(rig.host) { CommandLedger.refusal(it) }
    val id = checkNotNull(rig.core.perform(rig.ref(1), ThreadCommand.Delete))
    rig.pass()
    assertTrue(rig.core.actions.value.of(id) != null)
    assertTrue(rig.core.actions.value.pending.isNotEmpty())
    rig.pair()
    rig.pass()
    assertNull(rig.core.actions.value.of(id))
    assertTrue(rig.core.actions.value.pending.isEmpty())
  }

  @Test
  fun losingTheProofKeyDuringLoadRequiresPairingEvenWithTwoRoutes() = runTest {
    val rig = paired()
    rig.core.host(env)!!.addRoute("https://alternate.example")
    rig.pass()
    rig.proofKeys = object : ProofKeys by rig.proofKeys {
      override suspend fun load(alias: String): Nothing = throw ProofKeyLost()
    }
    rig.restart()
    rig.pass()
    assertEquals(LinkStatus.NeedsPairing, rig.core.environments.value.single().link)
    assertEquals(SessionModel.SignedOut(SignOutReason.KeyLost), rig.core.environments.value.single().session)
  }

  @Test
  fun anExpiredAccessTokenReconnectsWithThePairedKey() = runTest {
    val rig = paired()
    val first = rig.host.connections.single()
    assertTrue(first.headers.any { it.first == "DPoP" })
    rig.wallAheadMs += 7 * 24 * 3_600_000L
    rig.restart()
    rig.pass()
    assertEquals(LinkStatus.Online, rig.core.environments.value.single().link)
    val next = rig.host.connections.last()
    assertTrue(next.headers.toMap()["Authorization"] != first.headers.toMap()["Authorization"])
    assertTrue("wsTicket" !in next.url)
  }

  @Test
  fun aStartIsCurrentAfterTheUpgradeAndOneMoreRoundTripAndAnExpiredTokenAddsOnlyOne() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    rig.screen(ref)
    rig.pass(2_000)
    val oneWayMs = 50L
    rig.host.latencyMs = oneWayMs
    for ((expired, trips) in listOf(false to 3, true to 5)) {
      if (expired) rig.wallAheadMs += 3_600_000
      rig.restart()
      val from = testScheduler.currentTime
      val screen = rig.screen(ref)
      while (screen.model.status != ThreadStatus.Current && testScheduler.currentTime - from < 5_000) rig.pass(1)
      val took = testScheduler.currentTime - from
      assertTrue(took <= trips * oneWayMs + 20, "current after $took ms with an expired token: $expired")
    }
    rig.assertQuiet()
  }

  @Test
  fun legacyAndMissingKeysRequirePairingWithoutSendingCredentials() = runTest {
    for (reason in listOf(SignOutReason.LegacyBearer, SignOutReason.KeyLost)) {
      val rig = paired()
      rig.kill()
      val ref = rig.vault.secrets.keys.single { !it.key.startsWith("dpop.") }
      if (reason == SignOutReason.LegacyBearer) {
        val old = Credential.decodeJson(rig.vault.secrets.getValue(ref)).copy(binding = TokenBinding.Bearer)
        rig.vault.write(ref, Credential.encodeJson(old))
      } else {
        rig.vault.delete(rig.vault.secrets.keys.single { it.key.startsWith("dpop.") })
      }
      rig.host.onHttp { error("No network request before re-pairing") }
      rig.start()
      rig.pass()
      val model = rig.core.environments.value.single()
      assertEquals(LinkStatus.NeedsPairing, model.link)
      assertEquals(SessionModel.SignedOut(reason), model.session)
      assertEquals(1, rig.host.connections.size)
    }
  }

  @Test
  fun failedPairingKeepsTheWorkingKeyAndForgetRemovesIt() = runTest {
    val rig = paired()
    val before = rig.vault.secrets.toMap()
    assertIs<PairResult.Failed>(rig.core.pair("${FakeWorld.ORIGIN}/pair#token=invalid"))
    assertTrue(before == rig.vault.secrets)
    assertEquals(1, rig.openConnections())
    rig.core.forget(env)
    assertTrue(rig.vault.secrets.isEmpty())
  }

  @Test
  fun aForgetTheDiskRefusesLeavesTheHostPairedAndWorkingUntilOneSucceeds() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    val screen = rig.screen(ref)
    rig.pass()
    screen.type("Still mine")
    rig.driver.failEvery = { sql -> if (sql.startsWith("DELETE FROM registrations")) IOException("disk full") else null }
    assertEquals(ForgetResult.Failed, rig.core.forget(env))
    rig.pass(rig.bounds.draftSaveMs * 4)
    assertEquals(LinkStatus.Online, rig.core.environments.value.single().link)
    assertTrue(rig.core.threads.value.rows.isNotEmpty())
    assertEquals("Still mine", rig.stored(ref).first?.text)
    assertEquals(1, rig.openConnections())
    screen.leave()
    rig.restart()
    rig.pass()
    assertEquals(env, rig.core.environments.value.single().id)

    rig.driver.failEvery = null
    assertEquals(ForgetResult.Forgotten, rig.core.forget(env))
    assertEquals(emptyList(), rig.core.environments.value)
    assertTrue(rig.vault.secrets.isEmpty())
    rig.restart()
    rig.pass()
    assertEquals(emptyList(), rig.core.environments.value)
    assertNull(rig.stored(ref).first)
  }

  @Test
  fun anAddressThatClaimsToBeASavedHostIsRefusedBeforeItGetsTheCode() = runTest {
    val rig = paired()
    val requests = mutableListOf<HttpRequest>()
    rig.host.onHttp {
      requests += it
      HttpResponse(200, descriptor.body.dropLast(1) + ""","capabilities":{"accessTokenRenewal":true}}""")
    }
    val before = rig.vault.secrets.toMap()
    val refused = assertIs<PairResult.Failed>(rig.core.pair(FakeWorld.PAIRING_LINK.replace(FakeWorld.ORIGIN, "https://elsewhere.example")))
    assertEquals(PairFailure.AlreadySaved, refused.reason)
    assertEquals(listOf("https://elsewhere.example/.well-known/t3/environment"), requests.map { it.url })
    assertTrue(before == rig.vault.secrets)
    assertEquals(1, rig.openConnections())
  }

  @Test
  fun losingRenewalDoesNotLoseTheSessionButRevocationDoes() = runTest {
    val rig = paired()
    val before = rig.vault.secrets.toMap()
    rig.wallAheadMs += 3_600_000
    rig.host.faults.httpDown = true
    rig.restart()
    rig.pass()
    assertEquals(LinkStatus.Offline, rig.core.environments.value.single().link)
    assertTrue(before == rig.vault.secrets)
    rig.host.faults.httpDown = false
    rig.pass(60_000)
    assertEquals(LinkStatus.Online, rig.core.environments.value.single().link)
    rig.host.onHttp { if (it.url.endsWith("/environment")) descriptor else HttpResponse(401, """{"credentialFailureReason":"session_revoked"}""") }
    rig.wallAheadMs += 3_600_000
    rig.restart()
    rig.pass()
    val model = rig.core.environments.value.single()
    assertEquals(LinkStatus.NeedsPairing, model.link)
    assertEquals(SessionModel.SignedOut(SignOutReason.Revoked), model.session)
  }

  @Test
  fun aRevokedHistoryRequestAlsoEndsTheSocket() = runTest {
    val rig = paired()
    rig.kill()
    val ref = rig.vault.secrets.keys.single { !it.key.startsWith("dpop.") }
    val registration = Registration(Owner(env, 1), "host", FakeWorld.ORIGIN, "{}", ref, 1)
    val origin = Origin.parse(FakeWorld.ORIGIN)!!
    val platform = rig.platform(backgroundScope)
    val authority = SessionAuthority(platform, registration, origin, Grant()) {}
    val route = authority.verify(origin)
    val connector = WireConnector(rig.host, origin, route, backgroundScope, platform.elapsedMs)
    val link = Link(connector, rig.bounds, platform.elapsedMs, backgroundScope, true, object : LinkEvents {
      override fun opening(ask: (StreamAsk) -> Unit) = Unit
      override fun doubted(session: SessionPort, isDoubted: Boolean) = Unit
      override fun up(session: SessionPort) = Unit
      override fun down(session: SessionPort) = Unit
    })
    link.start()
    rig.pass()
    assertEquals(LinkState.Online, link.state.value)
    rig.host.onHttp { if (it.url.endsWith("/environment")) descriptor else HttpResponse(401, """{"credentialFailureReason":"session_revoked"}""") }
    assertFailsWith<ConnectFailure> { route.execute(HttpRequest("GET", "${FakeWorld.ORIGIN}/history")) }
    rig.pass()
    assertEquals(LinkState.Unauthorized, link.state.value)
    assertEquals(0, rig.openConnections())
  }

  @Test
  fun concurrentRejectionsRenewOnceAndPersistBeforeRetrying() = runTest {
    val rig = paired()
    val ref = rig.vault.secrets.keys.single { !it.key.startsWith("dpop.") }
    val registration = Registration(Owner(env, 1), "host", FakeWorld.ORIGIN, "{}", ref, 1)
    val authority = SessionAuthority(rig.platform(backgroundScope), registration, Origin.parse(FakeWorld.ORIGIN)!!, Grant()) {}
    val route = authority.verify(Origin.parse(FakeWorld.ORIGIN)!!)
    val proofs = mutableSetOf<String>()
    var exchanges = 0
    var retried = 0
    rig.host.onHttp { request ->
      val headers = request.headers.toMap()
      assertTrue(proofs.add(headers.getValue("DPoP")))
      when {
        request.url.endsWith("/oauth/token") -> {
          exchanges++
          HttpResponse(200, """{"access_token":"renewed","token_type":"DPoP","expires_in":3600}""")
        }
        headers["Authorization"] == "DPoP renewed" -> {
          retried++
          assertTrue(Credential.decodeJson(rig.vault.secrets.getValue(ref)).accessToken == "renewed")
          HttpResponse(200, "")
        }
        else -> HttpResponse(401, """{"reason":"invalid_credential"}""")
      }
    }
    val requests = List(4) { async { route.execute(HttpRequest("GET", "${FakeWorld.ORIGIN}/history?cursor=$it")) } }
    for (request in requests) assertEquals(200, request.await().code)
    assertEquals(1, exchanges)
    assertEquals(4, retried)
  }

  @Test
  fun aProxyThatStripsUpgradeHeadersGetsAFreshBoundTicketOnEveryReconnect() = runTest {
    val rig = paired()
    val proofs = mutableSetOf<String>()
    var tickets = 0
    rig.host.onHttp { request ->
      if (request.url.endsWith("/environment")) return@onHttp descriptor
      assertTrue(proofs.add(request.headers.toMap().getValue("DPoP")))
      if (request.url.endsWith("/rpc")) HttpResponse(404, "")
      else {
        rig.host.refuseUpgrades = null
        HttpResponse(200, """{"ticket":"ticket-${++tickets}"}""")
      }
    }
    rig.host.refuseUpgrades = 401
    repeat(2) {
      rig.host.killAll()
      rig.pass(30_000)
      val upgrade = rig.host.connections.last()
      assertTrue(upgrade.open)
      assertTrue(upgrade.headers.isEmpty())
      assertTrue("&wsTicket=ticket-${it + 1}&dpop=" in upgrade.url)
    }
    assertEquals(4, rig.host.connections.size)
    assertEquals(4, proofs.size)
    val routes = checkNotNull(rig.core.host(env))
    routes.addRoute("https://away.example")
    rig.pass()
    routes.removeRoute(FakeWorld.ORIGIN)
    rig.pass()
    assertEquals(2, tickets)
    assertTrue(rig.host.connections.last().headers.any { it.first == "Authorization" })
  }

  @Test
  fun pairListOpenSendAndTheReplyStreams() = runTest {
    val rig = CoreRig(this)
    val core = rig.start()
    assertIs<Startup.Ready>(core.startup.value)
    rig.pair()
    rig.pass()
    assertEquals(FakeWorld.TITLES.toSet(), core.threads.value.rows.map { it.title }.toSet())
    assertEquals(listOf(LinkStatus.Online), core.environments.value.map { it.link })
    val screen = rig.screen(rig.ref(1))
    rig.pass()
    screen.assertStatus(ThreadStatus.Current)
    val before = screen.model.rows.size
    screen.type("Make it faster")
    assertTrue(screen.send())
    rig.settle()
    assertTrue(screen.model.rows.size > before, "the message shows in the turn after the tap")
    rig.pass(10_000)
    assertEquals(listOf("Make it faster"), rig.world.ledger.texts())
    assertTrue(screen.model.rows.last().key.isNotEmpty())
    screen.leave()
    rig.settle()
    rig.assertQuiet()
  }

  @Test
  fun aDraftSaveInFlightWhenAHostIsForgottenNeverReachesALaterPairing() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    val screen = rig.screen(ref)
    rig.pass()
    screen.type("Plan of the old pairing")
    rig.disk.holding = true
    rig.pass(rig.bounds.draftSaveMs * 2)
    screen.type("Plan of the old pairing, edited")
    val forgetting = async { rig.core.forget(env) }
    rig.settle()
    rig.disk.release()
    rig.settle()
    forgetting.await()
    rig.pair()
    rig.pass(rig.bounds.draftSaveMs * 4)
    assertNull(rig.stored(ref).first?.text)
    val again = rig.screen(ref)
    rig.pass()
    assertEquals("", again.field)
    screen.leave()
    rig.pass(rig.bounds.draftSaveMs * 4)
    assertNull(rig.stored(ref).first?.text, "the screen of the old pairing writes nothing when it closes")
  }

  @Test
  fun aThreadOpenedWhileAForgetIsUnderWayIsEndedAndReadsNoDraft() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    rig.storeDraft(ref, "Plan of the old pairing")
    rig.disk.holding = true
    val forgetting = async { rig.core.forget(env) }
    rig.settle()
    val before = rig.driver.stepped.size
    val handle = rig.core.thread(ref)
    assertEquals(ThreadStatus.Unpaired, handle.model.value.status)
    assertNull(handle.send("Too late", handle.model.value.composer))
    rig.disk.release()
    rig.settle()
    forgetting.await()
    assertEquals(emptyList(), rig.driver.stepped.drop(before).filter { (_, sql) -> sql.trimStart().startsWith("SELECT") && sql.contains("FROM drafts") })
    rig.pair()
    rig.pass()
    val again = rig.screen(ref)
    rig.pass()
    assertEquals("", again.field)
    assertNull(rig.stored(ref).first?.text)
  }

  @Test
  fun aReportOfAnotherThreadsModelChangesNothing() = runTest {
    val rig = paired()
    val first = rig.screen(rig.ref(1)).apply { onScreen = false }
    val second = rig.screen(rig.ref(2)).apply { onScreen = false }
    rig.pass(1_000)
    first.assertStatus(ThreadStatus.Current)
    second.assertStatus(ThreadStatus.Current)
    first.handle.presented(second.model)
    rig.pass(1_000)
    assertEquals(emptyList(), rig.visits(), "a model of another thread is not a report")
    first.handle.presented(first.model)
    rig.pass(1_000)
    assertEquals(listOf(first.handle.ref.threadId.value), rig.visits(), "its own model is")
  }

  @Test
  fun aCardBehindOneThatCannotBeAnsweredIsAnswered() = runTest {
    val rig = paired()
    val ref = rig.ref(3)
    val screen = rig.screen(ref)
    rig.pass(1_000)
    rig.world.ask(ref.threadId.value, listOf("rq-waiting" to null, "rq-blank" to " ", "rq-deploy" to "Deploy to staging?"))
    rig.pass(1_000)
    val cards = screen.model.requests
    assertEquals(listOf("rq-waiting" to false, "rq-blank" to false, "rq-deploy" to true), cards.map { it.request.value to it.answerable })
    val deploy = assertIs<ApprovalCard>(cards.last())
    screen.handle.act(ThreadAction.Respond(deploy.choices.first()))
    rig.pass(1_000)
    val answered = rig.world.ledger.committed.values.filter { it.string("type") == "runtime-request.respond" }.map { it.string("requestId") }
    assertEquals(listOf<String?>("rq-deploy"), answered)
    assertEquals(listOf("rq-waiting", "rq-blank"), screen.model.requests.map { it.request.value })
  }

  private fun CoreRig.responses(): List<String?> = world.ledger.committed.values.filter { it.string("type") == "runtime-request.respond" }.map { it.string("requestId") }

  @Test
  fun anEditorOfTheOldPairingCanNeitherChangeTheNewDraftNorAct() = runTest {
    val rig = paired()
    val ref = rig.ref(3)
    val first = rig.screen(ref)
    rig.pass(1_000)
    rig.world.ask(ref.threadId.value, listOf("rq-deploy" to "Deploy to staging?"))
    rig.pass(1_000)
    val deploy = assertIs<ApprovalCard>(first.model.requests.single())
    val composer = first.model.composer
    first.type("Plan A")
    rig.pass(rig.bounds.draftSaveMs * 2)
    rig.pair()
    rig.pass(1_000)
    val second = rig.screen(ref)
    rig.pass(1_000)
    assertEquals("Plan A", second.field)
    second.type("Plan A, then B")
    first.handle.act(ThreadAction.Respond(deploy.choices.first()))
    assertNull(first.handle.send("From the old composer", composer), "a send of the old pairing")
    assertNull(first.handle.claim(first.field))
    first.type("Plan A, edited late")
    first.leave()
    rig.pass(rig.bounds.draftSaveMs * 2)
    assertEquals("Plan A, then B", rig.stored(ref).first?.text)
    assertEquals(emptyList(), rig.responses())
    assertEquals(emptyList(), rig.world.ledger.texts())
  }

  @Test
  fun aScreenStillActsAfterAShortLivedSecondHandleOnItsThreadCloses() = runTest {
    val rig = paired()
    val ref = rig.ref(3)
    val screen = rig.screen(ref)
    rig.pass(1_000)
    rig.world.ask(ref.threadId.value, listOf("rq-deploy" to "Deploy to staging?"))
    rig.pass(1_000)
    rig.core.thread(ref).close()
    rig.pass(1_000)
    screen.handle.act(ThreadAction.Respond(assertIs<ApprovalCard>(screen.model.requests.single()).choices.first()))
    rig.pass(1_000)
    assertEquals(listOf<String?>("rq-deploy"), rig.responses())
  }

  @Test
  fun aWarmHandleSendsNoVisitUntilAScreenPresentsIt() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val warm = rig.core.thread(ref)
    rig.pass(1_000)
    assertEquals(emptyList(), rig.visits(), "a touch is not a visit")
    rig.screenOn(warm)
    rig.pass(1_000)
    assertEquals(listOf<String?>(ref.threadId.value), rig.visits())
  }

  @Test
  fun aColdOpenOfAnUnreadThreadIsVisitedOnce() = runTest {
    val rig = paired()
    rig.screen(rig.ref(1))
    rig.pass(1_000)
    assertEquals(listOf<String?>(rig.ref(1).threadId.value), rig.visits())
  }

  @Test
  fun afterPairingAgainNoRowOfTheOldGrantIsListed() = runTest {
    val rig = paired()
    rig.pass(1_000)
    assertTrue(rig.core.threads.value.rows.all { it.environmentLabel == FakeWorld.LABEL })
    rig.world.label = "Renamed host"
    rig.pair()
    val seen = ArrayList<List<ThreadListRow>>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rig.core.threads.collect { seen += it.rows } }
    rig.pass(2_000)
    assertEquals(emptyList(), seen.flatten().filter { it.environmentLabel == FakeWorld.LABEL }.map { it.title }, "a row of the old grant after the pairing returned")
    assertEquals(FakeWorld.TITLES.toSet(), rig.core.threads.value.rows.map { it.title }.toSet())
    assertTrue(rig.core.threads.value.rows.all { it.environmentLabel == "Renamed host" })
  }

  @Test
  fun aHostThatIsStillStartingSaysSoAndAPairedClientRidesOutItsRestart() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.host.startingUp = true
    val refused = assertIs<PairResult.Failed>(rig.core.pair(FakeWorld.PAIRING_LINK))
    assertEquals("The host is still starting. Try again in a moment.", refused.message)
    rig.host.startingUp = false
    rig.pair()
    rig.pass()
    assertEquals(listOf(LinkStatus.Online), rig.core.environments.value.map { it.link })

    rig.host.startingUp = true
    rig.host.killAll()
    rig.pass(10_000)
    assertTrue(rig.core.environments.value.none { it.link == LinkStatus.NeedsPairing })
    rig.host.startingUp = false
    rig.pass(60_000)
    assertEquals(listOf(LinkStatus.Online), rig.core.environments.value.map { it.link })
  }

  @Test
  fun aColdStartWithoutNetworkOpensNoSocketUntilTheNetworkReturns() = runTest {
    val rig = paired()
    rig.kill()
    val opened = rig.host.connections.size
    rig.start { network(NetworkEvent.Unavailable) }
    rig.pass(60_000)
    assertEquals(opened, rig.host.connections.size, "an offline start never dials the host")
    assertEquals(listOf(LinkStatus.Offline), rig.core.environments.value.map { it.link })
    rig.core.network(NetworkEvent.Available)
    rig.pass()
    assertEquals(listOf(LinkStatus.Online), rig.core.environments.value.map { it.link })
  }

  @Test
  fun aNetworkThatReturnsWhileAnOfflineStartIsStillPaintingBringsTheHostOnlineWithNoFurtherCallback() = runTest {
    val rig = paired()
    rig.kill()
    rig.driver.failStatement = { sql ->
      if (sql.startsWith("SELECT") && "FROM shell_cache WHERE" in sql) {
        rig.driver.failStatement = null
        rig.registry.holding = true
      }
      null
    }
    rig.start { network(NetworkEvent.Unavailable) }
    assertEquals(Startup.Loading, rig.core.startup.value, "first paint is still held")
    rig.core.network(NetworkEvent.Available)
    rig.registry.release()
    rig.pass(1_000)
    assertEquals(Startup.Ready, rig.core.startup.value)
    assertEquals(listOf(LinkStatus.Online), rig.core.environments.value.map { it.link })
  }

  @Test
  fun aNetworkLostWhileAnOnlineStartIsStillPaintingParksTheHost() = runTest {
    val rig = paired()
    rig.kill()
    rig.driver.failStatement = { sql ->
      if (sql.startsWith("SELECT") && "FROM shell_cache WHERE" in sql) {
        rig.driver.failStatement = null
        rig.registry.holding = true
      }
      null
    }
    rig.start()
    rig.core.network(NetworkEvent.Unavailable)
    rig.host.killAll()
    rig.registry.release()
    rig.pass(1_000)
    val dialed = rig.host.connections.size
    rig.pass(60_000)
    assertEquals(listOf(LinkStatus.Offline), rig.core.environments.value.map { it.link })
    assertEquals(dialed, rig.host.connections.size, "no redial while the network is gone")
  }

  @Test
  fun aListOfTheOldGrantThatIsStillOnItsWayWhenTheHostIsReplacedIsNeverPublished() = runTest {
    val rig = paired()
    rig.pass(1_000)
    rig.world.label = "Renamed host"
    rig.registry.holding = true
    val pairing = async { rig.core.pair(FakeWorld.PAIRING_LINK) }
    rig.host.killAll()
    rig.pass(1_000)
    rig.registry.release()
    rig.settle()
    assertIs<PairResult.Paired>(pairing.await())
    val seen = ArrayList<List<ThreadListRow>>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rig.core.threads.collect { seen += it.rows } }
    rig.pass(2_000)
    assertEquals(emptyList(), seen.flatten().filter { it.environmentLabel == FakeWorld.LABEL }.map { it.title })
  }

  @Test
  fun aBlockedVaultDelaysNeitherTheListNorReady() = runTest {
    val rig = paired()
    rig.pass(1_000)
    rig.kill()
    rig.vault.warming = CompletableDeferred()
    val core = rig.start()
    rig.pass(1_000)
    assertIs<Startup.Ready>(core.startup.value)
    assertEquals(FakeWorld.TITLES.toSet(), core.threads.value.rows.map { it.title }.toSet())
    assertEquals(0, rig.openConnections(), "no connection before the vault can give a credential")
    rig.vault.warming?.complete(Unit)
    rig.pass(1_000)
    assertEquals(listOf(LinkStatus.Online), core.environments.value.map { it.link })
  }

  @Test
  fun aVaultReadThatThrowsIsRetriedAndNeverAsksToPairAgain() = runTest {
    val rig = paired()
    rig.pass(1_000)
    rig.kill()
    rig.vault.failReads = true
    val core = rig.start()
    rig.pass(5_000)
    assertTrue(core.environments.value.none { it.link == LinkStatus.NeedsPairing }, "a vault that cannot read yet asks to pair again: ${core.environments.value.map { it.link }}")
    rig.vault.failReads = false
    rig.pass(60_000)
    assertEquals(listOf(LinkStatus.Online), core.environments.value.map { it.link })
  }

  @Test
  fun theFirstReadyAlreadyHasTheStoredRows() = runTest {
    val rig = paired()
    rig.pass(1_000)
    rig.kill()
    rig.vault.warming = CompletableDeferred()
    rig.registry.holding = true
    val core = rig.start()
    var rowsAtReady: Int? = null
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
      core.startup.collect { if (it is Startup.Ready && rowsAtReady == null) rowsAtReady = core.threads.value.rows.size }
    }
    rig.registry.release()
    rig.pass(1_000)
    assertEquals(FakeWorld.TITLES.size, rowsAtReady)
  }

  @Test
  fun aResetWhileTheVaultWarmsLeavesNoLateCleanupOnTheClosedStore() = runTest {
    val rig = paired()
    rig.pass(1_000)
    rig.kill()
    withConnection(rig.temp.paths.user) { it.prepare("INSERT INTO orphan_credentials(credential) VALUES ('abandoned')").use { statement -> statement.step() } }
    rig.vault.warming = CompletableDeferred()
    val core = rig.start()
    rig.pass(1_000)
    core.reset()
    rig.pass(1_000)
    rig.vault.warming?.complete(Unit)
    rig.pass(1_000)
    rig.assertQuiet()
  }

  @Test
  fun aHostWhoseListReadFailsDoesNotHoldUpReady() = runTest {
    val rig = paired()
    rig.pass(1_000)
    rig.kill()
    rig.vault.warming = CompletableDeferred()
    rig.driver.failStatement = { sql -> if (sql.startsWith("SELECT") && "FROM shell_cache WHERE" in sql) IllegalStateException("list read failed") else null }
    val core = rig.start()
    rig.pass(1_000)
    assertIs<Startup.Ready>(core.startup.value)
    assertNull(rig.driver.failStatement, "the failure was injected")
  }

  @Test
  fun aBackgroundThatLandsWhileAHostIsPairedLeavesItBehind() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.driver.afterCommit = { _, writes -> if (writes.any { it.startsWith("INSERT INTO registrations") }) rig.core.lifecycle(AppLifecycle.Background) }
    rig.pair()
    rig.pass(rig.bounds.backgroundGraceMs + 5_000)
    assertEquals(0, rig.openConnections(), "a host installed while the app was behind is behind too")
    rig.core.lifecycle(AppLifecycle.Foreground)
    rig.pass(1_000)
    assertEquals(1, rig.openConnections())
  }

  @Test
  fun aBackgroundThatLandsWhileAHostIsInstalledAtStartLeavesItBehind() = runTest {
    val rig = paired()
    rig.kill()
    rig.registry.holding = true
    val core = rig.start()
    core.lifecycle(AppLifecycle.Background)
    rig.registry.release()
    rig.pass(rig.bounds.backgroundGraceMs + 5_000)
    assertIs<Startup.Ready>(core.startup.value)
    assertEquals(0, rig.openConnections(), "a host installed while the app was behind is behind too")
    core.lifecycle(AppLifecycle.Foreground)
    rig.pass(1_000)
    assertEquals(1, rig.openConnections())
  }

  @Test
  fun aCacheMissingATableIsRebuiltAndTheHostsAndDraftsStay() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    rig.storeDraft(ref, "Keep this")
    rig.kill()
    withConnection(rig.temp.paths.cache) { it.execSQL("DROP TABLE thread_meta") }
    val core = rig.start()
    rig.pass()
    assertEquals(Startup.Ready, core.startup.value)
    assertEquals(listOf(env), core.environments.value.map { it.id })
    val screen = rig.screen(ref)
    rig.pass()
    assertEquals("Keep this", screen.field)
    screen.leave()
  }

  @Test
  fun aStartThatCouldNotOpenUserDataRetriesWithoutLosingAnything() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    rig.storeDraft(ref, "Keep this")
    rig.kill()
    rig.driver.failStatement = { sql -> if (sql == "PRAGMA synchronous=FULL") IllegalStateException("the disk is busy") else null }
    val core = rig.start()
    rig.settle()
    assertEquals(Startup.Failed(StartupFailure.StorageUnopenable), core.startup.value)
    val retrying = async { core.retry() }
    rig.pass()
    retrying.await()
    assertEquals(Startup.Ready, core.startup.value)
    assertEquals(listOf(env), core.environments.value.map { it.id })
    assertEquals("Keep this", rig.stored(ref).first?.text)
  }

  @Test
  fun resetFromFailedLeavesNoDatabaseAndNoVaultEntry() = runTest {
    val rig = paired()
    rig.kill()
    assertTrue(rig.vault.secrets.isNotEmpty())
    rig.driver.failStatement = { IllegalStateException("the disk is unreadable") }
    val core = rig.start()
    rig.settle()
    assertIs<Startup.Failed>(core.startup.value)
    val resetting = async { core.reset() }
    rig.pass()
    resetting.await()
    assertIs<Startup.Ready>(core.startup.value)
    assertEquals(emptyMap(), rig.vault.secrets)
    assertEquals(emptyList(), core.environments.value)
    assertEquals(emptyList(), core.threads.value.rows)
  }

  @Test
  fun aResetThatCannotFinishSaysSoOnTheRecoveryScreenAndTheNextOneFinishes() = runTest {
    val rig = paired()
    rig.kill()
    rig.driver.failStatement = { IllegalStateException("the disk is unreadable") }
    val core = rig.start()
    rig.settle()
    assertEquals(Startup.Failed(StartupFailure.StorageUnopenable), core.startup.value)
    rig.vault.failClears = true
    val failing = async { runCatching { core.reset() } }
    rig.pass()
    assertTrue(failing.await().isSuccess, "a reset reports through startup, never by throwing into the screen")
    assertEquals(Startup.Failed(StartupFailure.ResetIncomplete), core.startup.value)

    rig.vault.failClears = false
    rig.driver.failStatement = null
    val retried = async { core.reset() }
    rig.pass()
    retried.await()
    assertIs<Startup.Ready>(core.startup.value)
    assertEquals(emptyMap(), rig.vault.secrets)
    assertEquals(emptyList(), core.environments.value)
  }

  @Test
  fun aDatabaseTheFileSystemKeptIsAnIncompleteResetNotAFreshStart() = runTest {
    val rig = paired()
    rig.kill()
    rig.driver.failStatement = { IllegalStateException("the disk is unreadable") }
    rig.files = DatabaseFiles {}
    val core = rig.start()
    rig.settle()
    rig.driver.failStatement = null
    val resetting = async { core.reset() }
    rig.pass()
    resetting.await()
    assertEquals(Startup.Failed(StartupFailure.ResetIncomplete), core.startup.value)
    assertTrue(File(rig.temp.paths.user).exists())
  }

  @Test
  fun aResetKilledAfterTheSecretsWentFinishesAtTheNextStart() = runTest {
    val rig = paired()
    val userPath = rig.temp.paths.user
    rig.files = DatabaseFiles { path -> if (path != userPath) JvmDatabaseFiles.delete(path) }
    val core = rig.restart()
    rig.pass()
    assertEquals(listOf(env), core.environments.value.map { it.id })
    val resetting = async { core.reset() }
    rig.pass()
    resetting.await()
    assertEquals(Startup.Failed(StartupFailure.ResetIncomplete), core.startup.value)
    assertEquals(emptyMap(), rig.vault.secrets, "the kill came after the secrets were gone")
    rig.files = JvmDatabaseFiles
    val restarted = rig.restart()
    rig.pass()
    assertIs<Startup.Ready>(restarted.startup.value)
    assertEquals(emptyList(), restarted.environments.value, "the reset the user asked for is finished, not left half done")
    assertEquals(emptyList(), restarted.threads.value.rows)
  }

  @Test
  fun aResetFromTheRecoveryScreenKilledBeforeUserDataWentFinishesAtTheNextStart() = runTest {
    val rig = paired()
    rig.storeDraft(rig.ref(1), "please erase")
    rig.kill()
    val userPath = rig.temp.paths.user
    rig.files = DatabaseFiles { path -> if (path != userPath) JvmDatabaseFiles.delete(path) }
    rig.driver.failStatement = { IllegalStateException("the disk is unreadable") }
    val core = rig.start()
    rig.settle()
    assertEquals(Startup.Failed(StartupFailure.StorageUnopenable), core.startup.value)
    rig.driver.failStatement = null
    val resetting = async { core.reset() }
    rig.pass()
    resetting.await()
    assertEquals(Startup.Failed(StartupFailure.ResetIncomplete), core.startup.value)
    rig.files = JvmDatabaseFiles
    val restarted = rig.restart()
    rig.pass()
    assertIs<Startup.Ready>(restarted.startup.value)
    assertEquals(emptyList(), restarted.environments.value, "the reset the user asked for is finished, not left half done")
    assertNull(rig.stored(rig.ref(1)).first, "the draft the user asked to erase is gone")
  }

  @Test
  fun aResetThatLeftOnlyTheCacheNeverShowsItsTitlesToTheNextPairing() = runTest {
    val rig = paired()
    assertEquals(FakeWorld.TITLES.toSet(), rig.core.threads.value.rows.map { it.title }.toSet())
    val cachePath = rig.temp.paths.cache
    rig.files = DatabaseFiles { path -> if (path != cachePath) JvmDatabaseFiles.delete(path) }
    val core = rig.restart()
    rig.pass()
    val resetting = async { core.reset() }
    rig.pass()
    resetting.await()
    assertEquals(Startup.Failed(StartupFailure.ResetIncomplete), core.startup.value)
    rig.files = JvmDatabaseFiles
    val restarted = rig.restart()
    rig.pass()
    assertIs<Startup.Ready>(restarted.startup.value)
    rig.host.refuseUpgrades = 503
    rig.pair()
    rig.pass()
    assertEquals(emptyList(), restarted.threads.value.rows.map { it.title }, "titles the user asked to erase stay erased")
  }

  @Test
  fun aResetWhoseStartCannotBeMarkedStillErasesEverything() = runTest {
    val rig = paired()
    File(rig.temp.paths.resetStarted).mkdirs()
    val reported = rig.errors.size
    val resetting = async { rig.core.reset() }
    rig.pass()
    resetting.await()
    assertIs<Startup.Ready>(rig.core.startup.value)
    assertEquals(emptyList(), rig.core.environments.value)
    assertEquals(emptyMap(), rig.vault.secrets)
    assertTrue(rig.errors.size > reported, "the mark that could not be written is reported")
  }

  @Test
  fun aResetWhoseVaultRefusesStillClosesBothDatabases() = runTest {
    val rig = paired()
    rig.vault.failClears = true
    val resetting = async { rig.core.reset() }
    rig.pass()
    resetting.await()
    assertEquals(Startup.Failed(StartupFailure.ResetIncomplete), rig.core.startup.value)
    for (name in listOf("user.db", "cache.db")) assertEquals(rig.driver.opens[name] ?: 0, rig.driver.closes[name] ?: 0, "$name connections left open")
  }

  @Test
  fun aSecretFileTheResetCouldNotRemoveIsAnIncompleteReset() = runTest {
    val rig = paired()
    rig.vault.keptFiles = listOf(File(rig.temp.dir, "vault.bin").apply { writeText("sealed") }.path)
    val core = rig.restart()
    rig.pass()
    val resetting = async { core.reset() }
    rig.pass()
    resetting.await()
    assertEquals(Startup.Failed(StartupFailure.ResetIncomplete), core.startup.value)
    rig.kill()
  }
}
