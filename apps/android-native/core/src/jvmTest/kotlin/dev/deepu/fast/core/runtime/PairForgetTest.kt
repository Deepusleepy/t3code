package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.attach.ImageRef
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.PreparedImage
import dev.deepu.fast.core.auth.PairFailure
import dev.deepu.fast.core.engine.AheadLimits
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.net.Blobs
import dev.deepu.fast.core.net.FileBlobs
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.newthread.NewThreadHandle
import dev.deepu.fast.core.newthread.StartBlocker
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** Pairing and forgetting hosts through the real core, with two hosts, a disk that fails and a network that hangs. */
@OptIn(ExperimentalCoroutinesApi::class)
class PairForgetTest {
  private val home = EnvironmentId(FakeWorld.ENVIRONMENT)
  private val away = EnvironmentId("env-away")

  private class Rig(scope: TestScope) {
    val core = CoreRig(scope)
    val own = File(core.temp.dir, "images").apply { mkdirs() }
    val cache = File(core.temp.dir, "image-cache").apply { mkdirs() }
    val awayHost = FakeHost(scope.backgroundScope)
    val awayWorld = FakeWorld(awayHost, scope.backgroundScope, environment = "env-away", origin = AWAY)
    val exchanges = ArrayList<String>()
    var before: suspend (url: String) -> Unit = {}
    var answered: suspend (url: String) -> Unit = {}
    var purges = true

    init {
      val files = FileBlobs({ core.world.attachments.transport }, own, cache, io = StandardTestDispatcher(scope.testScheduler))
      core.blobs = object : Blobs by files {
        override suspend fun purge(prefix: String) = purges && files.purge(prefix)
      }
      core.http = HttpTransport { request ->
        if (request.url.endsWith("/oauth/token")) exchanges += request.url
        before(request.url)
        hostOf(request.url).execute(request).also { answered(request.url) }
      }
      core.sockets = WireSocketFactory { url, headers, listener -> hostOf(url).open(url, headers, listener) }
    }

    private fun hostOf(url: String) = if (AWAY.substringAfter("://") in url) awayHost else core.host

    fun link(env: EnvironmentId) = core.core.environments.value.single { it.id == env }.link

    private var sent: String? = null

    /** The first host's one sent picture, as another device sees it: fetched from the host unless it already was. */
    suspend fun download(): File {
      val id = sent ?: send().also { sent = it }
      return File(assertNotNull(core.core.imageFile(EnvironmentId(FakeWorld.ENVIRONMENT), ImageRef("elsewhere", id, "photo.png", "image/png", 900))).path)
    }

    private suspend fun send(): String {
      val screen = core.screen(core.ref(1))
      core.pass()
      screen.handle.attach(listOf(photo()))
      core.pass()
      assertNotNull(screen.handle.send("", screen.model.composer, screen.handle.images.value.images))
      core.pass(2_000)
      screen.leave()
      return core.world.attachments.stored.keys.single()
    }

    fun photo(ready: CompletableDeferred<Unit>? = null) = ImageSource {
      ready?.await()
      val file = File(own, "photo.png").apply { writeBytes(ByteArray(900)) }
      val thumb = File(own, "photo.png.thumb").apply { writeBytes(ByteArray(9)) }
      PreparedImage(file.path, thumb.path, "photo.png", "image/png", 900, 4, 4)
    }
  }

  private suspend fun TestScope.paired(both: Boolean = false, ahead: AheadLimits = AheadLimits()): Rig {
    val rig = Rig(this)
    rig.core.ahead = ahead
    rig.core.start()
    rig.core.pair()
    if (both) assertIs<PairResult.Paired>(rig.core.core.pair(rig.awayWorld.pairingLink))
    rig.core.pass(1_000)
    rig.exchanges.clear()
    return rig
  }

  private fun at(origin: String) = FakeWorld.PAIRING_LINK.replace(FakeWorld.ORIGIN, origin)

  @Test
  fun aFingerOnOneHostDoesNotWakeAnother() = runTest {
    val rig = paired(both = true)
    rig.core.pass(5_000)
    val screen = rig.core.screen(rig.core.ref(1))
    rig.core.pass(1_000)
    rig.awayHost.refuseUpgrades = 429
    rig.awayHost.killAll()
    rig.core.pass(60_000)
    val before = rig.awayHost.connections.size
    repeat(1_200) {
      rig.core.core.touched()
      rig.core.pass(50)
    }
    assertTrue(rig.awayHost.connections.size - before <= 5, "${rig.awayHost.connections.size - before} tries in a minute of scrolling elsewhere")
    screen.leave()
  }

  @Test
  fun finishingAForgetNeverRemovesAPairingMadeSinceNorWhatItFetched() = runTest {
    val rig = paired()
    val core = rig.core.core
    val old = rig.download()
    rig.purges = false
    assertEquals(ForgetResult.Unfinished, core.forget(home))
    assertTrue(old.exists())

    val granted = CompletableDeferred<Unit>()
    rig.before = { url -> if (url.endsWith("/oauth/token")) granted.await() }
    val pairing = async { core.pair(FakeWorld.PAIRING_LINK) }
    rig.core.pass()
    val finishing = async { core.finishForgetting() }
    rig.core.pass()
    granted.complete(Unit)
    rig.core.pass(1_000)
    assertIs<PairResult.Paired>(pairing.await())
    finishing.await()
    assertEquals(LinkStatus.Online, rig.link(home))

    val fresh = rig.download()
    assertFalse(core.finishForgetting())
    assertTrue(old.exists())
    rig.purges = true
    assertTrue(core.finishForgetting())
    assertFalse(old.exists())
    assertTrue(fresh.exists())
    rig.core.restart()
    rig.core.pass(1_000)
    assertEquals(LinkStatus.Online, rig.link(home))
    assertTrue(fresh.exists())
  }

  @Test
  fun finishingAForgetDeletesWhatTheFirstTryCouldNot() = runTest {
    val rig = paired()
    val old = rig.download()
    rig.purges = false
    rig.core.driver.failEvery = { sql -> if (sql.startsWith("DELETE FROM thread_")) IOException("disk says no") else null }
    assertEquals(ForgetResult.Unfinished, rig.core.core.forget(home))
    rig.purges = true
    assertFalse(rig.core.core.finishForgetting())
    assertFalse(old.exists())
    rig.core.driver.failEvery = null
    assertTrue(rig.core.core.finishForgetting())
  }

  private suspend fun TestScope.pairedWithWork(): Rig {
    val rig = paired(both = true, ahead = AheadLimits(threads = 0, threadsMetered = 0))
    rig.core.storeDraft(rig.core.ref(1), "Still mine")
    rig.core.core.share("shared", "Shared", emptyList())
    rig.core.pass(1_000)
    return rig
  }

  @Test
  fun aForgetThatFailsAtAnyStepBeforeItIsStoredLeavesTheHostWorking() = runTest {
    val whole = pairedWithWork()
    val before = whole.core.driver.stepped.size
    assertEquals(ForgetResult.Forgotten, whole.core.core.forget(home))
    val steps = whole.core.driver.stepped.drop(before).map { it.second }
    val stored = steps.indexOfFirst { it.startsWith("DELETE FROM registrations") }.let { from -> from + steps.drop(from).indexOf("COMMIT") }
    assertTrue(steps.take(stored).any { it.startsWith("INSERT OR REPLACE INTO launch_drafts") }, steps.toString())
    val dead = ArrayList<String>()
    for (step in 0..stored) {
      val rig = pairedWithWork()
      var left = step
      var broken: String? = null
      rig.core.driver.failEvery = { sql ->
        if (left-- == 0) broken = sql
        if (sql == broken) IOException("disk says no") else null
      }
      val result = rig.core.core.forget(home)
      rig.core.driver.failEvery = null
      if (result != ForgetResult.Failed) continue
      rig.core.pass(1_000)
      val works =
        rig.link(home) == LinkStatus.Online && rig.core.stored(rig.core.ref(1)).first?.text == "Still mine" &&
          rig.core.core.newThread().run { model.value.host.also { close() } } == home
      if (!works) dead += "$step: ${steps[step]}"
    }
    assertEquals(emptyList(), dead)
  }

  @Test
  fun aRemovedAddressIsNoLongerTrustedWithACode() = runTest {
    val rig = paired()
    val routes = checkNotNull(rig.core.core.host(home))
    routes.addRoute("https://tunnel.example")
    rig.core.pass()
    routes.removeRoute(FakeWorld.ORIGIN)
    rig.core.pass()
    assertEquals(listOf("https://tunnel.example"), routes.model.value.routes.map { it.origin })
    rig.exchanges.clear()
    val refused = assertIs<PairResult.Failed>(rig.core.core.pair(FakeWorld.PAIRING_LINK))
    assertEquals(PairFailure.AlreadySaved, refused.reason)
    assertEquals(emptyList(), rig.exchanges)
  }

  @Test
  fun nothingIsPairedWhileTheSavedHostsCannotBeRead() = runTest {
    val rig = paired()
    rig.core.core.rename(home, "Desk")
    rig.core.pass()
    rig.core.driver.failEvery = { sql -> if (sql.startsWith("SELECT") && sql.contains("FROM registrations")) IOException("disk says no") else null }
    assertIs<PairResult.Failed>(rig.core.core.pair(at("https://elsewhere.example")))
    assertEquals(emptyList(), rig.exchanges)
  }

  @Test
  fun aRefusedAddressComesWithAdviceThatWorks() = runTest {
    val rig = Rig(this)
    rig.core.start()
    assertIs<PairResult.Paired>(rig.core.core.pair(at("https://desk.example")))
    rig.core.pass()
    suspend fun advice(origin: String) = assertIs<PairResult.Failed>(rig.core.core.pair(at(origin))).message
    val lan = advice("http://192.168.1.20:3773")
    assertTrue("https://desk.example" in lan && "forget" in lan && "settings" !in lan, lan)
    val tunnel = advice("https://tunnel.example")
    assertTrue("https://desk.example" in tunnel && "settings" in tunnel, tunnel)
  }

  @Test
  fun pairingAgainKeepsTheOtherAddressesUnlessTheyAreLessSafe() = runTest {
    val rig = paired()
    checkNotNull(rig.core.core.host(home)).addRoute("https://tunnel.example")
    rig.core.pass()
    rig.core.pair()
    rig.core.pass()
    fun saved() = checkNotNull(rig.core.core.host(home)).model.value.routes.map { it.origin }
    assertEquals(listOf(FakeWorld.ORIGIN, "https://tunnel.example"), saved())
    assertIs<PairResult.Paired>(rig.core.core.pair(at("https://tunnel.example")))
    rig.core.restart()
    rig.core.pass()
    assertEquals(listOf("https://tunnel.example"), saved())
    assertEquals(LinkStatus.Online, rig.link(home))
  }

  @Test
  fun aHostThatNeverAnswersEndsItsPairingInTimeAndHoldsUpNothingElse() = runTest {
    for (silent in listOf("/.well-known/t3/environment", "/oauth/token")) {
      val rig = paired()
      rig.before = { url -> if (url == AWAY + silent) awaitCancellation() }
      val pairing = async { rig.core.core.pair(rig.awayWorld.pairingLink) }
      rig.core.pass()
      val forgetting = async { rig.core.core.forget(home) }
      rig.core.pass()
      assertTrue(forgetting.isCompleted, "forget waits for $silent")
      rig.core.pass(20_000)
      assertTrue(pairing.isCompleted, "pairing still waits for $silent")
      assertEquals(PairFailure.Unreachable, assertIs<PairResult.Failed>(pairing.await()).reason)
      assertTrue(rig.core.vault.secrets.isEmpty())
      assertEquals(emptyList(), rig.core.core.environments.value)
    }
  }

  @Test
  fun aHostForgottenWhileItPairsAgainStaysForgotten() = runTest {
    for (slow in listOf("/.well-known/t3/environment", "/oauth/token")) {
      val rig = paired()
      val answer = CompletableDeferred<Unit>()
      rig.before = { url -> if (url.endsWith(slow)) answer.await() }
      val again = async { rig.core.core.pair(FakeWorld.PAIRING_LINK) }
      val other = async { rig.core.core.pair(rig.awayWorld.pairingLink) }
      rig.core.pass()
      assertEquals(ForgetResult.Forgotten, rig.core.core.forget(home), slow)
      answer.complete(Unit)
      rig.core.pass(1_000)
      assertIs<PairResult.Failed>(again.await(), slow)
      if (slow != "/oauth/token") assertEquals(listOf("$AWAY/oauth/token"), rig.exchanges)
      assertEquals(PairResult.Paired(away), other.await(), slow)
      assertEquals(1, rig.core.vault.secrets.keys.count { !it.key.startsWith("dpop.") }, slow)
      rig.core.restart()
      rig.core.pass(1_000)
      assertEquals(listOf(away), rig.core.core.environments.value.map { it.id }, slow)
      rig.before = {}
      rig.core.pair()
      rig.core.pass()
      assertEquals(LinkStatus.Online, rig.link(home), slow)
    }
  }

  @Test
  fun aGrantThatArrivedIsSavedWhateverHappensMeanwhile() = runTest {
    val lost = ArrayList<String>()
    for (moment in listOf("cancelled before it is read", "cancelled while it is saved", "saved slower than the limit")) {
      val rig = paired()
      val saved = CompletableDeferred<Unit>()
      val answer = CompletableDeferred<Unit>()
      rig.answered = { url ->
        if (url == "$AWAY/oauth/token") {
          answer.await()
          rig.core.vault.holdAfterWrite = saved
        }
      }
      var result: PairResult? = null
      val pairing = launch { result = rig.core.core.pair(rig.awayWorld.pairingLink) }
      rig.core.pass()
      if (moment == "cancelled before it is read") rig.core.registry.holding = true
      answer.complete(Unit)
      rig.core.settle()
      if (moment.startsWith("cancelled")) pairing.cancel() else rig.core.pass(30_000)
      rig.core.settle()
      rig.core.registry.release()
      rig.core.pass()
      saved.complete(Unit)
      rig.core.pass(1_000)
      if (result != PairResult.Paired(away) || rig.link(away) != LinkStatus.Online) lost += "$moment: $result"
    }
    assertEquals(emptyList(), lost)
  }

  @Test
  fun aPairingCanBeCancelledUntilTheHostHasGrantedIt() = runTest {
    val rig = paired()
    val secrets = rig.core.vault.secrets.toMap()
    var result: PairResult? = null
    rig.before = { url -> if (url == "$AWAY/oauth/token") awaitCancellation() }
    val given = launch { result = rig.core.core.pair(rig.awayWorld.pairingLink) }
    rig.core.pass()
    given.cancel()
    rig.core.pass()
    assertNull(result)
    assertTrue(given.isCompleted)
    assertTrue(secrets == rig.core.vault.secrets)
    assertEquals(listOf(home), rig.core.core.environments.value.map { it.id })

    rig.before = {}
    rig.core.driver.afterCommit = { _, writes -> if (writes.any { it.startsWith("INSERT INTO registrations") }) rig.core.disk.holding = true }
    val late = launch { result = rig.core.core.pair(rig.awayWorld.pairingLink) }
    rig.core.pass()
    assertTrue(rig.core.disk.holding)
    late.cancel()
    rig.core.pass()
    rig.core.driver.afterCommit = null
    rig.core.disk.release()
    rig.core.pass()
    assertEquals(PairResult.Paired(away), result, "a pairing that was made is reported, not called off")
    assertEquals(LinkStatus.Online, rig.link(away))
  }

  @Test
  fun anUnsentDraftOnAForgottenHostNeverMovesToAnother() = runTest {
    val kinds =
      mapOf<String, suspend Rig.(NewThreadHandle, CompletableDeferred<Unit>) -> Unit>(
        "a photo" to { draft, _ -> draft.attach(listOf(photo())) },
        "a photo still preparing" to { draft, ready -> draft.attach(listOf(photo(ready))) },
        "shared text" to { draft, _ -> core.core.share("shared", "Shared", emptyList(), into = draft.draft) },
        "typed text" to { draft, _ -> draft.edit("Typed") },
      )
    val moved = ArrayList<String>()
    for ((kind, write) in kinds) {
      val rig = paired(both = true)
      val draft = rig.core.core.newThread()
      rig.core.pass()
      assertEquals(listOf(LinkStatus.Online, LinkStatus.Online), rig.core.core.environments.value.map { it.link })
      assertEquals(home, draft.model.value.host, kind)
      val ready = CompletableDeferred<Unit>()
      rig.write(draft, ready)
      rig.core.pass()
      assertEquals(if (kind == "a photo still preparing") 1 else 0, draft.model.value.preparing, kind)
      assertEquals(ForgetResult.Forgotten, rig.core.core.forget(home), kind)
      rig.core.pass(1_000)
      ready.complete(Unit)
      rig.core.pass(1_000)
      val blocked = draft.model.value.host == null && StartBlocker.NoHost in draft.model.value.blockers
      draft.close()
      rig.core.restart()
      rig.core.pass(1_000)
      val again = rig.core.core.newThread(draft.draft)
      rig.core.pass()
      assertTrue(again.model.value.text.isNotEmpty() || again.model.value.images.isNotEmpty(), kind)
      if (!blocked || again.model.value.host != null) moved += kind
      again.pickHost(away)
      rig.core.pass()
      assertEquals(away, again.model.value.host, kind)
      again.close()
    }
    assertEquals(emptyList(), moved)
  }

  @Test
  fun aNewThreadStartsOnAComputerThatIsThereAfterTheLastUsedOneWasForgotten() = runTest {
    val rig = paired(both = true)
    rig.core.core.newThread().run {
      pickHost(home)
      leave()
    }
    rig.core.pass(1_000)
    rig.core.restart()
    rig.core.pass(1_000)
    assertEquals(ForgetResult.Forgotten, rig.core.core.forget(home))
    rig.core.pass(1_000)
    assertEquals(away, rig.core.core.newThread().model.value.host)
  }

  @Test
  fun aPhotoLeftByAnEarlierRunStaysPutWhenItsHostIsForgotten() = runTest {
    val rig = paired(both = true)
    val left = rig.core.core.newThread().run {
      attach(listOf(rig.photo()))
      close()
      draft
    }
    rig.core.pass(1_000)
    rig.core.restart()
    rig.core.pass(1_000)
    assertEquals(ForgetResult.Forgotten, rig.core.core.forget(home))
    rig.core.pass(1_000)
    val draft = rig.core.core.newThread(left)
    rig.core.pass()
    assertEquals(1, draft.model.value.images.size)
    assertNull(draft.model.value.host)
    draft.close()
  }

  private companion object {
    const val AWAY = "http://away.t3.local"
  }
}
