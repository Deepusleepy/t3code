package dev.deepu.fast.core.cloud

import com.sun.net.httpserver.HttpServer
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.QueuedEdit
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.ProofKeyLost
import dev.deepu.fast.core.auth.ProofKeys
import dev.deepu.fast.core.auth.SealedProofKeys
import dev.deepu.fast.core.auth.TokenBinding
import dev.deepu.fast.core.auth.unpadded
import dev.deepu.fast.core.engine.ConnectFailure
import dev.deepu.fast.core.engine.ConnectFailureKind
import dev.deepu.fast.core.engine.FillFailed
import dev.deepu.fast.core.engine.HostRoutes
import dev.deepu.fast.core.engine.OptInSet
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.TransportUnreachable
import dev.deepu.fast.core.persist.CredentialRef
import dev.deepu.fast.core.persist.MemoryVault
import dev.deepu.fast.core.runtime.CoreRig
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.NetworkEvent
import dev.deepu.fast.core.persist.UserStore
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.concurrent.LinkedBlockingQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.source

private val mac = EnvironmentId("mac")
private val nativeRef = CredentialRef("connect.clerk")
private val lan = ConnectRoute(mac, Origin("http", "10.0.0.1", 3000), Provenance.Direct, credential = CredentialRef("direct"))
private const val missing = """{"code":"environment_connect_not_authorized","reason":"environment_link_not_found"}"""
private const val date = "2030-01-01T00:00:00.000Z"
private const val endpoint = """{"httpBaseUrl":"https://mac.example/","wsBaseUrl":"wss://mac.example/ws","providerKind":"cloudflare_tunnel"}"""
private const val session = """{"id":"client","last_active_session_id":"sid","sessions":[{"id":"sid","status":"active","user":{"id":"user"}}]}"""
private const val restored = """{"response":$session}"""
private const val started = """{"response":{"id":"sign","status":"needs_first_factor","supported_first_factors":[{"strategy":"email_code","email_address_id":"email_id"},{"strategy":"password"}]}}"""
private const val complete = """{"response":{"status":"complete","created_session_id":"sid"},"client":$session}"""
private const val record = """{"environmentId":"mac","label":"Mac","linkedAt":"2025-01-01T00:00:00Z","endpoint":$endpoint}"""
private const val list = """{"environments":[$record]}"""
private const val token = """{"access_token":"relay-token","token_type":"DPoP","issued_token_type":"urn:ietf:params:oauth:token-type:access_token","expires_in":1800,"scope":"environment:status environment:connect"}"""
private const val grant = """{"environmentId":"mac","credential":"grant+/=","endpoint":$endpoint,"expiresAt":"$date"}"""
private const val descriptor = """{"environmentId":"mac","label":"Mac","orchestrationProtocolVersion":2,"capabilities":{"connectSessionRenewal":true}}"""
private const val access = """{"access_token":"access","token_type":"DPoP","expires_in":3600,"scope":"chat:read"}"""
private const val online = """{"environmentId":"mac","endpoint":$endpoint,"status":"online","checkedAt":"$date"}"""
private const val invalid = """{"code":"auth_invalid","reason":"invalid_bearer"}"""
private const val request = """{"requestId":"hr_aaaaaaaaaaaaaaaa","environmentId":"linux","status":"pending","environmentPublicKey":"-----BEGIN PUBLIC KEY-----\\ndGVzdA==\\n-----END PUBLIC KEY-----","hostKeyThumbprint":"n4bQgYhMfWWaL-qgxVrQFaO_TxsrC4Is0V1sFbDwCgg","reported":{"hostName":"Linux"},"expiresAt":"$date"}"""

private fun jwt(claims: String = """"aud":["t3-code-relay"]""", subject: String = "user"): String {
  val body = """{"iss":"$CLERK_ORIGIN","sub":"$subject","exp":1893456000,$claims}"""
  return "header.${unpadded.encode(body.encodeToByteArray())}.sig"
}

private fun mint(value: String = jwt()) = """{"response":{"jwt":"$value"}}"""
private fun ok(body: String, auth: String? = null) = CloudResponse(HttpResponse(200, body), auth)
private fun error(code: Int, body: String = "{}") = CloudResponse(HttpResponse(code, body))

private class Fixture : CloudHttp {
  val vault = MemoryVault()
  val keys = SealedProofKeys(vault)
  var now = 1_800_000_000_000L
  var count = 0
  val calls = mutableListOf<HttpRequest>()
  val responses = LinkedBlockingQueue<CloudResponse>()
  var transport: CloudHttp? = null
  var intercept: (suspend (HttpRequest) -> Unit)? = null
  fun engine(http: CloudHttp = this) = CloudAccountEngine(http, vault, keys, { now }, { "nonce-${count++}" }, "test")
  val engine = engine()

  override suspend fun execute(request: HttpRequest): CloudResponse {
    calls.add(request)
    intercept?.invoke(request)
    return transport?.execute(request) ?: responses.remove()
  }

  fun enqueue(vararg next: CloudResponse) {
    responses.addAll(next)
  }

  suspend fun discover() {
    vault.write(nativeRef, "stored")
    enqueue(ok(restored, "device"), ok(mint()), ok(list))
    engine.restore()
    engine.discover()
  }

  suspend fun approved(id: EnvironmentId, user: String = "user"): CloudDial.Connected {
    fun host(value: String) = ok(value.replace("\"mac\"", "\"${id.value}\""))
    vault.write(nativeRef, "stored")
    val account = restored.replace("\"id\":\"user\"", "\"id\":\"$user\"")
    enqueue(ok(account, "device"), ok(mint(jwt(subject = user))), host(list), ok(token), host(grant), host(descriptor), ok(access.replace("chat:read", "orchestration:read")))
    engine.restore()
    engine.discover()
    return assertIs<CloudDial.Connected>(engine.connect(id))
  }

  suspend fun connected(): CloudDial.Connected {
    discover()
    enqueue(ok(token), ok(grant), ok(descriptor), ok(access))
    return assertIs<CloudDial.Connected>(engine.connect(mac))
  }
}

private fun HttpRequest.header(key: String) = headers.firstOrNull { it.first.equals(key, true) }?.second

private fun HttpRequest.params() = body.orEmpty().split("&").associate {
  it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
}

private fun HttpRequest.verifyProof(expectedHash: String? = null): String {
  val parts = checkNotNull(header("DPoP")).split('.')
  val jwk = Json.parseToJsonElement(unpadded.decode(parts[0]).decodeToString()).jsonObject.getValue("jwk").jsonObject
  val payload = Json.parseToJsonElement(unpadded.decode(parts[1]).decodeToString()).jsonObject
  assertEquals(method, payload.getValue("htm").jsonPrimitive.content)
  assertEquals(url.substringBefore('?'), payload.getValue("htu").jsonPrimitive.content)
  assertEquals(expectedHash, payload["ath"]?.jsonPrimitive?.content)
  val spec = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
    .getParameterSpec(ECParameterSpec::class.java)
  fun coordinate(key: String) = BigInteger(1, unpadded.decode(jwk.getValue(key).jsonPrimitive.content))
  val publicKey = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(coordinate("x"), coordinate("y")), spec))
  val verifier = Signature.getInstance("SHA256withECDSAinP1363Format")
  verifier.initVerify(publicKey)
  verifier.update(parts.take(2).joinToString(".").encodeToByteArray())
  assertTrue(verifier.verify(unpadded.decode(parts[2])))
  return payload.getValue("jti").jsonPrimitive.content
}

class ClerkClientTest {
  @Test fun processDeathRestoresOnlyThePendingFactorUntilExpiry() = runTest {
    val f = Fixture()
    val client = ok("""{"response":{"id":"client","sessions":[]}}""", "native")
    f.enqueue(client, ok(started), ok(started), client, ok(started), ok(complete))
    f.engine.begin("test@example.org")
    f.engine.prepareEmail()
    val fresh = f.engine()
    assertNull(fresh.restore())
    assertEquals("test@example.org", fresh.pendingSignIn?.email)
    assertTrue(fresh.pendingSignIn!!.prepared)
    fresh.prepareEmail()
    assertEquals("email_id", f.calls.last().params()["email_address_id"])
    assertEquals(CloudAccount("user", "sid"), fresh.verify("email_code", "123456"))
    assertNull(f.vault.read(CredentialRef("connect.clerk.pending")))
    assertEquals("native", f.vault.read(nativeRef))
    val next = f.engine()
    f.enqueue(client, ok(started), client)
    next.begin("test@example.org")
    f.now += 600_000
    val expired = f.engine()
    assertNull(expired.restore())
    assertNull(expired.pendingSignIn)
    assertNull(f.vault.read(nativeRef))
    assertNull(f.vault.read(CredentialRef("connect.clerk.pending")))
  }

  @Test fun expiredNativeClientStartsFreshAndUsesTheInstalledPackage() = runTest {
    val f = Fixture()
    f.vault.write(nativeRef, "expired")
    f.enqueue(error(400, """{"errors":[{"code":"client_not_found"}]}"""), ok("""{"sessions":[]}""", "new"), ok(started))
    val clerk = ClerkClient(f, f.vault, { f.now }, "test", "dev.deepu.fast.beta")
    assertIs<Challenge>(clerk.begin("me@example.org"))
    assertNull(f.calls[1].header("Authorization"))
    assertEquals("new", f.calls.last().header("Authorization"))
    assertTrue(f.calls.all { it.header("X-Package-Name") == "dev.deepu.fast.beta" })
  }

  @Test fun missingLastSessionKeepsTheFirstActiveLoginAndRechecksTokenRefusals() = runTest {
    val f = Fixture()
    f.vault.write(nativeRef, "device")
    val sessions = """{"sessions":[{"id":"sid","status":"active","user":{"id":"user"}},{"id":"two","status":"active","user":{"id":"other"}}]}"""
    f.enqueue(ok(sessions), error(401), ok(sessions), ok(mint()))
    val clerk = ClerkClient(f, f.vault, { f.now }, "test")
    val account = assertIs<CloudAccount>(clerk.restore())
    assertEquals(CloudAccount("user", "sid"), account)
    assertEquals(jwt(), clerk.jwt(account))
    clerk.invalidateJwt(jwt())
    f.enqueue(error(404), ok("""{"sessions":[]}"""))
    assertFailsWith<CloudFailure> { clerk.jwt(account) }
    assertNull(clerk.account)
    assertNull(f.vault.read(nativeRef))
  }

  @Test fun rejectedCachedJwtIsReplacedOnceForDiscoveryAndProofExchange() = runTest {
    val f = Fixture()
    f.discover()
    f.enqueue(error(401), ok(mint()), ok(list), error(401), ok(mint()), ok(token), ok(online))
    assertEquals(mac, f.engine.discover().single().id)
    assertTrue(f.engine.status(mac).online)
    assertEquals(3, f.calls.count { it.url.contains("/tokens/") })
    assertEquals(2, f.calls.filter { it.url.endsWith("dpop-token") }.map { it.verifyProof() }.distinct().size)
  }

  @Test fun acceptsNativeAndWrappedTokensForDiscoveryAndRenewal() = runTest {
    val relay = jwt()
    val plain = jwt(""""sid":"sid"""")
    for (wrapped in listOf(false, true)) {
      fun response(value: String) = if (wrapped) mint(value) else """{"object":"token","jwt":"$value"}"""
      val fixture = Fixture()
      fixture.vault.write(nativeRef, "device")
      fixture.enqueue(ok(session), ok(response(relay)), ok(response(plain)))
      val clerk = ClerkClient(fixture, fixture.vault, { fixture.now }, "test")
      val account = assertIs<CloudAccount>(clerk.restore())
      assertEquals(relay, clerk.jwt(account))
      assertEquals(plain, clerk.jwt(account, template = false))
    }
  }
}

class CloudAccountEngineTest {
  @Test fun lostProofKeyIsDeletedAndRecreatedForTheSameAccount() = runTest {
    val f = Fixture()
    var deleted: String? = null
    val keys = object : ProofKeys by f.keys {
      override suspend fun load(alias: String): Nothing = throw ProofKeyLost()
      override suspend fun delete(alias: String) { deleted = alias }
    }
    val engine = CloudAccountEngine(f, f.vault, keys, { f.now }, { "nonce" }, "test")
    f.vault.write(nativeRef, "stored")
    f.enqueue(ok(restored))
    assertEquals(CloudAccount("user", "sid"), engine.restore())
    assertTrue(f.keys.load(checkNotNull(deleted)) != null)
  }

  @Test fun aTunnelAttachedAfterDirectSignOutCanConnectUntilDetached() = runTest {
    val rig = CoreRig(this)
    rig.http = HttpTransport { request ->
      if (request.url.endsWith("/oauth/token") && rig.host.connections.isNotEmpty())
        HttpResponse(401, """{"credentialFailureReason":"session_revoked"}""")
      else rig.host.execute(request)
    }
    val core = rig.start()
    val id = rig.pair()
    rig.pass()
    rig.wallAheadMs += 3_600_000
    core.network(NetworkEvent.Available)
    rig.pass()
    assertEquals(LinkStatus.NeedsPairing, core.environments.value.single().link)
    val f = Fixture()
    core.attachConnect(f.engine, f.approved(id))
    rig.pass()
    assertEquals(LinkStatus.Online, core.environments.value.single().link)
    assertTrue(rig.host.connections.single { it.open }.url.startsWith("wss://mac.example/"))
    core.applyConnectPlan(ConnectPlanner::signOut)
    rig.pass()
    assertEquals(LinkStatus.NeedsPairing, core.environments.value.single().link)
    rig.assertQuiet()
  }

  @Test fun queuedRewriteSurvivesSignOutBeforeDebounce() = queuedRewrite(restart = false)

  @Test fun queuedRewriteSurvivesRestartAndAccountSwitch() = queuedRewrite(restart = true)

  private fun queuedRewrite(restart: Boolean) = runTest {
    val rig = CoreRig(this)
    val core = rig.start()
    val ref = rig.ref(1)
    val id = ref.environmentId
    val fixture = Fixture()
    val dial = fixture.approved(id)
    core.attachConnect(fixture.engine, dial)
    rig.pass()
    val edit = QueuedEdit(RunId("r"), "unfinished rewrite", setOf("removed"))
    val handle = core.thread(ref)
    handle.revise(edit)
    assertEquals(edit, handle.editing.value)
    if (restart) {
      rig.pass(2000)
      rig.restart()
      val shell = rig.core.shell(id)
      assertNotNull(shell)
      assertEquals(edit, rig.core.thread(ref).editing.value)
      rig.core.attachConnect(fixture.engine, dial)
      assertTrue(shell === rig.core.shell(id))
      rig.core.applyConnectPlan(ConnectPlanner::signOut)
    } else {
      core.applyConnectPlan(ConnectPlanner::signOut)
      assertNull(handle.editing.value)
    }
    val other = Fixture()
    rig.core.attachConnect(other.engine, other.approved(id, "other"))
    val otherHandle = rig.core.thread(ref)
    assertNull(otherHandle.editing.value)
    rig.core.forget(id)
    rig.core.attachConnect(fixture.engine, dial)
    assertEquals(edit, rig.core.thread(ref).editing.value)
    assertNull(otherHandle.editing.value)
    rig.core.forget(id)
    rig.core.attachConnect(fixture.engine, dial)
    assertNull(rig.core.thread(ref).editing.value)
    rig.assertQuiet()
  }

  @Test fun forgetAfterTheFinalStartupReadCannotRecreateAHost() = runTest {
    val rig = CoreRig(this)
    val core = rig.start()
    val id = rig.pair()
    rig.pass()
    val f = Fixture()
    val live = f.approved(id)
    core.attachConnect(f.engine, live)
    rig.restart()
    rig.pass()
    val saved = UserStore.connectSelections(rig.driver, rig.temp.paths.user)
    assertEquals(1, saved.size)
    val resumed = f.engine.resume(live) {
      rig.core.forget(id)
      rig.core.attachConnect(f.engine, it)
    }
    assertFalse(resumed)
    assertTrue(rig.core.environments.value.isEmpty())
    assertTrue(UserStore.connectSelections(rig.driver, rig.temp.paths.user).isEmpty())
    rig.core.attachConnect(f.engine, live)
    rig.pass()
    assertEquals(LinkStatus.Online, rig.core.environments.value.single().link)
    rig.assertQuiet()
  }

  @Test fun signOutIncludesQueuedManagedInstall() = signOutDuringInstall(direct = false)

  @Test fun signOutRemovesQueuedTunnelButKeepsLan() = signOutDuringInstall(direct = true)

  private fun signOutDuringInstall(direct: Boolean) = runTest {
    val rig = CoreRig(this)
    val core = rig.start()
    val id = if (direct) rig.pair() else EnvironmentId(FakeWorld.ENVIRONMENT)
    rig.pass()
    val fixture = Fixture()
    val dial = fixture.approved(id)
    rig.registry.holding = true
    val attach = async(start = UNDISPATCHED) { core.attachConnect(fixture.engine, dial) }
    val cleanup = async(start = UNDISPATCHED) { core.applyConnectPlan(ConnectPlanner::signOut) }
    rig.registry.release()
    attach.await()
    cleanup.await()
    rig.pass()
    assertEquals(if (direct) listOf(Provenance.Direct) else emptyList(), core.connectRoutes().map { it.source })
    assertEquals(if (direct) 1 else 0, rig.host.connections.count { it.open })
    assertEquals(if (direct) listOf(LinkStatus.Online) else emptyList(), core.environments.value.map { it.link })
    rig.assertQuiet()
  }

  @Test fun lateStatusFailureCannotDemoteTheTunnelAfterHandoff() = runTest {
    val f = Fixture()
    val live = f.connected()
    f.engine.cellular = { true }
    val resume = CompletableDeferred<Unit>()
    f.intercept = { if (it.url.endsWith("/status")) resume.await() }
    f.enqueue(error(502), error(504))
    val status = async(start = UNDISPATCHED) { assertFailsWith<CloudFailure> { f.engine.status(mac) } }
    f.engine.networkChanged(mac)
    resume.complete(Unit)
    assertEquals(502, status.await().status)
    assertTrue(f.engine.isCurrent(live))
    assertTrue(f.engine.tunnelFirst(mac))
    assertEquals(Provenance.ManagedTunnel, f.engine.plan(listOf(lan)).routes.getValue(mac).first().source)
    assertFailsWith<CloudFailure> { f.engine.status(mac) }
    assertFalse(f.engine.tunnelFirst(mac))
    assertFalse(f.engine.isCurrent(live))
  }

  @Test fun aFailedUpgradeFromThePreviousNetworkCannotInvalidateCurrentAccess() = runTest {
    val f = Fixture()
    val live = f.connected()
    f.engine.cellular = { true }
    val route = f.engine.plan(emptyList()).routes.getValue(mac).single()
    val tunnel = ConnectTunnel(route, f.engine, HttpTransport { f.execute(it).response })
    val authority = tunnel.authority { true }
    assertFailsWith<ConnectFailure> {
      authority.upgrade("wss://mac.example/ws") { _, _ ->
        tunnel.networkChanged()
        throw ConnectFailure(ConnectFailureKind.Unreachable)
      }
    }
    assertTrue(tunnel.first)
    assertTrue(f.engine.isCurrent(live))
  }

  @Test fun handoffClearsTunnelFailureBeforeTheNextDial() = runTest {
    val rig = CoreRig(this)
    val core = rig.start()
    val id = rig.pair()
    rig.pass()
    val f = Fixture()
    val dial = f.approved(id)
    core.attachConnect(f.engine, dial)
    f.engine.tunnelFailed(dial, checkNotNull(f.engine.networkGeneration(id)))
    f.engine.cellular = { true }
    assertEquals(Provenance.Direct, f.engine.plan(core.connectRoutes()).routes.getValue(id).first().source)
    fun host(value: String) = ok(value.replace("\"mac\"", "\"${id.value}\""))
    f.enqueue(host(grant), host(descriptor), ok(access))
    val before = rig.host.connections.size
    core.network(NetworkEvent.Available)
    rig.pass()
    assertEquals(Provenance.ManagedTunnel, f.engine.plan(core.connectRoutes()).routes.getValue(id).first().source)
    assertTrue(rig.host.connections.drop(before).single().url.startsWith("wss://mac.example/"))
    assertEquals(LinkStatus.Online, core.environments.value.single().link)
    rig.assertQuiet()
  }

  @Test fun rejectedDirectRenewalStillLetsTheDeferredTunnelConnect() = directRefusal("{}")

  @Test fun revokedDirectCredentialDoesNotSignOutConnect() = directRefusal("""{"credentialFailureReason":"session_revoked"}""")

  @Test fun expiredDirectCredentialDoesNotSignOutConnect() = directRefusal("""{"credentialFailureReason":"session_expired"}""")

  @Test fun revokedHistoryRequestAutomaticallyFallsBackToLateConnect() =
    directRefusal("""{"credentialFailureReason":"session_revoked"}""", established = true)

  private fun directRefusal(body: String, established: Boolean = false) = runTest {
    val rig = CoreRig(this)
    var rejected = false
    rig.http = HttpTransport { request ->
      val reject = if (established) request.url.contains("/history?cursor=cursor") else request.url.endsWith("/oauth/token")
      if (reject && rig.host.connections.isNotEmpty()) {
        rejected = true
        HttpResponse(401, body)
      } else rig.host.execute(request)
    }
    val core = rig.start()
    val id = rig.pair()
    rig.pass()
    val direct = rig.host.connections.single { it.open }
    assertTrue(direct.url.startsWith("ws://"))
    val f = Fixture()
    core.attachConnect(f.engine, f.approved(id))
    val routes = assertIs<HostRoutes>(core.host(id))
    if (established) {
      assertTrue(direct.open)
      val failure = assertFailsWith<FillFailed> { routes.history(ThreadId("thread"), "cursor", OptInSet.None) }
      assertEquals(ConnectFailureKind.RouteRefused, assertIs<ConnectFailure>(failure.cause).kind)
    } else {
      rig.wallAheadMs += 3_600_000
      core.network(NetworkEvent.Available)
    }
    rig.pass()
    assertFalse(direct.open)
    assertFalse(routes.unauthorized.isCompleted)
    assertTrue(rejected)
    val tunnel = rig.host.connections.single { it.open }
    assertTrue(tunnel.url.startsWith("wss://mac.example/"))
    assertTrue(tunnel.headers.contains("Authorization" to "DPoP access"))
    assertEquals(LinkStatus.Online, core.environments.value.single().link)
    core.applyConnectPlan(ConnectPlanner::signOut)
    assertTrue(UserStore.connectSelections(rig.driver, rig.temp.paths.user).isEmpty())
    rig.assertQuiet()
  }

  @Test fun registrySharesTheDirectOwnerAndCleansUpOnlyConnectOnSignOut() = runTest {
    val rig = CoreRig(this)
    val core = rig.start()
    val id = rig.pair()
    rig.pass()
    val shell = core.shell(id)
    val fixture = Fixture()
    core.attachConnect(fixture.engine, fixture.approved(id))
    assertEquals(1, core.environments.value.size)
    assertEquals(setOf(Provenance.Direct, Provenance.ManagedTunnel), core.connectRoutes().map { it.source }.toSet())
    assertTrue(shell === core.shell(id))
    core.applyConnectPlan(ConnectPlanner::signOut)
    assertEquals(Provenance.Direct, core.connectRoutes().single().source)
    assertTrue(shell === core.shell(id))
    assertEquals(LinkStatus.Online, core.environments.value.single().link)
    rig.restart()
    rig.pass()
    assertEquals(LinkStatus.Online, rig.core.environments.value.single().link)
    rig.assertQuiet()
  }

  @Test fun cloudOnlyRegistrationIsRemovedWithoutAStoredBearerOrAStartupDial() = runTest {
    val rig = CoreRig(this)
    val core = rig.start()
    val fixture = Fixture()
    val id = EnvironmentId(FakeWorld.ENVIRONMENT)
    val dial = fixture.approved(id)
    core.attachConnect(fixture.engine, dial)
    rig.pass()
    assertEquals(id, core.environments.value.single().id)
    assertEquals(LinkStatus.Online, core.environments.value.single().link)
    val connection = rig.host.connections.single()
    assertTrue(connection.url.startsWith("wss://mac.example/"))
    assertTrue(connection.headers.contains("Authorization" to "DPoP access"))
    val ref = rig.ref(1)
    val screen = rig.screen(ref)
    rig.pass()
    screen.type("unfinished")
    screen.leave()
    rig.pass()
    core.applyConnectPlan(ConnectPlanner::signOut)
    assertTrue(core.environments.value.isEmpty())
    rig.restart()
    rig.pass()
    assertTrue(rig.core.environments.value.isEmpty())
    assertEquals(1, rig.host.connections.size)
    assertEquals(null, rig.stored(ref).first)
    rig.core.attachConnect(fixture.engine, dial)
    rig.pass()
    val resumed = rig.screen(ref)
    rig.pass()
    assertEquals("unfinished", resumed.field)
    resumed.leave()
    rig.assertQuiet()
  }

  @Test fun nativeEmailToApprovedHostOverRealHttp() = runBlocking {
    val f = Fixture()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val calls = LinkedBlockingQueue<HttpRequest>()
    server.createContext("/") { exchange ->
      val headers = exchange.requestHeaders
      val url = "https://" + headers.getFirst("X-Test-Host") + exchange.requestURI
      calls.add(HttpRequest(exchange.requestMethod, url, headers.map { it.key to it.value.single() }, exchange.requestBody.readBytes().decodeToString()))
      val next = f.responses.remove()
      next.authorization?.let { exchange.responseHeaders.add("Authorization", it) }
      val bytes = next.response.body.encodeToByteArray()
      exchange.sendResponseHeaders(next.response.code, bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    val client = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
      val req = chain.request()
      val local = req.url.newBuilder().scheme("http").host("127.0.0.1").port(server.address.port).build()
      chain.proceed(req.newBuilder().header("X-Test-Host", req.url.host).url(local).build())
    }.build()
    try {
      val engine = f.engine(OkHttpCloudTransport(client))
      val machines = """{"environments":[$record,${record.replace("mac", "msi")},${record.replace("mac", "cloud")},$record]}"""
      f.enqueue(ok("""{"response":{"id":"client","sessions":[]}}""", "opaque"), ok(started, "rotated"),
        ok(started), ok(complete), ok("""{"object":"token","jwt":"${jwt()}"}"""), ok(machines), ok(token), ok(online),
        error(401, invalid), ok(token.replace("relay-token", "fresh")), ok(grant), ok(descriptor),
        error(403, """{"code":"connect_approval_pending"}"""), ok(descriptor), ok(access))
      assertTrue("password" in assertIs<Challenge>(engine.begin("me+work@example.org")).strategies)
      engine.prepareEmail()
      assertEquals(CloudAccount("user", "sid"), engine.verify("email_code", "001002"))
      assertEquals(3, engine.discover().size)
      val direct = ConnectRoute(mac, Origin("http", "10.0.0.5", 3773), Provenance.Direct)
      val plan = engine.plan(listOf(direct))
      assertEquals(3, plan.routes.size)
      assertEquals(direct, plan.routes.getValue(mac).first())
      assertEquals(Provenance.ManagedTunnel, engine.plan(listOf(direct), true).routes.getValue(mac).first().source)
      assertTrue(engine.status(mac).online)
      val pending = assertIs<CloudDial.Pending>(engine.connect(mac))
      val accepted = assertIs<CloudDial.Connected>(engine.connect(mac))
      assertEquals(accepted, engine.connect(mac))
      val sent = calls.toList()
      assertEquals(15, sent.size)
      assertTrue(sent.take(5).all { it.url.startsWith("$CLERK_ORIGIN/v1/client") && it.url.endsWith("?_is_native=1") })
      assertNull(sent.first().header("Authorization"))
      assertEquals("opaque", sent[1].header("Authorization"))
      assertEquals("client", sent[1].header("X-Clerk-Client-Id"))
      assertEquals("me+work@example.org", sent[1].params()["identifier"])
      assertEquals("rotated", sent[2].header("Authorization"))
      assertTrue(sent[2].url.contains("/sign_ins/sign/prepare_first_factor?"))
      assertEquals("email_id", sent[2].params()["email_address_id"])
      assertEquals("001002", sent[3].params()["code"])
      assertTrue(sent[4].url.contains("/sessions/sid/tokens/t3-relay?"))
      assertEquals("Bearer ${jwt()}", sent[5].header("Authorization"))
      assertEquals("$RELAY_ORIGIN/v1/client/dpop-token", sent[6].url)
      assertNull(sent[6].header("Authorization"))
      assertEquals(jwt(), sent[6].params()["subject_token"])
      assertEquals("t3-mobile", sent[6].params()["client_id"])
      assertEquals("environment:connect environment:status", sent[6].params()["scope"])
      assertEquals("DPoP fresh", sent[10].header("Authorization"))
      val alias = assertIs<TokenBinding.Dpop>(accepted.credential.binding).keyAlias
      val key = checkNotNull(f.keys.load(alias))
      val thumb = f.keys.digest("""{"crv":"P-256","kty":"EC","x":"${key.x}","y":"${key.y}"}""")
      assertEquals("""{"clientProofKeyThumbprint":"$thumb"}""", sent[10].body)
      assertEquals(deviceCode(thumb), pending.verificationCode)
      val ids = sent.filter { it.header("DPoP") != null }.map {
        it.verifyProof(it.header("Authorization")?.removePrefix("DPoP ")?.let(f.keys::digest))
      }
      assertEquals(7, ids.toSet().size)
      assertEquals("https://mac.example/.well-known/t3/environment", sent[11].url)
      for (i in listOf(12, 14)) {
        assertNull(sent[i].header("Authorization"))
        assertEquals("grant+/=", sent[i].params()["subject_token"])
        assertEquals("sid", sent[i].params()["account_session"])
      }
      assertFalse(f.vault.secrets.values.any { it == "001002" || it == jwt() })
      f.enqueue(error(503))
      engine.signOut()
      assertTrue(calls.last().url.contains("/sessions/sid/remove?"))
      assertFalse(engine.isCurrent(accepted))
      assertTrue(f.vault.secrets.isEmpty())
    } finally {
      server.stop(0)
      client.connectionPool.evictAll()
      client.dispatcher.executorService.shutdownNow()
    }
  }

  @Test fun passwordSecondFactorAndRestoreUseOnlyRotatedDeviceToken() = runTest {
    val f = Fixture()
    val second = """{"response":{"status":"needs_second_factor","id":"sign","supported_second_factors":[{"strategy":"totp"}]}}"""
    f.enqueue(ok("""{"response":{"id":"client","sessions":[]}}""", "native"), ok(started),
      ok(second), ok("""{"response":{"status":"complete","created_session_id":"sid","client":$session}}""", "new"), ok(restored), ok(mint()), ok(list))
    f.engine.begin("test@example.org")
    val challenge = assertIs<Challenge>(f.engine.verify("password", "a&b +="))
    assertEquals(setOf("totp"), challenge.strategies)
    assertFails { f.engine.verify("backup_code", "unoffered") }
    f.engine.verify("totp", "123456")
    assertEquals("a&b +=", f.calls[2].params()["password"])
    assertTrue(f.calls[3].url.contains("/attempt_second_factor"))
    assertFalse(f.vault.secrets.values.any { it.contains("a&b") })
    val restarted = f.engine()
    assertEquals(f.engine.account, restarted.restore())
    assertEquals("new", f.calls[4].header("Authorization"))
    restarted.discover()
    assertTrue(f.responses.isEmpty())
  }

  @Test fun deniedDeliveryDoesNotRetryOrDiscardRotation() = runTest {
    val f = Fixture()
    f.enqueue(ok("""{"response":{"id":"client","sessions":[]}}""", "before"), ok(started),
      CloudResponse(HttpResponse(429, """{"errors":[{"code":"rate_limited"},{"code":"other"},{"code":null}]}"""), "after", "15"))
    f.engine.begin("test@example.org")
    val failure = assertFailsWith<CloudFailure> { f.engine.prepareEmail() }
    assertEquals("rate_limited", failure.code)
    assertEquals("15", failure.retryAfter)
    assertEquals("after", f.vault.read(nativeRef))
    assertEquals(3, f.calls.size)
  }

  @Test fun staleAndWrongIdentityNeverReachTheRelayOrSpendAGrant() = runTest {
    val f = Fixture()
    f.vault.write(nativeRef, "stored")
    f.enqueue(ok(restored, "device"), ok(mint(jwt(""""aud":"other""""))))
    f.engine.restore()
    assertFails { f.engine.discover() }
    assertEquals(2, f.calls.size)
    f.enqueue(ok(mint()), ok(list), ok(token), ok(grant.replace("mac.example", "evil.example").replace("wss:", "ws:")),
      ok(grant.replace(date, "2020-01-01T00:00:00Z")), ok(grant), ok(descriptor.replace("mac", "another")),
      ok(grant), ok(descriptor.replace("Version\":2", "Version\":1")))
    f.engine.discover()
    repeat(4) { assertFails { f.engine.connect(mac) } }
    assertTrue(f.responses.isEmpty())
    assertFalse(f.calls.any { it.url.endsWith("/oauth/token") || it.url.startsWith("https://evil") })
  }

  @Test fun outageRenewalUsesLiveSameSignInOnlyOnVerifiedTunnelAndDoesNotMoveDeadline() = runTest {
    val f = Fixture()
    val original = f.connected()
    val plain = jwt(""""sid":"sid"""")
    f.enqueue(error(503), ok(descriptor), ok(mint(plain)), ok(access.replace("access\"", "renewed\"")))
    val renewed = assertIs<CloudDial.Connected>(f.engine.connect(mac, refresh = true))
    assertFalse(f.engine.isCurrent(original))
    assertEquals("https://mac.example/oauth/token", f.calls.last().url)
    assertEquals("access", f.calls.last().params()["subject_token"])
    assertEquals(plain, f.calls.last().params()["account_token"])
    assertEquals(original.approvedAtMs, renewed.approvedAtMs)
    f.now += 23 * 3600_000L
    f.enqueue(error(503))
    assertFailsWith<RelayUnavailable> { f.engine.connect(mac) }
    assertEquals(1, f.calls.count { "account_token" in it.params() })
  }

  @Test fun relayDenialAndHostRevocationFenceEarlierApproval() = runTest {
    val f = Fixture()
    val original = f.connected()
    f.enqueue(error(403), error(503), ok(grant), ok(descriptor), error(401))
    assertEquals(CloudDial.Revoked, f.engine.connect(mac, refresh = true))
    assertFalse(f.engine.isCurrent(original))
    assertFailsWith<RelayUnavailable> { f.engine.connect(mac) }
    assertEquals(CloudDial.Revoked, f.engine.connect(mac))
    assertFalse(f.calls.any { "account_token" in it.params() })
  }

  @Test fun failedTunnelAndFailedDiscoveryPreserveIndependentAccessUntilConfirmedUnlink() = runTest {
    val f = Fixture()
    val original = f.connected()
    f.enqueue(ok(grant), error(502), error(500), ok("""{"environments":[]}"""))
    assertFailsWith<CloudFailure> { f.engine.connect(mac, refresh = true) }
    assertFailsWith<CloudFailure> { f.engine.discover() }
    assertFalse(f.engine.isCurrent(original))
    assertEquals(lan, f.engine.plan(listOf(lan), true).routes.getValue(mac).first())
    f.engine.discover()
    assertFalse(f.engine.isCurrent(original))
    assertEquals(listOf(lan), f.engine.plan(listOf(lan)).routes.getValue(mac))
  }

  @Test fun signOutCancelsInflightGrantAndPreservesIndependentSecretsWhileOffline() = runTest {
    val f = Fixture()
    f.discover()
    val ref = CredentialRef("direct")
    f.vault.write(ref, "safe")
    val waiting = CompletableDeferred<Unit>()
    val blocked = CompletableDeferred<Unit>()
    f.enqueue(ok(token))
    f.intercept = {
      if (it.url.endsWith("/connect")) {
        waiting.complete(Unit)
        blocked.await()
      }
      if (it.url.contains("/remove?")) throw TransportUnreachable("offline")
    }
    val job = async { f.engine.connect(mac) }
    waiting.await()
    f.engine.signOut()
    job.join()
    assertTrue(job.isCancelled)
    assertNull(f.engine.account)
    assertEquals(mapOf(ref to "safe"), f.vault.secrets)
  }

  @Test fun concurrentDialsShareExchangeAndExpireWithFiveSecondsOfSlack() = runTest {
    val f = Fixture()
    f.discover()
    val started = CompletableDeferred<Unit>()
    val resume = CompletableDeferred<Unit>()
    f.intercept = {
      if (it.url.endsWith("dpop-token")) {
        started.complete(Unit)
        resume.await()
      }
    }
    f.enqueue(ok(token), ok(online), ok(online), ok(online), ok(token), ok(online))
    val first = async { f.engine.status(mac) }
    started.await()
    val second = async { f.engine.status(mac) }
    resume.complete(Unit)
    first.await()
    second.await()
    f.now += 1794_000
    f.engine.status(mac)
    assertEquals(1, f.calls.count { it.url.endsWith("dpop-token") })
    f.now += 1000
    f.engine.status(mac)
    assertEquals(2, f.calls.count { it.url.endsWith("dpop-token") })
  }

  @Test fun verifiedHostHeadersCannotCrossOriginsGenerationsOrRevokedSessions() = runTest {
    val f = Fixture()
    val live = f.connected()
    val socket = "wss://mac.example/ws?orchestrationProtocol=2"
    val headers = f.engine.headers(live, "GET", socket)
    HttpRequest("GET", "https://mac.example/ws", headers).verifyProof(f.keys.digest("access"))
    assertFails { f.engine.headers(live, "GET", "https://mac.example.other/api") }
    assertFails { f.engine.headers(live, "GET", "http://mac.example/api") }
    f.enqueue(error(403))
    assertFailsWith<CloudFailure> { f.engine.status(mac) }
    assertFails { f.engine.headers(live, "GET", socket) }
  }

  @Test fun ambiguousRedemptionNeverReusesTheGrantAndRenewalRequiresHostCapability() = runTest {
    val f = Fixture()
    f.discover()
    val legacy = descriptor.replace("true", "false")
    f.enqueue(ok(token), ok(grant), ok(legacy), error(502), ok(grant.replace("grant+/", "second")), ok(legacy), ok(access), error(503))
    assertFailsWith<CloudFailure> { f.engine.connect(mac) }
    assertIs<CloudDial.Connected>(f.engine.connect(mac))
    val sent = f.calls.filter { it.url.endsWith("/oauth/token") }
    assertEquals(listOf("grant+/=", "second="), sent.map { it.params()["subject_token"] })
    assertTrue(sent.none { "account_session" in it.params() })
    assertFailsWith<RelayUnavailable> { f.engine.connect(mac, refresh = true) }
  }

  @Test fun wrongScopeAndFreshTokenRefusalNeverLeadToAnUnboundedRetry() = runTest {
    val f = Fixture()
    f.discover()
    f.enqueue(ok(token.replace("environment:status ", "")), ok(token), error(401, invalid))
    assertFails { f.engine.status(mac) }
    assertFailsWith<CloudFailure> { f.engine.status(mac) }
    assertEquals(2, f.calls.count { it.url.endsWith("dpop-token") })
  }

  @Test fun switchingAccountsCannotReuseThePriorKeyTokenOrPendingHostDecision() = runTest {
    val f = Fixture()
    val first = f.connected()
    val firstAlias = assertIs<TokenBinding.Dpop>(first.credential.binding).keyAlias
    f.enqueue(ok("""{"requests":[$request]}"""), ok("{}"),
      ok("""{"response":{"id":null,"sessions":[]}}""", "anonymous"), ok(started),
      ok(complete.replace(":\"user\"", ":\"next\""), "other"),
      ok(mint(jwt(subject = "next"))), ok(list), ok(token), ok(online))
    val pending = f.engine.requests().single()
    f.engine.signOut()
    assertNull(f.keys.load(firstAlias))
    f.engine.begin("next@example.org")
    assertNull(f.calls.last { it.url.contains("/client?") }.header("Authorization"))
    assertEquals(CloudAccount("next", "sid"), f.engine.verify("password", "pass"))
    f.engine.discover()
    assertFails { f.engine.approve(pending) }
    assertFalse(f.engine.isCurrent(first))
    assertTrue(f.engine.status(mac).online)
    assertEquals(2, f.calls.count { it.url.endsWith("/dpop-token") })
  }

  @Test fun signedOutRestoreIsLocalAndBeginStillBootstraps() = runTest {
    val f = Fixture()
    assertNull(f.engine.restore())
    assertTrue(f.calls.isEmpty())
    f.enqueue(ok("""{"response":{"id":"client","sessions":[]}}""", "new"), ok(started))
    f.engine.begin("me@example.org")
    assertEquals("new", f.calls.last().header("Authorization"))
  }

  @Test fun staleClerkSessionIsDiscardedOnlyOnDefinitiveAnswers() = runTest {
    for (reply in listOf(error(401), error(403), error(400, """{"errors":[{"code":"authorization_invalid"}]}"""), ok("""{"response":{"sessions":[]}}""", "anonymous"))) {
      val f = Fixture()
      f.vault.write(nativeRef, "old")
      f.enqueue(error(503), reply)
      assertFailsWith<CloudFailure> { f.engine.restore() }
      assertEquals("old", f.vault.read(nativeRef))
      assertNull(f.engine.restore())
      assertNull(f.vault.read(nativeRef))
      assertNull(f.engine().restore())
      assertEquals(2, f.calls.size)
    }
  }

  @Test fun mismatchedRefreshOrRenewalStopsExistingHeadersAndCachedDials() = runTest {
    for (wrong in listOf(descriptor.replace("mac", "other"), descriptor.replace("Version\":2", "Version\":1"))) {
      for (reply in listOf(ok(grant), error(503))) {
        val f = Fixture()
        val old = f.connected()
        f.enqueue(reply, ok(wrong), ok(grant), ok(descriptor), ok(access))
        assertFailsWith<HostMismatch> { f.engine.connect(mac, refresh = true) }
        assertFalse(f.engine.isCurrent(old))
        assertFails { f.engine.headers(old, "GET", "https://mac.example/ws") }
        assertIs<CloudDial.Connected>(f.engine.connect(mac))
        assertTrue(f.responses.isEmpty())
      }
    }
  }

  @Test fun discoveryAndBootstrapRejectHostLocalEndpointsWithoutDroppingLanRoutes() = runTest {
    val f = Fixture()
    f.discover()
    val local = listOf("127.0.0.1", "localhost", "[::1]", "0.0.0.0")
    val rows = local.mapIndexed { index, host ->
      record.replace("mac.example", host).replace("\"mac\"", "\"local-$index\"")
    }
    f.enqueue(ok("""{"environments":[${(rows + record).joinToString(",")}]}"""))
    assertEquals(listOf(mac), f.engine.discover().map { it.id })
    val plan = f.engine.plan(listOf(lan))
    assertEquals(listOf(lan.origin, Origin("https", "mac.example", null)), plan.routes.getValue(mac).map { it.origin })
    assertTrue(plan.deleteCredentials.isEmpty())
    f.enqueue(ok(token))
    for (host in local) {
      f.enqueue(ok(grant.replace("mac.example", host)))
      assertFailsWith<IllegalStateException> { f.engine.connect(mac) }
    }
    assertTrue(f.responses.isEmpty())
    assertTrue(f.calls.none { it.url.endsWith("/.well-known/t3/environment") })
  }

  @Test fun publishOnlyLinksAreNeverDialedAndRenamesKeepAccess() = runTest {
    val f = Fixture()
    val live = f.connected()
    val manual = record.replace(endpoint, """{"providerKind":"manual","httpBaseUrl":"http://127.0.0.1:3773","wsBaseUrl":"ws://127.0.0.1:3773/ws"}""")
    val other = manual.replace("mac", "other")
    val renamed = record.replace("Mac", "Work")
    for (rows in listOf("$renamed,$other", "$other,$renamed")) {
      f.enqueue(ok("""{"environments":[$rows]}"""))
      assertEquals("Work", f.engine.discover().single().label)
      assertTrue(f.engine.isCurrent(live))
    }
    val saved = f.engine.plan(listOf(lan)).routes.getValue(mac)
    f.enqueue(ok("""{"environments":[$manual]}"""))
    assertTrue(f.engine.discover().isEmpty())
    assertEquals(listOf(lan), f.engine.plan(saved).routes.getValue(mac))
    assertFalse(f.engine.isCurrent(live))
    assertFails { f.engine.connect(mac) }
    assertTrue(f.calls.none { "127.0.0.1" in it.url })
  }

  @Test fun endpointErrorsDemoteTheTunnelWithoutUnlinkingOrReusingAccess() = runTest {
    for (reply in listOf(error(403, missing.replace("environment_link_not_found", "managed_endpoint_allocation_not_ready")),
      error(502, """{"code":"environment_endpoint_unavailable"}"""), error(504, """{"code":"environment_endpoint_timed_out"}"""))) {
      val f = Fixture()
      val live = f.connected()
      f.enqueue(reply, ok(grant), ok(descriptor), ok(access))
      assertFailsWith<CloudFailure> { f.engine.connect(mac, refresh = true) }
      val routes = f.engine.plan(listOf(lan), cellular = true).routes.getValue(mac)
      assertEquals(lan, routes.first())
      assertEquals(Provenance.ManagedTunnel, routes.last().source)
      assertFalse(f.engine.isCurrent(live))
      assertIs<CloudDial.Connected>(f.engine.connect(mac))
      assertTrue(f.responses.isEmpty())
    }
  }

  @Test fun confirmedUnlinkSurvivesAnOlderDiscoveryResponse() = runTest {
    val f = Fixture()
    val live = f.connected()
    val tunnel = f.engine.plan(emptyList()).routes.getValue(mac).single()
    val resume = CompletableDeferred<Unit>()
    f.intercept = { if (it.url.endsWith("/environments")) resume.await() }
    f.enqueue(error(403, missing), ok(list))
    val older = async(start = UNDISPATCHED) { f.engine.discover() }
    assertEquals(CloudDial.Revoked, f.engine.connect(mac, refresh = true))
    resume.complete(Unit)
    assertTrue(older.await().isEmpty())
    f.assertUnlinked(live, tunnel)
  }

  @Test fun tunnelFailureCannotHideAConfirmedUnlink() = runTest {
    val f = Fixture()
    val live = f.connected()
    val tunnel = f.engine.plan(emptyList()).routes.getValue(mac).single()
    val resume = CompletableDeferred<Unit>()
    f.intercept = { if (it.url.endsWith("/status")) resume.await() }
    f.enqueue(error(403, missing))
    val status = async(start = UNDISPATCHED) { assertFailsWith<CloudFailure> { f.engine.status(mac) } }
    f.engine.tunnelFailed(live, checkNotNull(f.engine.networkGeneration(mac)))
    resume.complete(Unit)
    status.await()
    f.assertUnlinked(live, tunnel)
  }

  @Test fun repeatedPendingCannotHideAConfirmedUnlink() = retryDuringUnlink(approved = false)

  @Test fun cachedGrantSuccessCannotHideAConfirmedUnlink() = retryDuringUnlink(approved = true)

  private fun retryDuringUnlink(approved: Boolean) = runTest {
    val f = Fixture()
    f.discover()
    val pending = error(403, """{"code":"connect_approval_pending"}""")
    f.enqueue(ok(token), ok(grant), ok(descriptor), pending)
    val first = assertIs<CloudDial.Pending>(f.engine.connect(mac))
    val tunnel = f.engine.plan(emptyList()).routes.getValue(mac).single()
    val resume = CompletableDeferred<Unit>()
    f.intercept = { if (it.url.endsWith("/status")) resume.await() }
    f.enqueue(ok(descriptor), if (approved) ok(access) else pending, error(403, missing))
    val status = async(start = UNDISPATCHED) { assertFailsWith<CloudFailure> { f.engine.status(mac) } }
    val retry = f.engine.connect(mac)
    if (approved) assertIs<CloudDial.Connected>(retry) else assertEquals(first, retry)
    assertEquals(1, f.calls.count { it.url.endsWith("/connect") })
    resume.complete(Unit)
    assertEquals("environment_link_not_found", status.await().reason)
    f.assertUnlinked(retry, tunnel)
  }

  private suspend fun Fixture.assertUnlinked(live: CloudDial, tunnel: ConnectRoute) {
    val paired = tunnel.copy(source = Provenance.PairedOverConnect, credential = CredentialRef("paired"))
    val saved = listOf(lan, tunnel, paired, paired.copy(source = Provenance.Learned, credential = lan.credential))
    if (live is CloudDial.Connected) {
      assertFalse(engine.isCurrent(live))
      assertFails { engine.headers(live, "GET", "https://mac.example/ws") }
    }
    val plan = engine.plan(saved)
    assertEquals(listOf(lan), plan.routes.getValue(mac))
    assertEquals(setOf(CredentialRef("paired")), plan.deleteCredentials)
    assertEquals(setOf(mac), engine.plan(listOf(tunnel)).hidden)
  }

  @Test fun refusalWhileRenewingFencesMintSendAndPublication() = runTest {
    val steps = listOf("/.well-known/t3/environment", "/tokens?", "/oauth/token")
    for ((index, pause) in steps.withIndex()) {
      val f = Fixture()
      val old = f.connected()
      val resume = CompletableDeferred<Unit>()
      f.intercept = { if (pause in it.url) resume.await() }
      val replies = mutableListOf(error(503), ok(descriptor), ok(mint(jwt(""""sid":"sid""""))), ok(access))
      replies.add(index + 1, error(403, missing))
      f.enqueue(*replies.toTypedArray())
      val refresh = async(start = UNDISPATCHED) { f.engine.connect(mac, refresh = true) }
      assertTrue(pause in f.calls.last().url)
      val status = async(start = UNDISPATCHED) { assertFailsWith<CloudFailure> { f.engine.status(mac) } }
      resume.complete(Unit)
      status.await()
      refresh.join()
      assertTrue(refresh.isCancelled)
      assertFalse(f.engine.isCurrent(old))
      assertTrue(f.engine.plan(emptyList()).routes.isEmpty())
      if (index == 0) assertFalse(f.calls.any { "/tokens?" in it.url })
      if (index < 2) assertFalse(f.calls.any { "account_token" in it.params() })
    }
  }

  @Test fun unknownStructuredForbiddenStopsRenewalWithoutUnlinking() = runTest {
    for (body in listOf("""{"error":"forbidden"}""", """{"reason":"unknown"}""", missing.replace("environment_link_not_found", "unknown"))) {
      val f = Fixture()
      val old = f.connected()
      val resume = CompletableDeferred<Unit>()
      f.intercept = { if (it.url.endsWith("/environment")) resume.await() }
      f.enqueue(error(503), error(403, body), ok(descriptor), ok(mint(jwt(""""sid":"sid""""))), ok(access))
      val refresh = async(start = UNDISPATCHED) { f.engine.connect(mac, refresh = true) }
      assertTrue(f.calls.last().url.endsWith("/environment"))
      assertFailsWith<CloudFailure> { f.engine.status(mac) }
      resume.complete(Unit)
      refresh.join()
      assertFalse(f.calls.any { "/tokens?" in it.url })
      assertEquals(1, f.calls.count { it.url.endsWith("/oauth/token") })
      assertFalse(f.engine.isCurrent(old))
      assertFails { f.engine.headers(old, "GET", "https://mac.example/ws") }
      assertTrue(mac in f.engine.plan(emptyList()).routes)
      f.responses.clear()
      f.enqueue(error(503))
      assertFailsWith<RelayUnavailable> { f.engine.connect(mac) }
      assertTrue(f.responses.isEmpty())
    }
  }

  @Test fun trafficRevocationWhileCheckingDescriptorPreventsPlainMintWithoutUnlinking() = runTest {
    val f = Fixture()
    val old = f.connected()
    val resume = CompletableDeferred<Unit>()
    f.intercept = { if (it.url.endsWith("/environment")) resume.await() }
    f.enqueue(error(503), ok(descriptor))
    val refresh = async(start = UNDISPATCHED) { f.engine.connect(mac, refresh = true) }
    val revocation = async(start = UNDISPATCHED) { f.engine.revoke(old) }
    resume.complete(Unit)
    revocation.await()
    refresh.join()
    assertFalse(f.calls.any { "/tokens?" in it.url })
    assertFalse(f.engine.isCurrent(old))
    assertTrue(mac in f.engine.plan(emptyList()).routes)
  }

  @Test fun lateStatusRefusalCannotClearANewerRelayApproval() = runTest {
    val f = Fixture()
    f.connected()
    val resume = CompletableDeferred<Unit>()
    f.intercept = { if (it.url.endsWith("/status")) resume.await() }
    f.enqueue(ok(grant), ok(descriptor), ok(access), error(403, missing))
    val stale = async(start = UNDISPATCHED) { assertFailsWith<CloudFailure> { f.engine.status(mac) } }
    val latest = assertIs<CloudDial.Connected>(f.engine.connect(mac, refresh = true))
    resume.complete(Unit)
    stale.await()
    assertTrue(f.engine.isCurrent(latest))
  }

  @Test fun interruptedAndOversizedRefusalsNeverBecomeOutagesAndClerkRotationSurvives() = runBlocking {
    val client = OkHttpClient.Builder().addInterceptor { chain ->
      val clerk = chain.request().url.host == "clerk.t3.codes"
      val broken = object : InputStream() {
        override fun read(): Int = throw IOException("truncated")
      }
      val body = if (chain.request().url.encodedPath.endsWith("/status")) ByteArray(1_048_577).toResponseBody()
        else broken.source().buffer().asResponseBody()
      Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("test")
        .code(if (clerk) 200 else 403).header("Authorization", "rotated").body(body).build()
    }.build()
    try {
      val f = Fixture()
      f.connected()
      f.transport = OkHttpCloudTransport(client)
      assertEquals(CloudDial.Revoked, f.engine.connect(mac, refresh = true))
      assertEquals(403, assertFailsWith<CloudFailure> { f.engine.status(mac) }.status)
      assertFalse(f.calls.any { "/tokens?" in it.url })
      assertFails { f.engine().restore() }
      assertEquals("rotated", f.vault.read(nativeRef))
    } finally {
      client.dispatcher.executorService.shutdownNow()
    }
  }

  @Test fun hostDecisionsBindDisplayedKeyAndRequestToTheCurrentAccount() = runTest {
    val f = Fixture()
    f.discover()
    f.enqueue(ok("""{"requests":[$request]}"""), ok(request.replace("pending", "approved")),
      ok(request.replace("pending", "rejected")), ok("""{"requests":[${request.replace("n4bQ", "x4bQ")}]}"""))
    val host = f.engine.requests().single()
    assertEquals("EPYM-174E", host.verificationCode)
    assertEquals("approved", f.engine.approve(host).status)
    assertEquals("""{"hostKeyThumbprint":"${host.thumbprint}"}""", f.calls.last().body)
    assertEquals("rejected", f.engine.reject(host).status)
    assertTrue(f.calls.last().url.endsWith("/reject"))
    assertFails { f.engine.requests() }
  }
}
