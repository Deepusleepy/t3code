package dev.deepu.fast.app.cloud

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.sqlite.driver.AndroidSQLiteDriver
import dev.deepu.fast.app.FastAppRoot
import dev.deepu.fast.app.LaunchRequest
import dev.deepu.fast.app.NetworkMonitor
import dev.deepu.fast.app.corePlatform
import dev.deepu.fast.app.coreScope
import dev.deepu.fast.app.fakeSocketThread
import dev.deepu.fast.app.newthread.Shares
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.app.pairNow
import dev.deepu.fast.app.startInFront
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.auth.SealedProofKeys
import dev.deepu.fast.core.cloud.CloudDial
import dev.deepu.fast.core.cloud.CloudHttp
import dev.deepu.fast.core.cloud.CloudResponse
import dev.deepu.fast.core.cloud.ConnectPlanner
import dev.deepu.fast.core.cloud.Provenance
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.outbox.MessageCommand
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.persist.CredentialRef
import dev.deepu.fast.core.persist.NewSubmission
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.Storage
import dev.deepu.fast.core.persist.StorageDispatchers
import dev.deepu.fast.core.persist.StoragePaths
import dev.deepu.fast.core.persist.UserStore
import dev.deepu.fast.core.runtime.ForgetResult
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.NetworkEvent
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ConnectStartupTest {
  @get:Rule val folder = TemporaryFolder()
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
  private val scope = coreScope()
  private val main = MainScope()
  private val sockets = fakeSocketThread()
  private val host = FakeHost(sockets)
  private val world = FakeWorld(host, sockets, environment = "desk", origin = "http://192.168.1.7:3773")
  private val vault = InMemoryVault()
  private val id = EnvironmentId("desk")
  private val http = FakeCloudTransport().apply { restored = true }
  private val display = ConnectDisplayHttp(http)
  private val driver = AndroidSQLiteDriver()
  private val path get() = File(folder.root, "user.db").path
  private val core by lazy { T3Core(corePlatform(folder.root, vault, host, host, scope, { "test" })) }
  private val engine by lazy { core.cloudAccount(display, "test") }

  @After fun close() {
    main.cancel()
    scope.cancel()
    sockets.cancel()
  }

  private fun start() {
    runBlocking { vault.write(CredentialRef("connect.clerk"), "native") }
    core.startInFront()
  }

  private val attached = mutableListOf<EnvironmentId>()
  private val controller by lazy {
    ConnectController(main, engine, display, core::connectRoutes, { core.applyConnectPlan(ConnectPlanner::signOut) }, {
      attached.add(it.credential.environmentId)
      core.attachConnect(engine, it)
    }, nowMs = { http.now })
  }

  private fun select(name: String) {
    val digest = SealedProofKeys(vault).sha256("4:user$name".encodeToByteArray())
    val marker = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    driver.open(path).use { db ->
      db.prepare("INSERT INTO meta(key, value) VALUES (?, 0)").use {
        it.bindText(1, "resume:${name.length}:$name:connect.$marker")
        it.step()
      }
    }
  }

  private fun restoreSelected() {
    compose.runOnUiThread {
      controller.start(
        clear = { UserStore.clearConnectSelections(driver, path) },
        prune = { UserStore.removeConnectSelections(driver, path, it) },
        read = { UserStore.connectSelections(driver, path) },
      )
    }
  }

  private fun awaitMain(condition: () -> Boolean) {
    compose.waitUntil(10_000) {
      shadowOf(Looper.getMainLooper()).idle()
      condition()
    }
  }

  @Test fun handoffsDuringRestoreTriggerOneFollowUpOnlyIfNeeded() {
    start()
    select("desk")
    val entered = CompletableDeferred<Unit>()
    val resume = CompletableDeferred<Unit>()
    http.intercept = { url ->
      if (url.endsWith("/client") && entered.complete(Unit)) {
        resume.await()
        CloudResponse(HttpResponse(503, "{}"))
      } else null
    }
    restoreSelected()
    awaitMain { entered.isCompleted }
    compose.runOnUiThread { repeat(20) { controller.retryStartup() } }
    resume.complete(Unit)
    awaitMain { !controller.busy && attached.isNotEmpty() }
    assertEquals(listOf(id), attached)
    assertEquals(2, http.calls.count { it.url.substringBefore('?').endsWith("/client") })
    compose.runOnUiThread { controller.retryStartup() }
    assertTrue(!controller.busy)
  }

  @Test fun discoveryRetriesOnATimerWithoutNetworkHandoffs() {
    start()
    select("desk")
    http.discoveryFails = true
    restoreSelected()
    fun discoveries() = http.calls.count { it.url.endsWith("/environments") }
    awaitMain { !controller.busy && discoveries() == 2 }
    assertTrue(attached.isEmpty())
    http.discoveryFails = false
    shadowOf(Looper.getMainLooper()).idleFor(1, java.util.concurrent.TimeUnit.SECONDS)
    awaitMain { !controller.busy && attached.isNotEmpty() }
    assertEquals(3, discoveries())
    assertEquals(listOf(id), attached)
  }

  @Test fun noisyHandoffsOnlyRetryTheUnattachedHostAndSignOutClearsParkedSelections() {
    start()
    core.network(NetworkEvent.Unavailable)
    select("desk")
    select("away")
    val entered = CompletableDeferred<Unit>()
    val resume = CompletableDeferred<Unit>()
    http.intercept = { url ->
      when {
        url.endsWith("/environments") -> http.twoComputers()
        url.endsWith("/away/connect") -> {
          if (entered.complete(Unit)) resume.await()
          CloudResponse(HttpResponse(502, "{}"))
        }
        else -> null
      }
    }
    restoreSelected()
    awaitMain { entered.isCompleted }
    compose.runOnUiThread { repeat(20) { controller.retryStartup() } }
    resume.complete(Unit)
    awaitMain { !controller.busy && http.calls.count { it.url.endsWith("/away/connect") } == 2 }
    assertEquals(listOf(id), attached)
    assertEquals(1, http.calls.count { it.url.endsWith("/desk/connect") })
    compose.runOnUiThread {
      repeat(20) { controller.retryStartup() }
      assertTrue(!controller.busy)
      controller.signOut()
    }
    awaitMain { !controller.signingOut }
    assertTrue(!controller.cleanupFailed)
    assertTrue(core.connectRoutes().isEmpty())
    assertTrue(UserStore.connectSelections(driver, path).isEmpty())
    assertEquals(2, http.calls.count { it.url.endsWith("/away/connect") })
  }

  @Test fun parallelExchangesRecheckWithdrawnSelectionsAndPruneUnlinkedMarkers() {
    start()
    core.network(NetworkEvent.Unavailable)
    select("desk")
    select("away")
    select("unlinked")
    val entered = CompletableDeferred<Unit>()
    val away = CompletableDeferred<Unit>()
    val resume = CompletableDeferred<Unit>()
    http.intercept = { url ->
      when {
        url.endsWith("/environments") -> http.twoComputers()
        url.endsWith("/away/connect") -> {
          away.complete(Unit)
          resume.await()
          CloudResponse(HttpResponse(502, "{}"))
        }
        url.endsWith("/desk/connect") -> {
          entered.complete(Unit)
          resume.await()
          null
        }
        else -> null
      }
    }
    restoreSelected()
    awaitMain { entered.isCompleted && away.isCompleted }
    val selections = UserStore.connectSelections(driver, path)
    assertEquals(2, selections.size)
    UserStore.removeConnectSelections(driver, path, selections.filterKeys { ":away:" in it })
    resume.complete(Unit)
    awaitMain { !controller.busy }
    assertEquals(listOf(id), attached)
    assertEquals(1, http.calls.count { it.url.endsWith("/away/connect") })
    assertEquals(1, UserStore.connectSelections(driver, path).size)
  }

  @Test fun forgetDuringExchangeCannotRecreateTheDirectHostAsConnectOnly() = withdrawSelection(direct = true)

  @Test fun removingAParkedSelectionDuringExchangeCancelsItsAttachment() = withdrawSelection(direct = false)

  private fun withdrawSelection(direct: Boolean) {
    start()
    if (direct) core.pairNow(world)
    select("desk")
    val entered = CompletableDeferred<Unit>()
    val resume = CompletableDeferred<Unit>()
    http.intercept = { url ->
      if (url.endsWith("/oauth/token")) {
        entered.complete(Unit)
        resume.await()
      }
      null
    }
    restoreSelected()
    awaitMain { entered.isCompleted }
    if (direct) assertEquals(ForgetResult.Forgotten, runBlocking { core.forget(id) })
    else UserStore.clearConnectSelections(driver, path)
    resume.complete(Unit)
    awaitMain { !controller.busy }
    assertTrue(attached.isEmpty())
    assertTrue(core.environments.value.isEmpty())
    assertTrue(UserStore.connectSelections(driver, path).isEmpty())
    compose.runOnUiThread { controller.retryStartup() }
    assertTrue(!controller.busy)
  }

  @Test fun restartingTheMonitorPublishesInitialFlagsAndIgnoresOldCallbacks() {
    val manager = compose.activity.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val current = manager.activeNetwork!!
    val caps = ShadowNetworkCapabilities.newInstance()
    shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    shadowOf(manager).setNetworkCapabilities(current, caps)
    val routes = mutableListOf<Boolean>()
    val metered = mutableListOf<Boolean>()
    val monitor = NetworkMonitor(manager, {}, metered::add, onRouteChange = routes::add)
    monitor.start()
    try {
      val old = shadowOf(manager).networkCallbacks.single()
      val mobile = ShadowNetworkCapabilities.newInstance()
      shadowOf(mobile).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
      old.onCapabilitiesChanged(current, mobile)
      monitor.stop()
      monitor.start()
      old.onCapabilitiesChanged(current, mobile)
      assertEquals(listOf(false, true, false), routes)
      assertEquals(listOf(false, true, false), metered)
    } finally {
      monitor.stop()
    }
    assertTrue(shadowOf(manager).networkCallbacks.isEmpty())
  }

  @Test fun pairingThroughConnectOpensChatsWithoutPressingBack() {
    start()
    core.network(NetworkEvent.Unavailable)
    val app = object : T3Core by core {
      override fun cloudAccount(http: CloudHttp, appVersion: String) = engine
    }
    val pairings = Pairings(app, main)
    val shares = Shares(app, { null }, main)
    val launches = MutableStateFlow(LaunchRequest(1))
    val fronts = mutableIntStateOf(0)
    compose.setContent {
      FastThemeProvider(false) { FastAppRoot(app, pairings, shares, fronts, launches) }
    }
    fun shown(text: String) = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    compose.waitUntil(15_000) { shown("Sign in with T3 Connect") }
    compose.onNodeWithText("Sign in with T3 Connect").performScrollTo().performClick()
    compose.waitUntil(15_000) { shown("Online") }
    compose.onNodeWithText("Connect").performScrollTo().performClick()
    compose.waitUntil(15_000) { shown("Chats") && !shown("Pair a host") }
    assertEquals(id, core.environments.value.single().id)
  }

  @Test fun startupShowsSavedComputerBeforeRestoringItsTunnelAndPreservesDraftAndOutbox() {
    runBlocking(Dispatchers.IO) {
      val marker = Base64.getUrlEncoder().withoutPadding().encodeToString(SealedProofKeys(vault).sha256("4:userdesk".encodeToByteArray()))
      val storage = Storage.open(driver, StoragePaths(path, File(folder.root, "cache.db").path), { File(it).delete() }, vault,
        StorageDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.IO), scope, { "connect.$marker" })
      val owner = storage.register(id, "Desktop", "https://host.example", "{}", "unused", 1).owner
      val grant = storage.hold(owner)
      val queued = ThreadId("thread-3")
      val payload = CommandWire.message(MessageCommand(queued, "queued", emptyList(), SendMode.Auto), "c", "m")
      storage.user.submit(NewSubmission(OperationId("op"), grant, queued, "m", "queued", 1, "c", payload, 1))
      storage.user.saveDraft(grant, ThreadId("thread-2"), 1, "unfinished")
      grant.release()
      storage.close()
    }
    start()
    core.network(NetworkEvent.Unavailable)
    assertEquals(id, core.environments.value.single().id)
    val cached = core.shell(id)
    assertTrue(core.connectRoutes().isEmpty())
    assertEquals(1, UserStore.connectSelections(driver, path).size)
    restoreSelected()
    awaitMain { !controller.busy && (controller.restored || controller.error != null) }
    assertEquals(null, controller.error)
    assertEquals(id, core.environments.value.single().id)
    assertTrue(cached === core.shell(id))
    assertEquals(Provenance.ManagedTunnel, core.connectRoutes().single().source)
    val thread = core.thread(ThreadRef(id, ThreadId("thread-2")))
    compose.waitUntil(5_000) { thread.unclaimed.value > 0 }
    assertEquals("unfinished", thread.claim(""))
    thread.close()
    driver.open(path).use { db ->
      db.prepare("SELECT text FROM outbox WHERE op = 'op' AND env = 'desk'").use {
        assertTrue(it.step())
        assertEquals("queued", it.getText(0))
      }
    }
    core.network(NetworkEvent.Available)
    compose.waitUntil(5_000) { core.environments.value.singleOrNull()?.link == LinkStatus.Online }
  }

  @Test fun cellularHandoffUsesTheTunnelBeforeTryingTheOldLan() {
    start()
    val manager = compose.activity.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    var cellular = false
    val monitor = NetworkMonitor(manager, core::network, core::metered, onRouteChange = { cellular = it })
    engine.cellular = { cellular }
    monitor.start()
    try {
      val callback = shadowOf(manager).networkCallbacks.single()
      val network = manager.activeNetwork!!
      callback.onAvailable(network)
      val caps = ShadowNetworkCapabilities.newInstance()
      shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
      shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
      callback.onCapabilitiesChanged(network, caps)
      assertEquals(false, cellular)
      core.pairNow(world)
      compose.waitUntil(15_000) { core.environments.value.singleOrNull()?.link == LinkStatus.Online }
      runBlocking(Dispatchers.IO) {
        engine.restore()
        engine.discover()
        core.attachConnect(engine, engine.connect(id) as CloudDial.Connected)
      }
      compose.waitUntil(15_000) { core.environments.value.singleOrNull()?.link == LinkStatus.Online }
      val before = host.connections.size
      shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
      callback.onCapabilitiesChanged(network, caps)
      assertEquals(Provenance.ManagedTunnel, engine.plan(core.connectRoutes()).routes.getValue(id).first().source)
      compose.waitUntil(5_000) { host.connections.size > before }
      assertTrue(host.connections[before].url.startsWith("wss://host.example/"))
      shadowOf(caps).removeTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
      callback.onCapabilitiesChanged(network, caps)
      assertEquals(Provenance.Direct, engine.plan(core.connectRoutes()).routes.getValue(id).first().source)
      shadowOf(caps).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
      callback.onCapabilitiesChanged(network, caps)
      assertEquals(Provenance.ManagedTunnel, engine.plan(core.connectRoutes()).routes.getValue(id).first().source)
    } finally {
      monitor.stop()
    }
  }
}
