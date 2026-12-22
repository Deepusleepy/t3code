package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import dev.deepu.fast.core.attach.LaunchImages
import dev.deepu.fast.core.attach.LocalImage
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.engine.Freshness
import dev.deepu.fast.core.engine.LinkState
import dev.deepu.fast.core.engine.ServerInfo
import dev.deepu.fast.core.engine.SessionLoss
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.ShellView
import dev.deepu.fast.core.engine.StreamHandle
import dev.deepu.fast.core.engine.StreamSink
import dev.deepu.fast.core.engine.ViewSource
import dev.deepu.fast.core.facts.HostFacts
import dev.deepu.fast.core.facts.facts
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.wire.HostConfig
import dev.deepu.fast.core.lane.wire.InteractionMode as WireInteractionMode
import dev.deepu.fast.core.lane.wire.LaunchThread
import dev.deepu.fast.core.lane.wire.ReadProjectFile
import dev.deepu.fast.core.lane.wire.RuntimeMode as WireRuntimeMode
import dev.deepu.fast.core.lane.wire.WorkspaceKind
import dev.deepu.fast.core.net.ExitResult
import dev.deepu.fast.core.net.FailureCause
import dev.deepu.fast.core.net.ReplyTimeout
import dev.deepu.fast.core.net.RpcFailed
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.outbox.AttachmentRef
import dev.deepu.fast.core.outbox.CommandPort
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.outbox.UploadOutcome
import dev.deepu.fast.core.persist.LaunchClaim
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

@OptIn(ExperimentalCoroutinesApi::class)
class LauncherTest {
  private val a = EnvironmentId("host-a")
  private val b = EnvironmentId("host-b")

  private class Calls(val tag: String, val payload: String)

  private class Host(val id: EnvironmentId) : SessionPort {
    val calls = ArrayList<Calls>()
    var scratch: suspend () -> String = { """{"projectId":"p-scratch-${id.value}"}""" }
    var file: suspend () -> String = { """{"relativePath":"t3.json","contents":"","byteLength":0,"truncated":false,"exists":false}""" }
    var launched: suspend (String) -> String = { payload -> """{"threadId":"${LaunchThread.read(JsonReader(payload)).threadId!!.value}","resumed":false}""" }

    override val info: Deferred<ServerInfo> = CompletableDeferred()
    override val ended: Deferred<SessionLoss> = CompletableDeferred()
    override val commands: CommandPort = CommandPort { error("unused") }
    override val heardAtMs = 0L
    override val isLoading = false

    override fun subscribe(tag: String, payload: String, sink: StreamSink): StreamHandle = error("unused")

    override suspend fun <T> call(tag: String, payload: String, read: (JsonReader) -> T): T {
      calls += Calls(tag, payload)
      val reply =
        when (tag) {
          "projects.ensureScratch" -> scratch()
          "projects.readFile" -> file()
          "orchestration.launchThread" -> launched(payload)
          else -> error("unexpected $tag")
        }
      return read(JsonReader(reply))
    }

    override suspend fun probe(timeoutMs: Long): Boolean = true

    override fun close() = Unit

    fun roots() = calls.filter { it.tag == "projects.readFile" }.map { ReadProjectFile.read(JsonReader(it.payload)).cwd }

    fun launches(): List<LaunchThread> = calls.filter { it.tag == "orchestration.launchThread" }.map { LaunchThread.read(JsonReader(it.payload)) }
  }

  private class Disk {
    var stored: StoredLaunchDraft? = null
    var failing = false
    val saved = ArrayList<StoredLaunchDraft>()
    val claims = ArrayList<Triple<EnvironmentId, String, List<String>>>()

    fun save(draft: StoredLaunchDraft, claim: LaunchClaim? = null): Boolean {
      if (failing) throw IOException("disk full")
      claim?.let { claims += Triple(it.env, it.messageId, it.uploadIds) }
      val held = stored
      if (held != null && draft.revision < held.revision) return false
      stored = draft
      saved += draft
      return true
    }
  }

  private class Pictures : LaunchImages {
    var outcome: UploadOutcome = UploadOutcome.Uploaded(mapOf(IMAGE.id to AttachmentRef("image", "pending-1", IMAGE.name, IMAGE.mimeType, IMAGE.sizeBytes)))
    val uploads = ArrayList<Pair<EnvironmentId, List<String>>>()
    var claimed = 0
    var reopened = 0
    var cleared = 0

    override val tray = MutableStateFlow(HeldImages.NONE)

    override val kept = MutableStateFlow(HeldImages.NONE)

    override fun take(sources: List<ImageSource>, open: () -> Boolean): Deferred<Intake> = CompletableDeferred(Intake.nowhere(sources.size))

    override fun detach(id: String, allowed: () -> Boolean) = Unit

    override suspend fun upload(env: EnvironmentId, ids: List<String>): UploadOutcome = outcome.also { uploads += env to ids }

    override fun unkeep() = Unit

    override suspend fun sent(claim: LaunchClaim, ids: List<String>) {
      val refs = (outcome as? UploadOutcome.Uploaded)?.refs.orEmpty()
      tray.value = tray.value.copy(images = tray.value.images.filterNot { it.id in ids || refs[it.id]?.id in claim.uploadIds })
    }

    override suspend fun claimed() {
      claimed++
    }

    override fun reopened() {
      reopened++
    }

    override fun retry() = Unit

    override fun clearing() = Unit

    override suspend fun clear(commit: suspend () -> Boolean): Boolean = commit().also { if (it) cleared++ }
  }

  private inner class Rig(val test: TestScope, links: Map<EnvironmentId, LinkStatus>, stored: StoredLaunchDraft? = null, shell: ShellState? = null, config: String = Golden.text("plain/HostConfig"), val pictures: Pictures = Pictures()) {
    val ports = links.keys.associateWith { Host(it) }
    val sessions = ports.mapValues { MutableStateFlow<SessionPort?>(it.value) }
    val hosts = MutableStateFlow(links.map { (id, link) -> EnvironmentModel(id, id.value, "http://${id.value}", link) })
    val facts = MutableStateFlow(links.keys.associateWith { factsOf(it, config) })
    val shells = shell?.let { MutableStateFlow(ShellView(1, it, ViewSource.Live, Freshness.Current)) }
    val views = links.keys.associateWith { shells }.toMutableMap()
    val disk = Disk().also { it.stored = stored }
    val errors = ArrayList<Throwable>()
    val paintedWhile = ArrayList<LaunchPhase>()
    var paintFault: RuntimeException? = null
    private var ids = 0
    val launcher: Launcher =
      Launcher(
        test.backgroundScope, stored, links.keys, { draft, claim, _ -> disk.save(draft, claim) },
        { id -> sessions[id]?.let { HostPort(it, MutableStateFlow(LinkState.Online), {}) } },
        hosts, facts, views::get, { "id-${++ids}" }, 400, errors::add, pictures,
      ) { _, _, _ ->
        paintedWhile += launcher.state.value.phase
        paintFault?.let { throw it }
      }

    fun facts(change: (HostFacts) -> HostFacts) {
      facts.value = facts.value.mapValues { change(it.value) }
    }

    fun link(id: EnvironmentId, link: LinkStatus) {
      hosts.value = hosts.value.map { if (it.id == id) it.copy(link = link) else it }
    }

    fun pass(ms: Long = 100) {
      test.advanceTimeBy(ms)
      test.runCurrent()
    }
  }

  @Test
  fun anArchivedProjectIsNeverOfferedOrDefaultedAndAStrandedDraftStaysRecoverable() = runTest {
    val snapshotJson =
      """{"kind":"snapshot","snapshot":{"schemaVersion":2,"snapshotSequence":10,"projects":[""" +
        """{"id":"p-archived","title":"Old Repo","workspaceRoot":"/work/old","repositoryIdentity":null,"createdAt":"2026-12-15T01:00:00.000Z","updatedAt":"2026-12-15T09:00:00.000Z","archivedAt":"2026-12-15T08:30:00.000Z"},""" +
        """{"id":"p-live","title":"Live Repo","workspaceRoot":"/work/live","repositoryIdentity":null,"createdAt":"2026-12-15T01:00:00.000Z","updatedAt":"2026-12-15T02:00:00.000Z","archivedAt":null},""" +
        """{"id":"p-backup","title":"Backup Repo","workspaceRoot":"/work/backup","repositoryIdentity":null,"createdAt":"2026-12-15T01:00:00.000Z","updatedAt":"2026-12-15T01:30:00.000Z","archivedAt":null}""" +
        """],"threads":[],"archivedThreads":[]}}"""
    val initial =
      (dev.deepu.fast.core.reduce.ShellReducer.reduce(null, dev.deepu.fast.core.wire.ShellStreamCodec().decode(snapshotJson)) as dev.deepu.fast.core.reduce.ShellReduction.Applied).state
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = initial)
    val handle = rig.launcher.open()
    rig.pass()
    val ids = handle.model.value.projects.map { it.pick }
    assertFalse(ProjectPick.Existing(ProjectId("p-archived")) in ids, "archived project must not be offered")
    assertEquals(ProjectPick.Existing(ProjectId("p-live")), handle.model.value.project)

    handle.edit("Keep my work")
    rig.pass()
    assertEquals(ProjectPick.Existing(ProjectId("p-live")), handle.model.value.project)

    val archivedUpdateJson =
      """{"kind":"project.updated","sequence":11,"project":{"id":"p-live","title":"Live Repo","workspaceRoot":"/work/live","repositoryIdentity":null,"createdAt":"2026-12-15T01:00:00.000Z","updatedAt":"2026-12-15T09:30:00.000Z","archivedAt":"2026-12-15T09:30:00.000Z"}}"""
    val afterArchive =
      (dev.deepu.fast.core.reduce.ShellReducer.reduce(initial, dev.deepu.fast.core.wire.ShellStreamCodec().decode(archivedUpdateJson)) as dev.deepu.fast.core.reduce.ShellReduction.Applied).state
    rig.shells!!.value = ShellView(2, afterArchive, ViewSource.Live, Freshness.Current)
    rig.pass()
    assertFalse(ProjectPick.Existing(ProjectId("p-live")) in handle.model.value.projects.map { it.pick })
    assertEquals(null, handle.model.value.project)
    assertTrue(StartBlocker.NoProject in handle.model.value.blockers)
    assertEquals("Keep my work", handle.model.value.text)
    handle.start()
    rig.pass()
    assertEquals(emptyList(), rig.ports.getValue(a).launches())

    handle.pickProject(ProjectPick.Existing(ProjectId("p-backup")))
    rig.pass()
    assertEquals(emptySet(), handle.model.value.blockers)
    handle.start()
    rig.pass()
    assertIs<LaunchPhase.Started>(handle.model.value.phase)
    assertEquals(ProjectId("p-backup"), rig.ports.getValue(a).launches().single().projectId)
    assertEquals("Keep my work", rig.ports.getValue(a).launches().single().initialMessage?.text)
  }

  private companion object {
    val IMAGE = LocalImage("local-1", "a.png", "image/png", 10, 4, 4, "own/a.png", "own/a.png.thumb")
  }

  private fun factsOf(id: EnvironmentId, config: String): HostFacts = HostConfig.read(JsonReader(config)).facts(id, null, live = true)

  /** The golden host config with [settings] merged into its settings and [top] into the config itself. */
  private fun configWith(settings: String = "{}", top: String = "{}"): String {
    val base = Golden.json("plain/HostConfig")
    val merged = JsonObject(base.getValue("settings").jsonObject + WireJson.parseToJsonElement(settings).jsonObject)
    return JsonObject(base + WireJson.parseToJsonElement(top).jsonObject + ("settings" to merged)).toString()
  }

  private val repo = ProjectId("p-repo")

  private val repoShell =
    ShellState(RecordMap.empty<Project>().put(repo.value, Project(repo, "App", "/work/app", RawJson("{}"), Timestamp(1), Timestamp(1))), RecordMap.empty(), null, emptyMap(), Seq.None)

  private fun repoAt(root: String) = repoShell.copy(projects = repoShell.projects.put(repo.value, repoShell.projects[repo.value]!!.copy(workspaceRoot = root)))

  private fun fileConfig() = configWith(settings = """{"defaultThreadEnvMode":null}""")

  private fun startAsShown(handle: NewThreadHandle, seen: NewThreadModel, text: String) = handle.start(seen, text)

  private fun NewThreadHandle.start() = start(model.value, model.value.text)

  private fun refusal(): Nothing =
    throw RpcFailed("orchestration.launchThread", ExitResult.Failure(listOf(FailureCause.Fail("OrchestrationV2ThreadLaunchError", null, """{"_tag":"OrchestrationV2ThreadLaunchError","message":"No."}"""))))

  @Test
  fun theLaunchedThreadIsPaintedBeforeTheDraftSaysStartedSoTheScreenCanOpenItAtOnce() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    rig.ports.getValue(a).launched = { payload ->
      val id = LaunchThread.read(JsonReader(payload)).threadId!!.value
      Golden.text("plain/Launched").replace("\"t-new\"", "\"$id\"").replace("\"id\":\"t1\"", "\"id\":\"$id\"")
    }
    val handle = rig.launcher.open()
    handle.edit("Open it at once")
    handle.start()
    rig.pass()
    assertIs<LaunchPhase.Started>(handle.model.value.phase)
    assertEquals(listOf<LaunchPhase>(LaunchPhase.Starting), rig.paintedWhile)
  }

  @Test
  fun aFirstPaintThatThrowsIsReportedAndTheThreadStillOpens() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    val fault = IllegalStateException("no paint")
    rig.paintFault = fault
    rig.ports.getValue(a).launched = { payload ->
      val id = LaunchThread.read(JsonReader(payload)).threadId!!.value
      Golden.text("plain/Launched").replace("\"t-new\"", "\"$id\"").replace("\"id\":\"t1\"", "\"id\":\"$id\"")
    }
    val handle = rig.launcher.open()
    handle.edit("Open it anyway")
    handle.start()
    rig.pass()
    assertIs<LaunchPhase.Started>(handle.model.value.phase)
    assertEquals(listOf<Throwable>(fault), rig.errors)
  }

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
  fun aNewThreadCarriesItsImagesAsTheHostNamedThemAndTheFirstMessageKeepsThem() = runTest {
    val rig = Rig(this, mapOf(b to LinkStatus.Online))
    rig.pictures.tray.value = HeldImages(listOf(IMAGE), 0)
    val handle = rig.launcher.open()
    handle.edit("What is wrong here?")
    rig.pass()
    handle.start()
    rig.pass()
    assertIs<LaunchPhase.Started>(handle.model.value.phase)
    val sent = rig.ports.getValue(b).launches().single().initialMessage!!
    assertEquals(listOf("pending-1"), CommandWire.attachmentList(sent.attachments).map { it.id })
    assertEquals(listOf(Triple(b, sent.messageId!!.value, listOf("pending-1"))), rig.disk.claims)
    assertEquals(1, rig.pictures.claimed)
  }

  @Test
  fun imagesALaunchCouldNotMarkSentAreMarkedByTheNextLaunchsLockInsteadOfLost() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell)
    val host = rig.ports.getValue(a)
    val normal = host.launched
    host.launched = { payload -> normal(payload).also { rig.disk.failing = true } }
    rig.pictures.tray.value = HeldImages(listOf(IMAGE), 0)
    val handle = rig.launcher.open()
    rig.pass()
    handle.pickProject(ProjectPick.Existing(repo))
    handle.edit("What is wrong here?")
    rig.pass()
    handle.start()
    rig.pass()
    assertIs<LaunchPhase.Started>(handle.model.value.phase)
    val first = host.launches().single().initialMessage!!.messageId!!.value
    assertEquals(emptyList(), rig.disk.claims)

    host.launched = normal
    rig.disk.failing = false
    rig.pictures.tray.value = HeldImages(listOf(IMAGE), 0)
    handle.close()
    val next = rig.launcher.open()
    rig.pass()
    next.start()
    rig.pass()
    assertEquals(2, host.launches().size)
    assertEquals(first, rig.disk.claims.first().second)
  }

  @Test
  fun anImageTheHostWillNotTakeStopsTheLaunchBeforeAnythingIsSent() = runTest {
    val rig = Rig(this, mapOf(b to LinkStatus.Online))
    rig.pictures.outcome = UploadOutcome.Refused("UploadStatus413")
    rig.pictures.tray.value = HeldImages(listOf(IMAGE), 0)
    val handle = rig.launcher.open()
    handle.edit("Too big")
    rig.pass()
    handle.start()
    rig.pass()
    assertEquals(LaunchPhase.Failed(LaunchFailure.ImageRefused, "UploadStatus413"), handle.model.value.phase)
    assertEquals(emptyList(), rig.ports.getValue(b).launches())
    assertFalse(handle.model.value.locked)
    rig.pictures.outcome = UploadOutcome.Later
    handle.start()
    rig.pass()
    assertEquals(LaunchPhase.Failed(LaunchFailure.ImagesNotUploaded, null), handle.model.value.phase)
    assertEquals(emptyList(), rig.ports.getValue(b).launches())
  }

  @Test
  fun aNewThreadCanBeOnlyImagesAndIsTitledAsUpstreamTitlesIt() = runTest {
    val rig = Rig(this, mapOf(b to LinkStatus.Online))
    val handle = rig.launcher.open()
    assertEquals(setOf(StartBlocker.EmptyMessage), handle.model.value.blockers)
    rig.pictures.tray.value = HeldImages(listOf(IMAGE), 0)
    rig.pass()
    assertEquals(emptySet(), handle.model.value.blockers)
    handle.start(handle.model.value, "")
    rig.pass()
    assertIs<LaunchPhase.Started>(handle.model.value.phase)
    val launch = rig.ports.getValue(b).launches().single()
    assertEquals("Attached image", launch.title)
    assertEquals("", launch.initialMessage!!.text)
    assertEquals(listOf("pending-1"), CommandWire.attachmentList(launch.initialMessage!!.attachments).map { it.id })
  }

  @Test
  fun imagesOnAHostThatTakesNoUploadsBlockStartAndNothingIsUploaded() = runTest {
    val rig = Rig(this, mapOf(b to LinkStatus.Online))
    rig.facts { it.copy(abilities = it.abilities.copy(attachments = false)) }
    rig.pictures.tray.value = HeldImages(listOf(IMAGE), 0)
    val handle = rig.launcher.open()
    handle.edit("Look at this")
    rig.pass()
    assertEquals(setOf(StartBlocker.ImagesUnsupported), handle.model.value.blockers)
    handle.start()
    rig.pass()
    assertEquals(LaunchPhase.Editing, handle.model.value.phase)
    assertEquals(emptyList(), rig.pictures.uploads)
    assertEquals(emptyList(), rig.ports.getValue(b).launches())
  }

  @Test
  fun takingBackALockedLaunchNeverReusesItsUploads() = runTest {
    val rig = Rig(this, mapOf(b to LinkStatus.Online))
    rig.ports.getValue(b).launched = { refusal() }
    val handle = rig.launcher.open()
    handle.edit("Maybe made")
    rig.pass()
    handle.start()
    rig.pass()
    assertTrue(handle.model.value.locked)
    handle.editAgain()
    assertEquals(1, rig.pictures.reopened)
    handle.discard()
    rig.pass()
    assertEquals(1, rig.pictures.cleared)
  }

  @Test
    fun aDraftMovedToAnotherHostKeepsTheProjectItShowsWhenNewActivityReordersProjects() = runTest {
    val site = ProjectId("p-site")
    val shell = repoShell.copy(projects = repoShell.projects.put(site.value, Project(site, "Site", "/work/site", null, Timestamp(0), Timestamp(0))))
    val rig = Rig(this, mapOf(a to LinkStatus.Online, b to LinkStatus.Online), shell = shell)
    val handle = rig.launcher.open()
    handle.edit("Ship the release")
    rig.pass()
    handle.pickHost(b)
    rig.pass()
    assertEquals(ProjectPick.Existing(repo), handle.model.value.project)
    val views = assertNotNull(rig.shells)
    views.value = ShellView(2, shell.copy(projects = shell.projects.put(site.value, shell.projects[site.value]!!.copy(updatedAt = Timestamp(5)))), ViewSource.Live, Freshness.Current)
    rig.pass()
    assertEquals(ProjectPick.Existing(site), handle.model.value.projects.first().pick)
    assertEquals(ProjectPick.Existing(repo), handle.model.value.project)
  }

  @Test
  fun startLaunchesWhereTheScreenDrewItAndNothingWhenThePicksMovedAfterTheDraw() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Offline, b to LinkStatus.Online))
    val handle = rig.launcher.open()
    handle.receive("Shared from another app")
    val seen = handle.model.value
    assertEquals(b, seen.host)
    rig.link(a, LinkStatus.Online)
    startAsShown(handle, seen, "Shared from another app")
    rig.pass()
    assertIs<LaunchPhase.Started>(handle.model.value.phase)
    assertEquals(1, rig.ports.getValue(b).launches().size)
    assertTrue(rig.ports.getValue(a).calls.isEmpty())
    val next = rig.launcher.open()
    next.edit("Second thread")
    rig.pass()
    val drawn = next.model.value
    assertEquals(b, drawn.host)
    rig.launcher.open().pickHost(a)
    startAsShown(next, drawn, "Second thread")
    rig.pass()
    assertEquals(LaunchPhase.Failed(LaunchFailure.Changed, null), next.model.value.phase)
    assertEquals(a, next.model.value.host)
    assertTrue(rig.ports.getValue(a).calls.isEmpty())
    assertEquals(1, rig.ports.getValue(b).launches().size)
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
    assertEquals(null, handle.model.value.host, "work written for a forgotten host goes to no other until the user picks one")
    handle.start()
    rig.pass()
    assertTrue(rig.ports.getValue(b).calls.isEmpty())
    handle.pickHost(b)
    rig.pass()
    assertEquals(b, handle.model.value.host)
    assertTrue(handle.model.value.blockers.isEmpty())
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
    val leaving = assertNotNull(rig.launcher.leaving(a))
    assertTrue(handle.model.value.locked, "nothing changes until the host is forgotten on disk")
    val stored = leaving.stored
    rig.disk.save(stored)
    rig.launcher.hostGone(a, leaving = leaving)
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

  @Test
  fun textWrittenBeforeTheHostsDefaultsLoadLaunchesWithThoseDefaults() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell)
    val port = rig.ports.getValue(a)
    val loaded = rig.facts.value.mapValues { (_, facts) -> facts.copy(defaults = facts.defaults.copy(runtimeMode = RuntimeMode.ApprovalRequired, worktree = true)) }
    rig.facts.value = emptyMap()
    val handle = rig.launcher.open()
    rig.pass()
    handle.receive("Shared from the browser")
    handle.edit(handle.model.value.text)
    rig.pass()
    handle.start()
    rig.pass()
    assertTrue(port.launches().isEmpty())
    rig.facts.value = loaded
    rig.pass()
    assertEquals(RuntimeMode.ApprovalRequired, handle.model.value.runtime)
    assertEquals(WorkspaceMode.NewWorktree, handle.model.value.workspace)
    handle.start()
    rig.pass()
    val launch = port.launches().single()
    assertEquals(WorkspaceKind.Worktree, launch.workspaceStrategy.type)
    assertEquals(WireRuntimeMode.ApprovalRequired, launch.runtimeMode)
  }

  @Test
  fun aPinnedWorktreeTheHostStoppedOfferingBlocksStartUntilTheUserPicksAWorkspace() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell)
    val port = rig.ports.getValue(a)
    val first = rig.launcher.open()
    rig.pass()
    first.pickProject(ProjectPick.Existing(repo))
    first.pickWorkspace(WorkspaceMode.NewWorktree)
    first.edit("Refactor in a worktree")
    first.close()
    rig.pass(1_000)
    rig.facts { it.copy(abilities = it.abilities.copy(worktreeWithoutBaseRef = false)) }
    val handle = rig.launcher.open()
    rig.pass()
    val seen = handle.model.value
    startAsShown(handle, seen, "Refactor in a worktree")
    rig.pass()
    assertTrue(port.launches().isEmpty())
    assertEquals(WorkspaceMode.NewWorktree, handle.model.value.workspace)
    assertTrue(StartBlocker.WorkspaceUnsupported in handle.model.value.blockers)
    handle.pickWorkspace(WorkspaceMode.Local)
    rig.pass()
    startAsShown(handle, handle.model.value, "Refactor in a worktree")
    rig.pass()
    assertEquals(listOf(WorkspaceKind.Root), port.launches().map { it.workspaceStrategy.type })
  }

  @Test
  fun aWorktreeThatLosesSupportBetweenRenderAndTapSendsNothing() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell)
    val handle = rig.launcher.open()
    rig.pass()
    handle.pickProject(ProjectPick.Existing(repo))
    handle.pickWorkspace(WorkspaceMode.NewWorktree)
    handle.edit("Refactor in a worktree")
    rig.pass()
    val seen = handle.model.value
    assertEquals(WorkspaceMode.NewWorktree, seen.workspace)
    assertTrue(seen.canStart)
    rig.facts { it.copy(abilities = it.abilities.copy(worktreeWithoutBaseRef = false)) }
    startAsShown(handle, seen, "Refactor in a worktree")
    rig.pass()
    assertTrue(rig.ports.getValue(a).launches().isEmpty())
    assertTrue(StartBlocker.WorkspaceUnsupported in handle.model.value.blockers)
  }

  @Test
  fun aPinnedAccessTheModelStoppedOfferingIsNeverWidened() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    val port = rig.ports.getValue(a)
    val handle = rig.launcher.open()
    handle.pickRuntime(RuntimeMode.ApprovalRequired)
    handle.edit("Ask before editing")
    rig.pass()
    rig.facts { facts -> facts.copy(providers = facts.providers.map { it.copy(runtimeModes = listOf(RuntimeMode.FullAccess)) }) }
    rig.pass()
    startAsShown(handle, handle.model.value, "Ask before editing")
    rig.pass()
    assertTrue(port.launches().isEmpty())
    assertEquals(RuntimeMode.ApprovalRequired, handle.model.value.runtime)
    assertTrue(StartBlocker.RuntimeUnsupported in handle.model.value.blockers)
    handle.pickRuntime(RuntimeMode.FullAccess)
    rig.pass()
    startAsShown(handle, handle.model.value, "Ask before editing")
    rig.pass()
    assertEquals(listOf(WireRuntimeMode.FullAccess), port.launches().map { it.runtimeMode })
  }

  @Test
  fun aPinnedPlanFirstTheModelStoppedOfferingIsNeverDropped() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    val port = rig.ports.getValue(a)
    val handle = rig.launcher.open()
    handle.pickPlan(true)
    handle.edit("Plan the migration")
    rig.pass()
    rig.facts { facts -> facts.copy(providers = facts.providers.map { it.copy(offersPlanMode = false) }) }
    rig.pass()
    startAsShown(handle, handle.model.value, "Plan the migration")
    rig.pass()
    assertTrue(port.launches().isEmpty())
    assertTrue(handle.model.value.plan)
    assertTrue(StartBlocker.PlanUnsupported in handle.model.value.blockers)
    handle.pickPlan(false)
    rig.pass()
    startAsShown(handle, handle.model.value, "Plan the migration")
    rig.pass()
    assertEquals(listOf(WireInteractionMode.Default), port.launches().map { it.interactionMode })
  }

  @Test
  fun aFullAccessThreadInTheProjectDoesNotMakeANewThreadFullAccess() = runTest {
    val full = summary(ThreadId("t-full"), repo, "codex", "gpt-5.4", Timestamp(9), Timestamp.None, runtime = RuntimeMode.FullAccess)
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell.copy(threads = RecordMap.empty<ThreadSummary>().put(full.id.value, full)))
    val port = rig.ports.getValue(a)
    val handle = rig.launcher.open()
    rig.pass()
    assertEquals(ProjectPick.Existing(repo), handle.model.value.project)
    assertEquals(RuntimeMode.AutoAcceptEdits, handle.model.value.runtime)
    handle.pickRuntime(RuntimeMode.FullAccess)
    handle.edit("Clean up the build")
    rig.pass()
    handle.start()
    rig.pass()
    assertEquals(listOf(WireRuntimeMode.FullAccess), port.launches().map { it.runtimeMode })
    assertEquals(RuntimeMode.AutoAcceptEdits, handle.model.value.runtime)
  }

  @Test
  fun theProjectsOwnDefaultsWinOverTheHosts() = runTest {
    val own = """{"defaultModelSelection":{"instanceId":"claude","model":"opus"},"defaultRuntimeMode":"approval-required","defaultThreadEnvMode":"local","providerInstances":{"claude":{"enabled":true}}}"""
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell, config = configWith(settings = """{"projectSettingsOverrides":{"p-repo":$own}}"""))
    val handle = rig.launcher.open()
    rig.pass()
    val model = handle.model.value
    assertEquals(ProjectPick.Existing(repo), model.project)
    assertEquals(ModelPick("claude", "opus"), model.model)
    assertEquals(RuntimeMode.ApprovalRequired, model.runtime)
    assertEquals(WorkspaceMode.Local, model.workspace)
  }

  @Test
  fun anAccessThePolicyDeniesFallsBackToTheDefault() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), config = configWith(top = """{"managedPolicy":{"organization":"Example Corp","lockedSettings":[],"limits":{"maxRuntimeMode":"auto"}}}"""))
    val port = rig.ports.getValue(a)
    val handle = rig.launcher.open()
    handle.pickRuntime(RuntimeMode.FullAccess)
    handle.edit("Stay inside the policy")
    rig.pass()
    assertEquals(RuntimeMode.AutoAcceptEdits, handle.model.value.runtime)
    assertEquals(listOf(RuntimeMode.ApprovalRequired, RuntimeMode.AutoAcceptEdits), handle.model.value.runtimes)
    handle.start()
    rig.pass()
    assertEquals(listOf(WireRuntimeMode.AutoAcceptEdits), port.launches().map { it.runtimeMode })
  }

  @Test
  fun theModelLastPickedOnThisDeviceIsTheDefaultWhereNeitherProjectNorHostNamesOneButNeverALegacyModel() = runTest {
    val config = configWith(settings = """{"defaultModelSelection":null,"projectSettingsOverrides":{"p-repo":{"providerInstances":{"claude":{"enabled":true}}}}}""")
    val rig = Rig(this, mapOf(a to LinkStatus.Online, b to LinkStatus.Online), shell = repoShell, config = config)
    val handle = rig.launcher.open()
    rig.pass()
    handle.pickModel(ModelPick("claude", "opus"))
    rig.pass()
    handle.pickHost(b)
    rig.pass()
    assertEquals(ProjectPick.Existing(repo), handle.model.value.project)
    assertEquals(ModelPick("claude", "opus"), handle.model.value.model)
    handle.pickModel(ModelPick("codex", "gpt-5.3"))
    rig.pass()
    handle.pickHost(a)
    rig.pass()
    assertEquals(ModelPick("codex", "gpt-5.4"), handle.model.value.model)
  }

  @Test
  fun aProjectTheHostJustMadeInItsProjectsFolderStartsLocalUntilItHasAThread() = runTest {
    val made = ProjectId("p-made")
    val shell = ShellState(RecordMap.empty<Project>().put(made.value, Project(made, "Made", "/Users/dev/Projects/made", RawJson("{}"), Timestamp(1), Timestamp(1))), RecordMap.empty(), null, emptyMap(), Seq.None)
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = shell)
    val handle = rig.launcher.open()
    rig.pass()
    assertEquals(ProjectPick.Existing(made), handle.model.value.project)
    assertEquals(WorkspaceMode.Local, handle.model.value.workspace)
    val first = summary(ThreadId("t-first"), made, "codex", "gpt-5.4", Timestamp(2), Timestamp.None)
    assertNotNull(rig.shells).value = ShellView(2, shell.copy(threads = RecordMap.empty<ThreadSummary>().put(first.id.value, first)), ViewSource.Live, Freshness.Current)
    rig.pass()
    assertEquals(WorkspaceMode.NewWorktree, handle.model.value.workspace)
  }

  @Test
  fun theProjectsT3JsonSetsTheWorkspaceWhenNeitherTheProjectNorTheHostDoes() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell, config = configWith(settings = """{"defaultThreadEnvMode":null}"""))
    val port = rig.ports.getValue(a)
    port.file = { Golden.text("plain/ProjectFile") }
    val handle = rig.launcher.open()
    rig.pass()
    assertEquals(WorkspaceMode.NewWorktree, handle.model.value.workspace)
    assertEquals(listOf("/work/app"), port.roots())
    handle.edit("Try it in a worktree")
    rig.pass()
    handle.start()
    rig.pass()
    assertEquals(listOf(WorkspaceKind.Worktree), port.launches().map { it.workspaceStrategy.type })
  }

  @Test
  fun startWaitsForTheProjectsT3JsonAndThenSendsTheWorkspaceItAsksFor() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell, config = fileConfig())
    val port = rig.ports.getValue(a)
    val reply = CompletableDeferred<String>()
    port.file = { reply.await() }
    val handle = rig.launcher.open()
    handle.edit("Fix the flaky test")
    runCurrent()
    assertEquals(WorkspaceDefault.Reading, handle.model.value.workspaceDefault)
    assertTrue(StartBlocker.WorkspaceDefaultReading in handle.model.value.blockers)
    handle.start()
    runCurrent()
    assertEquals(emptyList(), port.launches())
    reply.complete(Golden.text("plain/ProjectFile"))
    runCurrent()
    assertEquals(WorkspaceDefault.Settled, handle.model.value.workspaceDefault)
    assertEquals(WorkspaceMode.NewWorktree, handle.model.value.workspace)
    handle.start()
    runCurrent()
    assertEquals(listOf(WorkspaceKind.Worktree), port.launches().map { it.workspaceStrategy.type })
  }

  @Test
  fun aTapWaitingForImagesSaysWhyWhenTheWorkspaceIsNoLongerSettledOnceTheyAreRead() = runTest {
    val pictures = Pictures().also { it.tray.value = HeldImages.LOADING }
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell, config = configWith(settings = """{"defaultThreadEnvMode":"worktree"}"""), pictures = pictures)
    val port = rig.ports.getValue(a)
    val reply = CompletableDeferred<String>()
    port.file = { reply.await() }
    val handle = rig.launcher.open()
    handle.edit("Fix the flaky test")
    runCurrent()
    handle.start()
    rig.facts { factsOf(it.environment, fileConfig()) }
    runCurrent()
    assertEquals(WorkspaceDefault.Reading, handle.model.value.workspaceDefault)
    pictures.tray.value = HeldImages.NONE
    runCurrent()
    reply.complete(Golden.text("plain/ProjectFile"))
    runCurrent()
    assertEquals(LaunchPhase.Failed(LaunchFailure.Changed, null), handle.model.value.phase)
    assertEquals(emptyList(), port.launches())
    handle.start()
    runCurrent()
    assertEquals(listOf(WorkspaceKind.Worktree), port.launches().map { it.workspaceStrategy.type })
  }

  @Test
  fun aTapWaitingForImagesSendsNothingOnceAnImageItShowedIsRemoved() = runTest {
    val pictures = Pictures().also { it.tray.value = HeldImages(listOf(IMAGE), 0); it.kept.value = HeldImages.LOADING }
    val rig = Rig(this, mapOf(b to LinkStatus.Online), pictures = pictures)
    val port = rig.ports.getValue(b)
    val handle = rig.launcher.open()
    handle.edit("What is wrong here?")
    runCurrent()
    assertEquals(listOf(IMAGE), handle.model.value.images)
    handle.start()
    runCurrent()
    assertEquals(emptyList(), port.launches())
    pictures.tray.value = HeldImages.NONE
    pictures.kept.value = HeldImages.NONE
    rig.pass()
    assertEquals(emptyList(), port.launches())
    assertEquals(LaunchPhase.Failed(LaunchFailure.Changed, null), handle.model.value.phase)
    handle.start()
    rig.pass()
    assertEquals(listOf("What is wrong here?"), port.launches().map { it.initialMessage?.text })
  }

  @Test
  fun aWorkspaceTheUserPicksStartsAtOnceWhileTheT3JsonIsStillReading() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell, config = fileConfig())
    val port = rig.ports.getValue(a)
    port.file = { CompletableDeferred<String>().await() }
    val handle = rig.launcher.open()
    handle.pickWorkspace(WorkspaceMode.Local)
    handle.edit("Stay in the checkout")
    runCurrent()
    assertEquals(emptySet(), handle.model.value.blockers)
    handle.start()
    runCurrent()
    assertEquals(listOf(WorkspaceKind.Root), port.launches().map { it.workspaceStrategy.type })
  }

  @Test
  fun aT3JsonThatCannotBeReadAsksForAWorkspaceInsteadOfLookingLocal() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell, config = fileConfig())
    val port = rig.ports.getValue(a)
    port.file = { throw RpcFailed("projects.readFile", ExitResult.Failure(listOf(FailureCause.Fail("ProjectReadFileError", null, """{"_tag":"ProjectReadFileError","message":"EACCES"}""")))) }
    val handle = rig.launcher.open()
    handle.edit("Fix it")
    runCurrent()
    assertEquals(WorkspaceDefault.Unreadable, handle.model.value.workspaceDefault)
    assertTrue(StartBlocker.WorkspaceDefaultUnreadable in handle.model.value.blockers)
    handle.start()
    runCurrent()
    assertEquals(emptyList(), port.launches())
    handle.pickWorkspace(WorkspaceMode.NewWorktree)
    runCurrent()
    handle.start()
    runCurrent()
    assertEquals(listOf(WorkspaceKind.Worktree), port.launches().map { it.workspaceStrategy.type })
  }

  private fun projectFile(contents: String, truncated: Boolean = false): String =
    JsonObject(Golden.json("plain/ProjectFile") + mapOf("contents" to JsonPrimitive(contents), "truncated" to JsonPrimitive(truncated))).toString()

  private val askForWorktree = """{"defaultThreadEnvMode": "worktree"}"""

  private val damagedFiles =
    listOf(
      "{",
      """{"defaultThreadEnvMode": """,
      """{} {"defaultThreadEnvMode": "worktree"}""",
      """{"scripts": [invalid]}""",
      """{"enabled": tru}""",
      """{"retries": 01}""",
      "{\"name\": \"two\nlines\"}",
      "[".repeat(100_000),
    )

  @Test
  fun onlyAWholeReadableT3JsonAnswersForTheProject() = runTest {
    suspend fun TestScope.shown(file: String): WorkspaceDefault {
      val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell, config = fileConfig())
      rig.ports.getValue(a).file = { file }
      return rig.launcher.open().also { runCurrent() }.model.value.workspaceDefault
    }
    assertEquals(WorkspaceDefault.Settled, shown(projectFile("""{"name": "App"}""")), "a file without the setting")
    assertEquals(WorkspaceDefault.Unreadable, shown(projectFile(askForWorktree, truncated = true)), "cut short")
    val hosted = """{ // ours
      "scripts": [{"id": "a", "run": "echo \"//\"", "retries": -1.5e2,}, [], {}], /* on */ "enabled": true, "icon": null,
    }"""
    assertEquals(WorkspaceDefault.Settled, shown(projectFile(hosted)), "comments, trailing commas and settings this app does not know")
    for (damaged in damagedFiles) assertEquals(WorkspaceDefault.Unreadable, shown(projectFile(damaged)), damaged.take(40))
  }

  @Test
  fun anIncompleteT3JsonReadKeepsTheEarlierAnswer() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell, config = fileConfig())
    val port = rig.ports.getValue(a)
    port.file = { projectFile(askForWorktree) }
    rig.launcher.open().also { runCurrent() }.close()
    for (incomplete in damagedFiles.map { projectFile(it) } + projectFile(askForWorktree, truncated = true)) {
      port.file = { incomplete }
      val handle = rig.launcher.open()
      runCurrent()
      assertEquals(WorkspaceMode.NewWorktree to WorkspaceDefault.Settled, handle.model.value.let { it.workspace to it.workspaceDefault }, incomplete.take(120))
      handle.close()
    }
    assertEquals(2 + damagedFiles.size, port.roots().size)
  }

  @Test
  fun noWorkspaceLooksPickedUntilTheDefaultSettlesOrTheUserPicks() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell, config = fileConfig())
    val reply = CompletableDeferred<String>()
    rig.ports.getValue(a).file = { reply.await() }
    val handle = rig.launcher.open()
    runCurrent()
    assertNull(handle.model.value.settledWorkspace, "still reading")
    reply.complete(projectFile("{"))
    runCurrent()
    assertNull(handle.model.value.settledWorkspace, "could not be read")
    handle.pickWorkspace(WorkspaceMode.Local)
    runCurrent()
    assertEquals(WorkspaceMode.Local, handle.model.value.settledWorkspace)
  }

  @Test
  fun pickingTheProjectAgainReadsItsT3JsonAgainAfterAFailedRead() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell, config = fileConfig())
    val port = rig.ports.getValue(a)
    port.file = { throw ReplyTimeout("projects.readFile") }
    val handle = rig.launcher.open()
    handle.edit("Keep this draft")
    runCurrent()
    assertEquals(WorkspaceDefault.Unreadable, handle.model.value.workspaceDefault)
    port.file = { projectFile(askForWorktree) }
    handle.pickProject(ProjectPick.Existing(repo))
    runCurrent()
    assertEquals(WorkspaceMode.NewWorktree to WorkspaceDefault.Settled, handle.model.value.let { it.workspace to it.workspaceDefault })
    assertEquals("Keep this draft", handle.model.value.text)
    handle.pickProject(ProjectPick.Existing(repo))
    runCurrent()
    assertEquals(2, port.roots().size, "a good answer is not read again")
  }

  @Test
  fun switchingHostsNeverSendsThePreviousCheckoutPathToTheNewHost() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online, b to LinkStatus.Online), shell = repoAt("/private/a"), config = fileConfig())
    val delayed = MutableStateFlow(ShellView(0, null, ViewSource.Live, Freshness.Current))
    rig.views[b] = delayed
    val handle = rig.launcher.open()
    runCurrent()
    handle.pickHost(b)
    runCurrent()
    assertEquals(emptyList(), rig.ports.getValue(b).roots())
    delayed.value = ShellView(1, repoAt("/other/b"), ViewSource.Live, Freshness.Current)
    runCurrent()
    assertEquals(listOf("/private/a"), rig.ports.getValue(a).roots())
    assertEquals(listOf("/other/b"), rig.ports.getValue(b).roots())
  }

  @Test
  fun aFileDefaultRetriesOncePerLiveSessionEvenWhenTheHostConfigDoesNotChange() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Offline), shell = repoShell, config = fileConfig())
    val sessions = rig.sessions.getValue(a)
    sessions.value = null
    val handle = rig.launcher.open()
    rig.pass(11_000)
    val first = rig.ports.getValue(a)
    first.file = { throw ReplyTimeout("projects.readFile") }
    sessions.value = first
    rig.link(a, LinkStatus.Online)
    runCurrent()
    handle.edit("Use the project default")
    runCurrent()
    assertEquals(listOf("/work/app"), first.roots())
    val stale = Host(a)
    val missing = stale.file
    val late = CompletableDeferred<String>()
    stale.file = { late.await() }
    sessions.value = stale
    runCurrent()
    assertEquals(listOf("/work/app"), stale.roots())
    val next = Host(a)
    next.file = { Golden.text("plain/ProjectFile") }
    sessions.value = next
    runCurrent()
    late.complete(missing())
    runCurrent()
    handle.start()
    runCurrent()
    assertEquals(listOf("/work/app"), next.roots())
    assertEquals(WorkspaceKind.Worktree, next.launches().single().workspaceStrategy.type)
  }

  @Test
  fun reopeningTheDraftIgnoresAnOlderFileReply() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell, config = fileConfig())
    val port = rig.ports.getValue(a)
    val missing = port.file
    val late = CompletableDeferred<String>()
    port.file = { late.await() }
    val first = rig.launcher.open()
    runCurrent()
    first.close()
    port.file = { Golden.text("plain/ProjectFile") }
    val current = rig.launcher.open()
    runCurrent()
    late.complete(missing())
    runCurrent()
    assertEquals(WorkspaceMode.NewWorktree, current.model.value.workspace)
  }

  @Test
  fun workLeftByAForgottenHostWaitsForAPickAndCarriesNoneOfItsChoicesAcrossARestart() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online, b to LinkStatus.Online))
    val handle = rig.launcher.open()
    handle.pickHost(a)
    handle.pickRuntime(RuntimeMode.ApprovalRequired)
    handle.pickPlan(true)
    handle.edit("For host A only")
    val leaving = assertNotNull(rig.launcher.leaving(a))
    rig.launcher.hostGone(a, leaving = leaving)
    rig.hosts.value = rig.hosts.value.filter { it.id != a }
    rig.pass(1_000)
    assertEquals(null, handle.model.value.host)

    val stored = assertNotNull(rig.disk.stored)
    assertEquals(listOf(null, null, null, null), listOf(stored.runtime, stored.plan, stored.lastModel, stored.environment))
    val later = Rig(this, mapOf(b to LinkStatus.Online), stored = stored)
    val again = later.launcher.open()
    later.pass()
    assertEquals("For host A only", again.model.value.text)
    assertEquals(null, again.model.value.host)
    assertTrue(StartBlocker.NoHost in again.model.value.blockers)
  }

  @Test
  fun anEmptyDraftFollowsTheHostThatIsLeft() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online, b to LinkStatus.Online))
    val handle = rig.launcher.open()
    handle.pickHost(a)
    rig.pass()
    val seen = rig.hosts.value
    rig.launcher.stay(a)
    rig.hosts.value = seen.map { if (it.id == a) it.copy(link = LinkStatus.Offline) else it }
    rig.launcher.hostGone(a, seen = seen)
    rig.hosts.value = seen.filter { it.id != a }
    rig.pass()
    assertEquals(b, handle.model.value.host)
  }

  @Test
  fun forgettingAHostDropsItsCachedWorkspaceEvenForAnUnpinnedDraft() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell, config = fileConfig())
    rig.ports.getValue(a).file = { Golden.text("plain/ProjectFile") }
    val first = rig.launcher.open()
    runCurrent()
    assertEquals(WorkspaceMode.NewWorktree, first.model.value.workspace)
    rig.launcher.hostGone(a)
    runCurrent()
    assertEquals(listOf("/work/app"), rig.ports.getValue(a).roots())
    first.close()
    rig.sessions.getValue(a).value = null
    assertEquals(WorkspaceMode.Local, rig.launcher.open().model.value.workspace)
  }

  @Test
  fun aRepositoryBesideScratchStillReadsItsWorkspaceAndScratchRemainsSelectable() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoAt("/work/scratch-tools"), config = fileConfig())
    rig.facts { it.copy(scratchRoot = "/work/scratch") }
    val port = rig.ports.getValue(a)
    port.file = { Golden.text("plain/ProjectFile") }
    val handle = rig.launcher.open()
    runCurrent()
    assertEquals(listOf("/work/scratch-tools"), port.roots())
    assertEquals(WorkspaceMode.NewWorktree, handle.model.value.workspace)
    handle.pickProject(ProjectPick.Scratch)
    assertEquals(ProjectPick.Scratch, handle.model.value.project)
    rig.facts { it.copy(scratchRoot = "C:/Work/Scratch/") }
    rig.shells!!.value = ShellView(2, repoAt("""c:\work\scratch"""), ViewSource.Live, Freshness.Current)
    runCurrent()
    assertEquals(ProjectPick.Existing(repo), handle.model.value.projects.single().pick)
    assertEquals(WorkspaceMode.Local, handle.model.value.workspace)
    assertEquals(listOf("/work/scratch-tools"), port.roots())
  }

  @Test
  fun aSavedModelAliasWinsOverTheStickyModelAndIsSentAsSaved() = runTest {
    val own = """{"defaultModelSelection":{"instanceId":"ag","model":"antigravity-default"}}"""
    val models = """[{"slug":"gemini","name":"Gemini","isCustom":false,"aliases":["antigravity-default","pro"]},{"slug":"pro","name":"Pro","isCustom":false}]"""
    val ag = """{"instanceId":"ag","driver":"antigravity","enabled":true,"installed":true,"status":"ready","models":$models}"""
    val codex = Golden.json("plain/HostConfig").getValue("providers").jsonArray.first()
    val config = configWith(settings = """{"projectSettingsOverrides":{"p-repo":$own}}""", top = """{"providers":[$ag,$codex]}""")
    val rig = Rig(this, mapOf(a to LinkStatus.Online, b to LinkStatus.Online), shell = repoShell, config = config)
    val handle = rig.launcher.open()
    handle.pickModel(ModelPick("codex", "gpt-5.4"))
    handle.pickHost(b)
    val shown = handle.model.value
    val provider = shown.providers.single { it.instanceId == "ag" }
    assertEquals("gemini", provider.modelFor(assertNotNull(shown.model).model)?.slug)
    assertEquals("pro", provider.modelFor("pro")?.slug)
    handle.edit("Use the saved alias")
    runCurrent()
    handle.start()
    runCurrent()
    val sent = rig.ports.getValue(b).launches().single().modelSelection
    assertEquals("ag", sent.instanceId)
    assertEquals("antigravity-default", sent.model)
  }

  @Test
  fun aDeletedProjectProviderFallsBackToTheHostsModelBeforeTheCatalogDefault() = runTest {
    val own = """{"defaultModelSelection":{"instanceId":"deleted","model":"old"},"providerInstances":{"claude":{"enabled":true}}}"""
    val config = configWith(settings = """{"defaultModelSelection":{"instanceId":"claude","model":"opus"},"projectSettingsOverrides":{"p-repo":$own}}""")
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell, config = config)
    assertEquals(ModelPick("claude", "opus"), rig.launcher.open().model.value.model)
  }

  @Test
  fun aModeTheProviderLacksTakesItsNarrowestAndOneAbovePolicyTakesTheBroadestAllowed() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    rig.facts { it.copy(defaults = it.defaults.copy(runtimeMode = RuntimeMode.FullAccess), maxRuntime = RuntimeMode.Auto) }
    val handle = rig.launcher.open()
    assertEquals(RuntimeMode.AutoAcceptEdits, handle.model.value.runtime)
    rig.facts { it.copy(defaults = it.defaults.copy(runtimeMode = RuntimeMode.Auto), maxRuntime = RuntimeMode.AutoAcceptEdits) }
    runCurrent()
    assertEquals(RuntimeMode.ApprovalRequired, handle.model.value.runtime)
    rig.facts { it.copy(defaults = it.defaults.copy(runtimeMode = RuntimeMode.Auto), maxRuntime = null) }
    handle.edit("Fall back as the official app does")
    runCurrent()
    handle.start()
    runCurrent()
    assertEquals(WireRuntimeMode.ApprovalRequired, rig.ports.getValue(a).launches().single().runtimeMode)
  }

  @Test
  fun aLostReplyStaysUnconfirmedWhenTheRetryCannotReachTheHost() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    val port = rig.ports.getValue(a)
    val answer = port.launched
    port.launched = { throw ReplyTimeout("orchestration.launchThread") }
    val handle = rig.launcher.open()
    handle.edit("Ship it once")
    handle.start()
    rig.pass()
    assertEquals(LaunchPhase.Failed(LaunchFailure.Unconfirmed, null), handle.model.value.phase)
    rig.sessions.getValue(a).value = null
    rig.link(a, LinkStatus.Connecting)
    handle.start()
    rig.pass(11_000)
    assertEquals(LaunchPhase.Failed(LaunchFailure.Unconfirmed, null), handle.model.value.phase)
    assertTrue(handle.model.value.locked)
    rig.sessions.getValue(a).value = port
    rig.link(a, LinkStatus.Online)
    port.launched = answer
    handle.start()
    rig.pass()
    assertIs<LaunchPhase.Started>(handle.model.value.phase)
    assertEquals(1, port.launches().map { it.commandId }.toSet().size)
  }
}
