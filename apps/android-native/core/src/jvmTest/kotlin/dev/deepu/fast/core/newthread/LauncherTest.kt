package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.engine.LinkState
import dev.deepu.fast.core.engine.ServerInfo
import dev.deepu.fast.core.engine.SessionLoss
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.StreamHandle
import dev.deepu.fast.core.engine.StreamSink
import dev.deepu.fast.core.facts.HostFacts
import dev.deepu.fast.core.facts.facts
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.wire.HostConfig
import dev.deepu.fast.core.lane.wire.LaunchThread
import dev.deepu.fast.core.net.ExitResult
import dev.deepu.fast.core.net.FailureCause
import dev.deepu.fast.core.net.RpcFailed
import dev.deepu.fast.core.outbox.CommandPort
import dev.deepu.fast.core.persist.StoredLaunchDraft
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.wire.JsonReader
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class LauncherTest {
  private val a = EnvironmentId("host-a")
  private val b = EnvironmentId("host-b")

  private class Calls(val tag: String, val payload: String)

  private class Host(val id: EnvironmentId) : SessionPort {
    val calls = ArrayList<Calls>()
    var scratch: suspend () -> String = { """{"projectId":"p-scratch-${id.value}"}""" }
    var launched: suspend (String) -> String = { payload -> """{"threadId":"${LaunchThread.read(JsonReader(payload)).threadId!!.value}","resumed":false}""" }

    override val info: Deferred<ServerInfo> = CompletableDeferred()
    override val ended: Deferred<SessionLoss> = CompletableDeferred()
    override val commands: CommandPort = CommandPort { error("unused") }

    override fun subscribe(tag: String, payload: String, sink: StreamSink): StreamHandle = error("unused")

    override suspend fun <T> call(tag: String, payload: String, read: (JsonReader) -> T): T {
      calls += Calls(tag, payload)
      val reply =
        when (tag) {
          "projects.ensureScratch" -> scratch()
          "orchestration.launchThread" -> launched(payload)
          else -> error("unexpected $tag")
        }
      return read(JsonReader(reply))
    }

    override suspend fun probe(timeoutMs: Long): Boolean = true

    override fun close() = Unit

    fun launches(): List<LaunchThread> = calls.filter { it.tag == "orchestration.launchThread" }.map { LaunchThread.read(JsonReader(it.payload)) }
  }

  private class Disk {
    var stored: StoredLaunchDraft? = null
    var failing = false
    val saved = ArrayList<StoredLaunchDraft>()

    fun save(draft: StoredLaunchDraft): Boolean {
      if (failing) throw IOException("disk full")
      val held = stored
      if (held != null && draft.revision < held.revision) return false
      stored = draft
      saved += draft
      return true
    }
  }

  private inner class Rig(val test: TestScope, links: Map<EnvironmentId, LinkStatus>, stored: StoredLaunchDraft? = null) {
    val ports = links.keys.associateWith { Host(it) }
    val hosts = MutableStateFlow(links.map { (id, link) -> EnvironmentModel(id, id.value, "http://${id.value}", link) })
    val disk = Disk().also { it.stored = stored }
    val errors = ArrayList<Throwable>()
    private var ids = 0
    val launcher =
      Launcher(
        test.backgroundScope, stored, links.keys, { draft -> disk.save(draft) },
        { id -> ports[id]?.let { HostPort(MutableStateFlow(it), MutableStateFlow(LinkState.Online), {}) } },
        hosts, MutableStateFlow(links.keys.associateWith(::factsOf)), { null }, { "id-${++ids}" }, 400, errors::add,
      )

    fun link(id: EnvironmentId, link: LinkStatus) {
      hosts.value = hosts.value.map { if (it.id == id) it.copy(link = link) else it }
    }

    fun pass(ms: Long = 100) {
      test.advanceTimeBy(ms)
      test.runCurrent()
    }
  }

  private fun factsOf(id: EnvironmentId): HostFacts = HostConfig.read(JsonReader(Golden.text("plain/HostConfig"))).facts(id, null, live = true)

  private fun refusal(): Nothing =
    throw RpcFailed("orchestration.launchThread", ExitResult.Failure(listOf(FailureCause.Fail("OrchestrationV2ThreadLaunchError", null, """{"_tag":"OrchestrationV2ThreadLaunchError","message":"No."}"""))))

  @Test
  fun aDraftStaysOnTheHostItWasWrittenForWhenAnotherHostComesOnline() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Offline, b to LinkStatus.Online))
    val handle = rig.launcher.open()
    assertEquals(b, handle.model.value.host)
    handle.edit("Ship the release")
    rig.pass()
    rig.link(a, LinkStatus.Online)
    rig.pass()
    assertEquals(b, handle.model.value.host)
    handle.start()
    rig.pass()
    assertIs<LaunchPhase.Started>(handle.model.value.phase)
    assertEquals(emptyList(), rig.ports.getValue(a).calls.map { it.tag })
    assertEquals(listOf("Ship the release"), rig.ports.getValue(b).launches().map { it.initialMessage?.text })
  }

  @Test
  fun startSendsNothingWhenTheDestinationMovedAfterTheScreenShowedIt() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Offline, b to LinkStatus.Online))
    val handle = rig.launcher.open()
    handle.receive("Shared from another app")
    assertEquals(b, handle.model.value.host)
    rig.link(a, LinkStatus.Online)
    handle.start()
    rig.pass()
    assertEquals(LaunchPhase.Failed(LaunchFailure.Changed, null), handle.model.value.phase)
    assertTrue(rig.ports.values.all { it.calls.isEmpty() })
    assertEquals(a, handle.model.value.host)
    handle.start()
    rig.pass()
    assertIs<LaunchPhase.Started>(handle.model.value.phase)
    assertEquals(1, rig.ports.getValue(a).launches().size)
    assertTrue(rig.ports.getValue(b).calls.isEmpty())
  }

  @Test
  fun aLockedRetryGoesOnlyToItsOwnHostAndIsNotPossibleWithoutIt() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online, b to LinkStatus.Online))
    rig.ports.getValue(a).launched = { refusal() }
    val handle = rig.launcher.open()
    handle.edit("Only for host A")
    handle.start()
    rig.pass()
    assertTrue(handle.model.value.locked)
    assertEquals(LaunchFailure.Refused, (handle.model.value.phase as LaunchPhase.Failed).reason)
    rig.hosts.value = rig.hosts.value.filter { it.id != a }
    rig.pass()
    handle.start()
    rig.pass()
    assertTrue(rig.ports.getValue(b).calls.isEmpty())
    assertEquals(null, handle.model.value.host)
    assertTrue(StartBlocker.NoHost in handle.model.value.blockers)
    rig.launcher.hostGone(a)
    rig.pass()
    assertFalse(handle.model.value.locked)
    assertEquals("Only for host A", handle.model.value.text)
    assertEquals(b, handle.model.value.host)
  }

  @Test
  fun aLaunchThatCannotBeSavedFirstIsNeverSentAndTheTextStays() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    rig.disk.failing = true
    val handle = rig.launcher.open()
    handle.edit("Write the migration")
    rig.pass(1_000)
    handle.start()
    rig.pass()
    assertEquals(LaunchPhase.Failed(LaunchFailure.NotSaved, null), handle.model.value.phase)
    assertFalse(handle.model.value.locked)
    assertEquals("Write the migration", handle.model.value.text)
    assertTrue(rig.ports.getValue(a).launches().isEmpty())
    rig.disk.failing = false
    handle.start()
    rig.pass()
    assertIs<LaunchPhase.Started>(handle.model.value.phase)
    assertEquals(1, rig.ports.getValue(a).launches().size)
    val sent = rig.ports.getValue(a).launches().single()
    assertEquals(listOf(sent), rig.disk.saved.mapNotNull { draft -> draft.sent?.let { LaunchThread.read(JsonReader(it)) } })
  }

  @Test
  fun forgettingTheHostWhileScratchIsMadeEndsTheAttemptAndALateReplyChangesNothing() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    val made = CompletableDeferred<String>()
    rig.ports.getValue(a).scratch = { made.await() }
    val handle = rig.launcher.open()
    handle.pickProject(ProjectPick.Scratch)
    handle.edit("Try an idea")
    handle.start()
    rig.pass()
    assertEquals(LaunchPhase.Starting, handle.model.value.phase)
    rig.launcher.hostGone(a)
    rig.pass()
    assertEquals(LaunchPhase.Editing, handle.model.value.phase)
    assertEquals("Try an idea", handle.model.value.text)
    made.complete("""{"projectId":"p-scratch"}""")
    rig.pass()
    assertEquals(LaunchPhase.Editing, handle.model.value.phase)
    assertFalse(handle.model.value.locked)
    assertTrue(rig.ports.getValue(a).launches().isEmpty())
    handle.edit("Try an idea, again")
    rig.pass()
    assertEquals("Try an idea, again", handle.model.value.text)
  }

  @Test
  fun forgettingTheHostWhileItsLaunchIsOutIgnoresTheLateAnswer() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    val answered = CompletableDeferred<Unit>()
    val port = rig.ports.getValue(a)
    val normal = port.launched
    port.launched = { payload -> answered.await().let { normal(payload) } }
    val handle = rig.launcher.open()
    handle.edit("Refactor the store")
    handle.start()
    rig.pass()
    assertEquals(1, port.launches().size)
    assertTrue(handle.model.value.locked)
    val stored = assertNotNull(rig.launcher.hostGone(a))
    rig.disk.save(stored)
    assertNull(stored.sent)
    assertNull(stored.environment)
    answered.complete(Unit)
    rig.pass(1_000)
    assertEquals(LaunchPhase.Editing, handle.model.value.phase)
    assertFalse(handle.model.value.locked)
    assertEquals("Refactor the store", handle.model.value.text)
    assertNull(rig.disk.stored?.sent)
    assertNull(rig.disk.stored?.environment)
  }

  @Test
  fun textSharedWhileALaunchIsLockedWaitsForTheNextThreadAndIsNeverSentWithIt() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    val port = rig.ports.getValue(a)
    port.launched = { refusal() }
    val handle = rig.launcher.open()
    handle.edit("First thread")
    handle.start()
    rig.pass()
    assertTrue(handle.model.value.locked)
    handle.receive("Shared later")
    rig.pass()
    assertEquals("First thread", handle.model.value.text)
    assertEquals("Shared later", handle.model.value.kept)
    port.launched = { payload -> """{"threadId":"${LaunchThread.read(JsonReader(payload)).threadId!!.value}","resumed":false}""" }
    handle.start()
    rig.pass()
    assertIs<LaunchPhase.Started>(handle.model.value.phase)
    assertEquals(listOf("First thread", "First thread"), port.launches().map { it.initialMessage?.text })
    assertEquals("Shared later", rig.launcher.open().model.value.text)
  }
}
