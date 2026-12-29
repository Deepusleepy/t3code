package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import dev.deepu.fast.core.attach.LaunchImages
import dev.deepu.fast.core.attach.LocalImage
import dev.deepu.fast.core.attach.StoredRead
import dev.deepu.fast.core.domain.InteractionMode
import dev.deepu.fast.core.domain.Lineage
import dev.deepu.fast.core.domain.LineageKind
import dev.deepu.fast.core.domain.ModelSelection
import dev.deepu.fast.core.domain.decodeOptions
import dev.deepu.fast.core.domain.encodeOptions
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RunStatus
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
import dev.deepu.fast.core.lane.wire.BranchQuery
import dev.deepu.fast.core.lane.wire.HostConfig
import dev.deepu.fast.core.lane.wire.InteractionMode as WireInteractionMode
import dev.deepu.fast.core.lane.wire.LaunchThread
import dev.deepu.fast.core.lane.wire.RuntimeMode as WireRuntimeMode
import dev.deepu.fast.core.lane.wire.WorkspaceKind
import dev.deepu.fast.core.net.ExitResult
import dev.deepu.fast.core.net.FailureCause
import dev.deepu.fast.core.net.ReplyTimeout
import dev.deepu.fast.core.net.RpcFailed
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.outbox.AttachmentRef
import dev.deepu.fast.core.outbox.CommandPort
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.outbox.UploadOutcome
import dev.deepu.fast.core.persist.LaunchClaim
import dev.deepu.fast.core.persist.StoredLaunchDraft
import dev.deepu.fast.core.persist.StoredLaunchLast
import dev.deepu.fast.core.persist.StoredShare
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
    var branches: suspend (BranchQuery) -> String = { branchList("main" to "current default") }
    var limits: suspend (String) -> String = { """{"limits":[]}""" }
    var launched: suspend (String) -> String = { payload -> """{"threadId":"${LaunchThread.read(JsonReader(payload)).threadId!!.value}","resumed":false}""" }

    override val info = CompletableDeferred<ServerInfo>()
    override val ended: Deferred<SessionLoss> = CompletableDeferred()
    override val commands: CommandPort = CommandPort { error("unused") }
    override val heardAtMs = 0L

    override fun subscribe(tag: String, payload: String, sink: StreamSink): StreamHandle = error("unused")

    override suspend fun <T> call(tag: String, payload: String, read: (JsonReader) -> T): T {
      calls += Calls(tag, payload)
      val reply =
        when (tag) {
          "server.getProviderRuntimeModeLimits" -> limits(payload)
          "projects.ensureScratch" -> scratch()
          "projects.readFile" -> file()
          "vcs.listRefs" -> branches(branchQuery(payload))
          "orchestration.launchThread" -> launched(payload)
          else -> error("unexpected $tag")
        }
      return read(JsonReader(reply))
    }

    override fun probe(): Deferred<Boolean> = CompletableDeferred(true)

    override fun close() = Unit

    fun roots() = calls.filter { it.tag == "projects.readFile" }.map { WireJson.parseToJsonElement(it.payload).jsonObject.string("cwd") }

    fun branchQueries() = calls.filter { it.tag == "vcs.listRefs" }.map { branchQuery(it.payload) }

    fun launches(): List<LaunchThread> = calls.filter { it.tag == "orchestration.launchThread" }.map { LaunchThread.read(JsonReader(it.payload)) }
  }

  private class Disk(held: List<StoredLaunchDraft>) : LaunchStore {
    val drafts = held.associateByTo(LinkedHashMap()) { it.id }
    var last: StoredLaunchLast? = null
    var failing = false
    val saved = ArrayList<StoredLaunchDraft>()
    val claims = ArrayList<LaunchClaim>()

    val stored: StoredLaunchDraft?
      get() = drafts.values.lastOrNull()

    private fun commit() {
      if (failing) throw IOException("disk full")
    }

    val shares = HashMap<String, StoredShare>()

    override suspend fun save(draft: StoredLaunchDraft, shares: Set<String>) {
      commit()
      drafts[draft.id] = draft
      saved += draft
      for (share in shares) this.shares.getOrPut(share) { StoredShare(draft.id, emptySet()) }
    }

    override suspend fun shared(id: String): StoredShare? = shares[id]

    override suspend fun saveLast(last: StoredLaunchLast) {
      commit()
      this.last = last
    }

    override suspend fun markThrown(draft: String, thrown: Boolean) {
      commit()
      drafts.computeIfPresent(draft) { _, held -> held.copy(thrown = thrown) }
    }

    override suspend fun drop(draft: String) {
      commit()
      drafts -= draft
    }

    override suspend fun launched(draft: String, claim: LaunchClaim?, rest: StoredLaunchDraft): Int {
      commit()
      claim?.let { claims += it }
      drafts -= draft
      return 0
    }
  }

  private class Pictures : LaunchImages {
    var outcome: UploadOutcome = UploadOutcome.Uploaded(mapOf(IMAGE.id to AttachmentRef("image", "pending-1", IMAGE.name, IMAGE.mimeType, IMAGE.sizeBytes)))
    val uploads = ArrayList<Pair<EnvironmentId, List<String>>>()
    var reopened = 0
    var fault: Exception? = null
    var duringUpload: () -> Unit = {}

    override val tray = MutableStateFlow(HeldImages.NONE)

    override fun take(sources: List<ImageSource>, current: () -> Boolean, begin: suspend () -> Unit): Deferred<Intake> = CompletableDeferred(Intake.nowhere(sources.size))

    override fun detach(id: String, allowed: () -> Boolean) = Unit

    override suspend fun upload(env: EnvironmentId, ids: List<String>): UploadOutcome {
      fault?.let { throw it }
      duringUpload()
      return outcome.also { uploads += env to ids }
    }

    override fun reopened() {
      reopened++
    }

    override fun retry() = Unit

    override suspend fun <T> moving(commit: suspend () -> T): T = commit()

    override suspend fun dropping(commit: suspend () -> Unit) = commit()

    override fun close() = Unit
  }

  private inner class Rig(val test: TestScope, links: Map<EnvironmentId, LinkStatus>, stored: List<StoredLaunchDraft> = emptyList(), last: StoredLaunchLast? = null, shell: ShellState? = null, config: String = Golden.text("plain/HostConfig"), val pictures: Pictures = Pictures()) {
    val ports = links.keys.associateWith { Host(it) }
    val sessions = ports.mapValues { MutableStateFlow<SessionPort?>(it.value) }
    val hosts = MutableStateFlow(links.map { (id, link) -> EnvironmentModel(id, id.value, "http://${id.value}", link) })
    val facts = MutableStateFlow(links.keys.associateWith { factsOf(it, config) })
    val shells = shell?.let { MutableStateFlow(ShellView(1, it, ViewSource.Live, Freshness.Current)) }
    val views = links.keys.associateWith { shells }.toMutableMap()
    val disk = Disk(stored)
    val unsent = MutableStateFlow<List<UnsentThread>>(emptyList())
    private val otherPictures = HashMap<String, Pictures>()
    private var pictured: String? = null
    val errors = ArrayList<Throwable>()
    val paintedWhile = ArrayList<UnsentState>()
    var paintFault: RuntimeException? = null
    private var ids = 0
    val launcher: Launcher =
      Launcher(
        test.backgroundScope, stored, last, links.keys, disk,
        { id -> sessions[id]?.let { HostPort(it, MutableStateFlow(LinkState.Online), {}) } },
        hosts, facts, views::get, { "id-${++ids}" }, { test.testScheduler.currentTime }, 400, errors::add, unsent, ::picturesOf,
      ) { _, _, _ ->
        paintedWhile += unsent.value.map { it.state }
        paintFault?.let { throw it }
      }

    /** The images of the first draft whose images are asked for are [pictures]; every other has its own. */
    private fun picturesOf(draft: String): Pictures {
      if (pictured == null) pictured = draft
      return if (draft == pictured) pictures else otherPictures.getOrPut(draft) { Pictures() }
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

  @Test
  fun sharesWithNoComputerPairedAreDraftsOfTheirOwnThatOpenOnTheFirstOnePaired() = runTest {
    val rig = Rig(this, emptyMap())
    val shares = listOf("One", "Two").map { rig.launcher.share("share-$it", it, emptyList(), null) }
    assertTrue(shares.all { it.saved })
    assertEquals(listOf("One", "Two"), rig.disk.drafts.values.map { it.text })
    rig.pass()
    assertEquals(setOf("One", "Two"), rig.unsent.value.map { it.line }.toSet())
    rig.hosts.value = listOf(EnvironmentModel(b, "b", "http://b", LinkStatus.Online))
    rig.pass()
    val opened = rig.launcher.open(shares[0].draft).model.value
    assertEquals("One" to b, opened.text to opened.host)
  }

  @Test
  fun handingOverTheSameShareAgainAddsNothing() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    repeat(2) { assertEquals("share-1", rig.launcher.share("share-1", "Read this", emptyList(), null).draft) }
    assertEquals(listOf("Read this"), rig.disk.drafts.values.map { it.text })
  }

  @Test
  fun aShareJoinsTheThreadBeingWrittenAndIsOnDiskBeforeItsFieldShowsIt() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    val handle = rig.launcher.open()
    handle.edit("Look at this:")
    assertEquals(handle.draft, rig.launcher.share("share-1", "https://example.com", emptyList(), into = handle.draft).draft)
    assertEquals("Look at this:\n\nhttps://example.com", rig.disk.drafts.values.single().text)
    rig.pass()
    assertEquals("Look at this:" to "https://example.com", handle.model.value.let { it.text to it.arrived })
    handle.edit("Look at this, please:")
    assertEquals("https://example.com", handle.takeArrived())
    assertEquals("", handle.takeArrived())
    rig.pass(1_000)
    assertEquals("Look at this, please:\n\nhttps://example.com", rig.disk.drafts.values.single().text)
  }

  @Test
  fun aLaunchThisBuildCannotReadIsShownWithItsWordsAndNeverChangedOnlyThrownAway() = runTest {
    val launch = """{"commandIdV9":"c","initialMessage":{"text":"Precious words","more":[1]},"other":{}}"""
    val row = StoredLaunchDraft("d1", a.value, "p1", false, null, null, null, null, null, null, "", "t-1", "c-1", "m-1", launch, needsHost = false, tried = false, thrown = false, touchedAtMs = 1)
    val rig = Rig(this, mapOf(a to LinkStatus.Online), stored = listOf(row))
    rig.pass(5_000)
    assertEquals(UnsentState.Unreadable("Precious words"), rig.unsent.value.single().state)
    val handle = rig.launcher.open("d1")
    handle.edit("Something else")
    handle.pickHost(b)
    handle.start()
    handle.editAgain()
    rig.launcher.hostGone(a, rig.launcher.leaving(a))
    rig.launcher.flush()
    rig.pass(5_000)
    handle.close()
    rig.pass(5_000)
    assertEquals(mapOf("d1" to row), rig.disk.drafts)
    assertTrue(rig.launcher.throwAway("d1"))
    rig.pass(1_000)
    assertEquals(row.copy(thrown = true), rig.disk.drafts.getValue("d1"))
    rig.launcher.bringBack("d1")
    rig.pass(30_000)
    assertEquals(row, rig.disk.drafts.getValue("d1"))
    rig.launcher.throwAway("d1")
    rig.pass(30_000)
    assertEquals(emptyMap(), rig.disk.drafts)
  }

  @Test
  fun aDraftOfOnlyPhotosStaysOnTheComputerItWasStartedOn() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Offline, b to LinkStatus.Online))
    val handle = rig.launcher.open()
    handle.attach(listOf(ImageSource { null }))
    rig.pictures.tray.value = HeldImages(listOf(IMAGE), 0)
    rig.pass()
    assertEquals(b, handle.model.value.host)
    rig.link(a, LinkStatus.Online)
    rig.pass()
    assertEquals(b, handle.model.value.host)
  }

  @Test
  fun aSaveThatFailsSaysSoAndTheNextOneThatWorksHoldsEverything() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    val handle = rig.launcher.open()
    rig.disk.failing = true
    handle.edit("Not saved yet")
    rig.pass(1_000)
    assertTrue(handle.model.value.unsaved)
    assertFalse(rig.launcher.share("share-1", "Shared", emptyList(), into = handle.draft).saved)
    rig.disk.failing = false
    handle.saveAgain()
    rig.pass()
    assertFalse(handle.model.value.unsaved)
    assertEquals("Not saved yet\n\nShared", rig.disk.drafts.values.single().text)
  }

  @Test
  fun aHostThatSaysTheThreadIsTakenKeepsTheDraftLockedSinceItMayBeThatThread() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    rig.ports.getValue(a).launched = { failure("""{"name":"ThreadLaunchError","message":"Thread launch c failed during create-thread.","cause":{"name":"OrchestratorThreadAlreadyExistsError","message":"Exists."}}""", ""","threadIdTaken":true""") }
    val handle = rig.launcher.open()
    handle.edit("Once")
    handle.start()
    rig.pass()
    assertEquals(LaunchPhase.Failed(LaunchFailure.Unconfirmed, "Exists."), handle.model.value.phase)
    assertTrue(handle.model.value.locked)
    handle.edit("Twice")
    rig.pass(1_000)
    assertEquals("Once", handle.model.value.text)
    assertNotNull(rig.disk.stored?.sent)
  }

  @Test
  fun threadsStartOnTwoComputersAtOnceWhileAThirdIsWrittenAndOneFailureStaysItsOwn() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online, b to LinkStatus.Online))
    val answers = listOf(a, b).associateWith { CompletableDeferred<Unit>() }
    for ((id, answer) in answers) {
      val normal = rig.ports.getValue(id).launched
      rig.ports.getValue(id).launched = { payload -> answer.await(); if (id == b) refusal() else normal(payload) }
    }
    for (id in listOf(a, b)) {
      rig.launcher.open().apply {
        pickHost(id)
        edit("On ${id.value}")
        start()
        close()
      }
    }
    assertEquals(setOf("On host-a", "On host-b"), rig.unsent.value.filter { it.state == UnsentState.Starting }.map { it.line }.toSet(), "both rows are there at the tap")
    val third = rig.launcher.open()
    third.edit("Next one")
    rig.pass()
    assertEquals(2, rig.unsent.value.size, "the one being written is on its own screen")
    answers.values.forEach { it.complete(Unit) }
    rig.pass()
    val states = rig.unsent.value.associate { it.line to it.state }
    assertIs<UnsentState.Started>(states["On host-a"])
    assertEquals(UnsentState.Failed(LaunchFailure.Refused, "No."), states["On host-b"])
    assertEquals("Next one", third.model.value.text)
    third.close()
    rig.pass()
    assertEquals(UnsentState.Draft, rig.unsent.value.first { it.line == "Next one" }.state)
  }

  @Test
  fun typingInAnOpenDraftNeverChangesTheList() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    rig.launcher.share("share-1", "Waiting", emptyList(), null)
    val handle = rig.launcher.open()
    rig.pass()
    val before = rig.unsent.value
    for (length in 1..40) {
      handle.edit("x".repeat(length))
      rig.pass(20)
    }
    rig.pass(1_000)
    assertTrue(before === rig.unsent.value)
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

  private fun Rig.confirmProject(port: Host, shell: ShellState = repoShell) {
    val server = ServerInfo("host", null, true, true, null)
    port.info.complete(server)
    shells!!.value = ShellView(3, shell, ViewSource.Live, Freshness.Current, server.identity)
  }

  private fun repoAt(root: String) = repoShell.copy(projects = repoShell.projects.put(repo.value, repoShell.projects[repo.value]!!.copy(workspaceRoot = root)))

  private fun fileConfig() = configWith(settings = """{"defaultThreadEnvMode":null}""")

  private fun NewThreadHandle.start() = start(model.value, model.value.text)

  private fun refusal(): Nothing =
    failure("""{"name":"ThreadLaunchError","message":"Thread launch c failed during create-thread.","cause":{"name":"OrchestratorCommandRejectedError","message":"No."}}""")

  private fun failure(cause: String, more: String = ""): Nothing =
    throw RpcFailed(
      "orchestration.launchThread",
      ExitResult.Failure(listOf(FailureCause.Fail("OrchestrationV2ThreadLaunchError", null, """{"_tag":"OrchestrationV2ThreadLaunchError","message":"Failed to launch thread","cause":$cause$more}"""))),
    )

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
    assertEquals(listOf<UnsentState>(UnsentState.Starting), rig.paintedWhile)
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
    assertEquals(listOf(Triple(b, sent.messageId!!.value, listOf("pending-1"))), rig.disk.claims.map { Triple(it.env, it.messageId, it.uploadIds) })
  }

  @Test
  fun imagesALaunchCouldNotMarkSentAreMarkedOnceTheStoreWorksAgain() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell)
    val host = rig.ports.getValue(a)
    val normal = host.launched
    host.launched = { payload -> normal(payload).also { rig.disk.failing = true } }
    rig.pictures.tray.value = HeldImages(listOf(IMAGE), 0)
    val handle = rig.launcher.open()
    rig.pass()
    handle.edit("What is wrong here?")
    rig.pass()
    handle.start()
    rig.pass()
    assertIs<LaunchPhase.Started>(handle.model.value.phase)
    val first = host.launches().single().initialMessage!!.messageId!!.value
    assertEquals(emptyList(), rig.disk.claims)
    handle.close()
    rig.disk.failing = false
    rig.launcher.flush()
    rig.pass()
    rig.launcher.flush()
    rig.pass()
    assertEquals(listOf(first), rig.disk.claims.map { it.messageId })
    assertEquals(emptyList(), rig.disk.drafts.values.toList())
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
  fun aMessageLongerThanAHostTakesBlocksStartUntilItIsShortened() = runTest {
    val rig = Rig(this, mapOf(b to LinkStatus.Online))
    val handle = rig.launcher.open()
    handle.edit("a".repeat(120_001))
    rig.pass()
    assertEquals(setOf(StartBlocker.MessageTooLong), handle.model.value.blockers)
    handle.start()
    rig.pass()
    assertEquals(emptyList(), rig.ports.getValue(b).launches())
    handle.edit("a".repeat(120_000) + "\n")
    rig.pass()
    handle.start()
    rig.pass()
    assertEquals("a".repeat(120_000), rig.ports.getValue(b).launches().single().initialMessage!!.text)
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
    rig.ports.getValue(b).launched = { throw ReplyTimeout("orchestration.launchThread") }
    val handle = rig.launcher.open()
    handle.edit("Maybe made")
    rig.pass()
    handle.start()
    rig.pass()
    assertTrue(handle.model.value.locked)
    handle.editAgain()
    assertEquals(1, rig.pictures.reopened)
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
    rig.launcher.share("share-1", "Shared from another app", emptyList(), into = handle.draft)
    assertEquals("Shared from another app", handle.takeArrived())
    val seen = handle.model.value
    assertEquals(b, seen.host)
    rig.link(a, LinkStatus.Online)
    handle.start(seen, "Shared from another app")
    rig.pass()
    assertIs<LaunchPhase.Started>(handle.model.value.phase)
    assertEquals(1, rig.ports.getValue(b).launches().size)
    assertTrue(rig.ports.getValue(a).calls.isEmpty())
    val next = rig.launcher.open()
    next.edit("Second thread")
    rig.pass()
    val drawn = next.model.value
    assertEquals(b, drawn.host)
    next.pickHost(a)
    next.start(drawn, "Second thread")
    rig.pass()
    assertEquals(LaunchPhase.Failed(LaunchFailure.Changed, null), next.model.value.phase)
    assertEquals(a, next.model.value.host)
    assertTrue(rig.ports.getValue(a).calls.isEmpty())
    assertEquals(1, rig.ports.getValue(b).launches().size)
  }

  @Test
  fun aLockedRetryGoesOnlyToItsOwnHostAndIsNotPossibleWithoutIt() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online, b to LinkStatus.Online))
    rig.ports.getValue(a).launched = { throw ReplyTimeout("orchestration.launchThread") }
    val handle = rig.launcher.open()
    handle.edit("Only for host A")
    handle.start()
    rig.pass()
    assertTrue(handle.model.value.locked)
    assertEquals(LaunchFailure.Unconfirmed, (handle.model.value.phase as LaunchPhase.Failed).reason)
    rig.hosts.value = rig.hosts.value.filter { it.id != a }
    rig.pass()
    handle.start()
    rig.pass()
    assertTrue(rig.ports.getValue(b).calls.isEmpty())
    assertEquals(null, handle.model.value.host)
    assertTrue(StartBlocker.NoHost in handle.model.value.blockers)
    rig.launcher.hostGone(a, emptyList())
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
    rig.launcher.hostGone(a, emptyList())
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
    val leaving = rig.launcher.leaving(a)
    assertTrue(handle.model.value.locked, "nothing changes until the host is forgotten on disk")
    val stored = leaving.single().stored
    rig.disk.save(stored, emptySet())
    rig.launcher.hostGone(a, leaving)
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
  fun textSharedWhileALaunchIsLockedIsADraftOfItsOwnAndIsNeverSentWithIt() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell)
    val port = rig.ports.getValue(a)
    val normal = port.launched
    port.launched = { throw ReplyTimeout("orchestration.launchThread") }
    val handle = rig.launcher.open()
    handle.edit("First thread")
    rig.pass()
    handle.start()
    rig.pass()
    assertTrue(handle.model.value.locked)
    val shared = rig.launcher.share("share-1", "Shared later", emptyList(), into = handle.draft)
    assertTrue(shared.saved)
    assertEquals("Shared later", rig.disk.drafts.getValue("share-1").text)
    assertEquals("First thread", handle.model.value.text)
    port.launched = normal
    rig.confirmProject(port)
    handle.start()
    rig.pass()
    assertIs<LaunchPhase.Started>(handle.model.value.phase)
    assertEquals(listOf("First thread", "First thread"), port.launches().map { it.initialMessage?.text })
    assertEquals("Shared later", rig.launcher.open(shared.draft).model.value.text)
  }

  @Test
  fun textWrittenBeforeTheHostsDefaultsLoadLaunchesWithThoseDefaults() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell)
    val port = rig.ports.getValue(a)
    val loaded = rig.facts.value.mapValues { (_, facts) -> facts.copy(defaults = facts.defaults.copy(runtimeMode = RuntimeMode.ApprovalRequired, worktree = true)) }
    rig.facts.value = emptyMap()
    val handle = rig.launcher.open()
    rig.pass()
    handle.edit("Shared from the browser")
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
    port.branches = { noRepository() }
    val handle = rig.launcher.open(first.draft)
    rig.pass()
    val seen = handle.model.value
    handle.start(seen, "Refactor in a worktree")
    rig.pass()
    assertTrue(port.launches().isEmpty())
    assertEquals(WorkspaceMode.NewWorktree, handle.model.value.workspace)
    assertTrue(StartBlocker.WorkspaceUnsupported in handle.model.value.blockers)
    handle.pickWorkspace(WorkspaceMode.Local)
    rig.pass()
    handle.start(handle.model.value, "Refactor in a worktree")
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
    rig.ports.getValue(a).branches = { noRepository() }
    rig.launcher.visit()
    runCurrent()
    handle.start(seen, "Refactor in a worktree")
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
    handle.start(handle.model.value, "Ask before editing")
    rig.pass()
    assertTrue(port.launches().isEmpty())
    assertEquals(RuntimeMode.ApprovalRequired, handle.model.value.runtime)
    assertTrue(StartBlocker.RuntimeUnsupported in handle.model.value.blockers)
    handle.pickRuntime(RuntimeMode.FullAccess)
    rig.pass()
    handle.start(handle.model.value, "Ask before editing")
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
    handle.start(handle.model.value, "Plan the migration")
    rig.pass()
    assertTrue(port.launches().isEmpty())
    assertTrue(handle.model.value.plan)
    assertTrue(StartBlocker.PlanUnsupported in handle.model.value.blockers)
    handle.pickPlan(false)
    rig.pass()
    handle.start(handle.model.value, "Plan the migration")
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
    assertEquals(RuntimeMode.AutoAcceptEdits, rig.launcher.open().model.value.runtime)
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
    val pictures = Pictures().also { it.tray.value = HeldImages(listOf(IMAGE), 0, StoredRead.Reading) }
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

  private fun TestScope.worktreeRig(settings: String = "{}", shell: ShellState = repoShell, stored: List<StoredLaunchDraft> = emptyList()) =
    Rig(this, mapOf(a to LinkStatus.Online), stored = stored, shell = shell, config = configWith(settings = settings))

  @Test
  fun aNewWorktreeStartsWhereTheOfficialAppsStartItAndFromTheRemoteAsTheSettingsSay() = runTest {
    suspend fun TestScope.started(settings: String, list: String): Pair<String?, Boolean?> {
      val rig = worktreeRig(settings)
      val port = rig.ports.getValue(a)
      port.branches = { list }
      val handle = rig.launcher.open()
      handle.edit("Work apart")
      runCurrent()
      val shown = handle.model.value
      assertEquals(WorkspaceMode.NewWorktree to emptySet(), shown.workspace to shown.blockers)
      handle.start()
      runCurrent()
      val sent = port.launches().single().workspaceStrategy
      assertEquals(WorkspaceKind.Worktree to shown.base, sent.type to sent.baseRef)
      return sent.baseRef to sent.startFromOrigin
    }
    val both = branchList("fix/scroll" to "current", "main" to "default", "old" to "")
    assertEquals("main" to true, started("{}", both), "the default branch before the current one")
    assertEquals("main" to null, started("""{"newWorktreesStartFromOrigin":false}""", both), "the computer's setting")
    assertEquals("main" to null, started("""{"projectSettingsOverrides":{"p-repo":{"newWorktreesStartFromOrigin":false}}}""", both), "the project's own setting")
    assertEquals("main" to true, started("""{"newWorktreesStartFromOrigin":false,"projectSettingsOverrides":{"p-repo":{"newWorktreesStartFromOrigin":true}}}""", both), "the project's wins")
    assertEquals("origin/main" to true, started("{}", branchList("fix/scroll" to "current", "origin/main" to "default remote")), "a default only the remote has")
    assertEquals("fix/scroll" to true, started("{}", branchList("fix/scroll" to "current", "old" to "")), "no default branch")
  }

  @Test
  fun aRepositoryWithoutCommitsOrWithoutAnObviousBranchSaysSoAndWaitsForAPick() = runTest {
    val rig = worktreeRig()
    val port = rig.ports.getValue(a)
    port.branches = { branchList() }
    val fresh = rig.launcher.open()
    fresh.edit("Keep me")
    runCurrent()
    assertEquals(setOf(StartBlocker.NoCommits), fresh.model.value.blockers)
    fresh.start()
    runCurrent()
    assertEquals(emptyList(), port.launches())
    fresh.pickWorkspace(WorkspaceMode.Local)
    assertEquals(emptySet(), fresh.model.value.blockers)
    port.branches = { branchList("one" to "", "two" to "") }
    val detached = rig.launcher.open()
    detached.edit("Keep me too")
    runCurrent()
    assertEquals(setOf(StartBlocker.NoBase), detached.model.value.blockers)
    detached.pickBase("two")
    detached.start()
    runCurrent()
    assertEquals("two", port.launches().single().workspaceStrategy.baseRef)
  }

  @Test
  fun aFolderThatIsNoRepositoryStartsInItsFolderAndAnUnknownOneIsNotGuessed() = runTest {
    val unknown = repoShell.copy(projects = repoShell.projects.put(repo.value, repoShell.projects[repo.value]!!.copy(repositoryIdentity = null)))
    val rig = worktreeRig(shell = unknown)
    val port = rig.ports.getValue(a)
    val reply = CompletableDeferred<String>()
    port.branches = { reply.await() }
    val handle = rig.launcher.open()
    handle.edit("Where does this go?")
    runCurrent()
    assertEquals(setOf(StartBlocker.BranchesReading), handle.model.value.blockers)
    reply.complete(noRepository())
    runCurrent()
    assertEquals(Triple(WorkspaceMode.Local, listOf(WorkspaceMode.Local), null), handle.model.value.let { Triple(it.workspace, it.workspaces, it.base) })
    handle.start()
    runCurrent()
    assertEquals(WorkspaceKind.Root, port.launches().single().workspaceStrategy.type)
  }

  @Test
  fun aFolderThatBecameARepositoryIsAskedAboutAgainBeforeAnythingStartsInIt() = runTest {
    val unknown = repoShell.copy(projects = repoShell.projects.put(repo.value, repoShell.projects[repo.value]!!.copy(repositoryIdentity = null)))
    val rig = worktreeRig(shell = unknown)
    val port = rig.ports.getValue(a)
    port.branches = { noRepository() }
    val before = rig.launcher.open()
    runCurrent()
    assertEquals(WorkspaceMode.Local, before.model.value.workspace)
    before.close()
    val reply = CompletableDeferred<String>()
    port.branches = { reply.await() }
    val handle = rig.launcher.open()
    handle.edit("Git was set up here since")
    runCurrent()
    assertEquals(setOf(StartBlocker.BranchesReading), handle.model.value.blockers)
    reply.complete(branchList("main" to "current default"))
    runCurrent()
    assertEquals(WorkspaceMode.NewWorktree to "main", handle.model.value.let { it.workspace to it.base })
  }

  @Test
  fun aDraftThatClosesDoesNotTakeTheBranchesFromAnotherOneOpenOnTheSameProject() = runTest {
    val rig = worktreeRig()
    val reply = CompletableDeferred<String>()
    rig.ports.getValue(a).branches = { reply.await() }
    val first = rig.launcher.open()
    val second = rig.launcher.open()
    second.edit("Still here")
    runCurrent()
    first.close()
    runCurrent()
    reply.complete(branchList("main" to "current default"))
    runCurrent()
    assertEquals("main" to emptySet<StartBlocker>(), second.model.value.let { it.base to it.blockers })
  }

  @Test
  fun aRepositoryTheProjectListDoesNotNameAsOneStillOffersAWorktree() = runTest {
    val unknown = repoShell.copy(projects = repoShell.projects.put(repo.value, repoShell.projects[repo.value]!!.copy(repositoryIdentity = null)))
    val rig = worktreeRig("""{"defaultThreadEnvMode":"local"}""", unknown)
    val handle = rig.launcher.open()
    runCurrent()
    assertEquals(WorkspaceMode.Local to listOf(WorkspaceMode.Local, WorkspaceMode.NewWorktree), handle.model.value.let { it.workspace to it.workspaces })
  }

  @Test
  fun slowBranchesHoldStartOnlyBrieflyAndALateAnswerStillCounts() = runTest {
    val rig = worktreeRig()
    val port = rig.ports.getValue(a)
    val reply = CompletableDeferred<String>()
    port.branches = { reply.await() }
    val handle = rig.launcher.open()
    handle.edit("In a hurry")
    runCurrent()
    assertEquals(setOf(StartBlocker.BranchesReading), handle.model.value.blockers)
    rig.pass(5_001)
    assertEquals(setOf(StartBlocker.BranchesUnreadable), handle.model.value.blockers)
    reply.complete(branchList("main" to "current default"))
    runCurrent()
    assertEquals(emptySet<StartBlocker>() to "main", handle.model.value.let { it.blockers to it.base })
  }

  @Test
  fun branchesAreAskedForOncePerOpenedDraftAndTheLastAnswerIsThereAtOnceTheNextTime() = runTest {
    val rig = worktreeRig()
    val port = rig.ports.getValue(a)
    rig.pass(10_000)
    assertEquals(0, port.calls.size, "nothing before a draft opens")
    val first = rig.launcher.open()
    rig.pass(10_000)
    first.edit("Typing asks nothing")
    rig.pass(10_000)
    assertEquals(listOf(BranchQuery("/work/app", null, 30)), port.branchQueries())
    first.close()
    port.branches = { CompletableDeferred<String>().await() }
    val next = rig.launcher.open()
    assertEquals("main", next.model.value.base)
    rig.pass(10_000)
    assertEquals("main" to emptySet(), next.model.value.let { it.base to it.blockers - StartBlocker.EmptyMessage })
    assertEquals(2, port.branchQueries().size)
  }

  @Test
  fun aFailedBranchReadIsTriedAgainWhenTheProjectIsPickedAgain() = runTest {
    val rig = worktreeRig()
    val port = rig.ports.getValue(a)
    port.branches = { throw ReplyTimeout("vcs.listRefs") }
    val handle = rig.launcher.open()
    handle.edit("Keep this draft")
    runCurrent()
    assertEquals(setOf(StartBlocker.BranchesUnreadable), handle.model.value.blockers)
    port.branches = { branchList("main" to "default") }
    handle.pickProject(ProjectPick.Existing(repo))
    runCurrent()
    assertEquals(Triple("Keep this draft", "main", emptySet<StartBlocker>()), handle.model.value.let { Triple(it.text, it.base, it.blockers) })
  }

  @Test
  fun aPickedBranchStaysWithItsDraftThroughAKillAndStartsWithoutTheList() = runTest {
    val rig = worktreeRig("""{"defaultThreadEnvMode":"local"}""")
    val handle = rig.launcher.open()
    runCurrent()
    handle.pickBase("release/2")
    handle.edit("Backport the fix")
    rig.pass(1_000)
    assertEquals(WorkspaceMode.NewWorktree to listOf("release/2", "main"), handle.model.value.let { it.workspace to it.branches.map(Branch::name) })
    val again = worktreeRig("""{"defaultThreadEnvMode":"local"}""", stored = listOf(rig.disk.drafts.getValue(handle.draft)))
    again.ports.getValue(a).branches = { CompletableDeferred<String>().await() }
    val restored = again.launcher.open(handle.draft)
    runCurrent()
    assertEquals("release/2" to emptySet(), restored.model.value.let { it.base to it.blockers })
    restored.start()
    runCurrent()
    assertEquals("release/2", again.ports.getValue(a).launches().single().workspaceStrategy.baseRef)
  }

  @Test
  fun aBaseThatMovedAfterItWasDrawnSendsNothing() = runTest {
    val rig = worktreeRig()
    val port = rig.ports.getValue(a)
    val handle = rig.launcher.open()
    handle.edit("From main")
    runCurrent()
    val seen = handle.model.value
    port.branches = { branchList("trunk" to "current default") }
    rig.launcher.visit()
    runCurrent()
    handle.start(seen, "From main")
    runCurrent()
    assertEquals(LaunchPhase.Failed(LaunchFailure.Changed, null) to "trunk", handle.model.value.let { it.phase to it.base })
    assertEquals(emptyList(), port.launches())
  }

  @Test
  fun anotherProjectDoesNotKeepThePickedBranch() = runTest {
    val other = ProjectId("p-other")
    val rig = worktreeRig(shell = repoShell.copy(projects = repoShell.projects.put(other.value, Project(other, "Other", "/work/other", RawJson("{}"), Timestamp(0), Timestamp(0)))))
    val handle = rig.launcher.open()
    runCurrent()
    handle.pickBase("release/2")
    handle.pickProject(ProjectPick.Existing(repo))
    assertEquals("release/2", handle.model.value.base)
    handle.pickProject(ProjectPick.Existing(other))
    runCurrent()
    assertEquals("main", handle.model.value.base)
  }

  @Test
  fun branchesAreFoundByNameOnTheHostOfTheProjectShown() = runTest {
    val rig = worktreeRig()
    val port = rig.ports.getValue(a)
    val handle = rig.launcher.open()
    runCurrent()
    port.branches = { branchList("fix/scroll" to "") }
    val found = handle.findBranches("scroll")
    runCurrent()
    assertEquals(listOf(Branch("fix/scroll")), found.await())
    assertEquals(BranchQuery("/work/app", "scroll", 30), port.branchQueries().last())
    port.branches = { throw ReplyTimeout("vcs.listRefs") }
    val lost = handle.findBranches("scroll")
    runCurrent()
    assertNull(lost.await())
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
  fun workLeftByAForgottenHostWaitsForAPickAndCarriesOnlyItsAccessAndPlanAcrossARestart() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online, b to LinkStatus.Online))
    val handle = rig.launcher.open()
    handle.pickHost(a)
    handle.pickRuntime(RuntimeMode.ApprovalRequired)
    handle.pickPlan(true)
    handle.edit("For host A only")
    rig.launcher.hostGone(a, rig.launcher.leaving(a))
    rig.hosts.value = rig.hosts.value.filter { it.id != a }
    rig.pass(1_000)
    assertEquals(null, handle.model.value.host)

    val stored = assertNotNull(rig.disk.stored)
    assertEquals(listOf("ApprovalRequired", true, null, null), listOf(stored.runtime, stored.plan, stored.model, stored.environment))
    val later = Rig(this, mapOf(b to LinkStatus.Online), stored = listOf(stored))
    val again = later.launcher.open(stored.id)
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
    rig.hosts.value = seen.map { if (it.id == a) it.copy(link = LinkStatus.Offline) else it }
    rig.launcher.hostGone(a, rig.launcher.leaving(a))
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
    rig.launcher.hostGone(a, emptyList())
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
  fun lockedRetryWaitsForTheReconnectedShellAndRequiresAnActiveProject() = runTest {
    val archived = repoShell.projects[repo.value]!!.copy(archivedAt = Timestamp(20))
    for (snapshot in listOf(ShellState.Empty, repoShell.copy(projects = repoShell.projects.put(repo.value, archived)), repoShell)) {
      val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell)
      val handle = rig.launcher.open()
      handle.edit("Keep this")
      val first = rig.ports.getValue(a)
      first.launched = { throw ReplyTimeout("orchestration.launchThread") }
      rig.pass()
      handle.start()
      rig.pass()
      val payload = assertNotNull(rig.disk.stored?.sent)
      val next = Host(a)
      val server = ServerInfo("next", null, true, true, null)
      next.info.complete(server)
      rig.sessions.getValue(a).value = next
      handle.start()
      rig.pass()
      assertTrue(next.launches().isEmpty())
      assertTrue(handle.model.value.locked)
      rig.shells!!.value = ShellView(4, snapshot, ViewSource.Live, Freshness.Current, server.identity)
      rig.pass()
      if (snapshot === repoShell) {
        assertEquals(payload, next.calls.single { it.tag == "orchestration.launchThread" }.payload)
        assertTrue(next.calls.none { it.tag == "server.getProviderRuntimeModeLimits" })
      } else {
        assertTrue(next.launches().isEmpty())
        assertEquals(payload, rig.disk.stored?.sent)
        assertTrue(handle.model.value.locked)
      }
    }
  }

  @Test
  fun aFolderRestrictionBlocksInheritedRestoredAndRetargetedLaunchesUntilReviewed() = runTest {
    val site = ProjectId("site")
    val shell = repoShell.copy(projects = repoShell.projects.put(site.value, Project(site, "Site", "/work/site", null, Timestamp(0), Timestamp(0))))
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = shell)
    val port = rig.ports.getValue(a)
    val restricted = """{"limits":[{"mode":"auto-accept-edits","reason":"Ask here"}]}"""
    port.limits = { restricted }
    val handle = rig.launcher.open()
    handle.edit("Run only with the permissions shown")
    rig.pass()
    handle.start()
    rig.pass()
    assertEquals(LaunchPhase.Failed(LaunchFailure.Changed, "Ask here"), handle.model.value.phase)
    assertTrue(port.launches().isEmpty())
    handle.pickRuntime(RuntimeMode.AutoAcceptEdits)
    handle.close()
    rig.pass(1_000)
    val stored = assertNotNull(rig.disk.stored)
    val back = Rig(this, mapOf(a to LinkStatus.Online), listOf(stored), shell = shell)
    val host = back.ports.getValue(a)
    val seen = mutableListOf<Pair<String?, String?>>()
    host.limits = { payload ->
      val query = WireJson.parseToJsonElement(payload).jsonObject
      seen += query.string("instanceId") to query.string("cwd")
      restricted
    }
    val resumed = back.launcher.open(stored.id)
    back.pass()
    resumed.start()
    back.pass()
    resumed.pickProject(ProjectPick.Existing(site))
    back.pass()
    resumed.start()
    back.pass()
    assertTrue(host.launches().isEmpty())
    assertEquals(listOf("codex" to "/work/app", "codex" to "/work/site"), seen.toList())
    assertFalse(resumed.model.value.locked)
    resumed.pickRuntime(RuntimeMode.ApprovalRequired)
    back.pass()
    resumed.start()
    back.pass()
    assertEquals(WireRuntimeMode.ApprovalRequired, host.launches().single().runtimeMode)
  }

  @Test
  fun limitsAreCheckedAgainAfterUploadsAndOnlyAnUnsupportedHostFallsBack() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell)
    val port = rig.ports.getValue(a)
    val handle = rig.launcher.open()
    rig.pictures.tray.value = HeldImages(listOf(IMAGE), 0, StoredRead.Done)
    handle.edit("Review")
    rig.pass()
    rig.pictures.duringUpload = {
      port.limits = { """{"limits":[{"mode":"auto-accept-edits","reason":"Review access"}]}""" }
    }
    handle.start()
    rig.pass()
    assertEquals(2, port.calls.count { it.tag == "server.getProviderRuntimeModeLimits" })
    assertTrue(port.launches().isEmpty())
    assertFalse(handle.model.value.locked)
    rig.pictures.duringUpload = {}
    port.limits = { throw ReplyTimeout("server.getProviderRuntimeModeLimits") }
    handle.start()
    rig.pass()
    assertTrue(port.launches().isEmpty())
    port.limits = { throw RpcFailed("server.getProviderRuntimeModeLimits", ExitResult.Failure(listOf(FailureCause.Die("Unknown request tag")))) }
    handle.start()
    rig.pass()
    assertEquals(WireRuntimeMode.AutoAcceptEdits, port.launches().single().runtimeMode)
  }

  @Test
  fun explicitOptionsRoundTripThroughDraftLastAndTheExactLockedPayload() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell)
    val handle = rig.launcher.open()
    val pick = ModelPick("codex", "gpt-5.4", decodeOptions("""{"fast":false,"reasoningEffort":"high"}"""))
    handle.pickModel(pick)
    handle.edit("Keep this")
    handle.close()
    rig.pass(1_000)
    val stored = assertNotNull(rig.disk.stored)
    assertEquals(pick.options?.encodeOptions(), stored.options)
    assertEquals(stored.options, rig.disk.last?.options)
    val back = Rig(this, mapOf(a to LinkStatus.Online), listOf(stored), rig.disk.last, repoShell, configWith("""{"defaultModelSelection":null}"""))
    assertEquals(pick, back.launcher.open("another").model.value.model)
    val resumed = back.launcher.open(stored.id)
    back.pass()
    assertEquals(pick, resumed.model.value.model)
    back.ports.getValue(a).launched = { throw ReplyTimeout("orchestration.launchThread") }
    resumed.start()
    back.pass()
    val locked = back.disk.drafts.getValue(stored.id)
    val payload = assertNotNull(locked.sent).replaceFirst("{", "{  ")
    assertEquals(stored.options, back.ports.getValue(a).launches().single().modelSelection.options)
    val retry = Rig(this, mapOf(a to LinkStatus.Online), listOf(locked.copy(sent = payload)), shell = repoShell)
    retry.confirmProject(retry.ports.getValue(a))
    val reopened = retry.launcher.open(stored.id)
    assertEquals(pick, reopened.model.value.model)
    reopened.start()
    retry.pass()
    assertEquals(payload, retry.ports.getValue(a).calls.single { it.tag == "orchestration.launchThread" }.payload)
  }

  @Test
  fun legacyProjectFieldsApplyOnlyBeforeFoldingAndAnOverrideWins() = runTest {
    val legacy = ModelSelection("codex", "gpt-5.4", decodeOptions("""{"effort":"high"}"""))
    val project = repoShell.projects[repo.value]!!.copy(defaultModelSelection = legacy, defaultThreadEnvMode = "worktree")
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell.copy(projects = repoShell.projects.put(repo.value, project)))
    rig.facts { it.copy(projectSettingsFolded = false, defaults = it.defaults.copy(worktree = false)) }
    val handle = rig.launcher.open()
    rig.pass()
    assertEquals(legacy.options, handle.model.value.model?.options)
    assertEquals(WorkspaceMode.NewWorktree, handle.model.value.workspace)
    rig.facts { it.copy(projectSettingsFolded = true) }
    rig.pass()
    assertNull(handle.model.value.model?.options)
    assertEquals(WorkspaceMode.Local, handle.model.value.workspace)
    rig.facts { factsOf(a, configWith("""{"projectSettingsFolded":false,"projectSettingsOverrides":{"p-repo":{"defaultThreadEnvMode":"local","defaultModelSelection":{"instanceId":"codex","model":"gpt-5.4","options":{"effort":"low"}}}}}""")) }
    rig.pass()
    assertEquals(decodeOptions("""{"effort":"low"}"""), handle.model.value.model?.options)
    assertEquals(WorkspaceMode.Local, handle.model.value.workspace)
  }

  @Test
  fun reconnectDuringUploadCannotLaunchWithThePreviousSessionsDefaults() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell)
    val handle = rig.launcher.open()
    rig.pictures.tray.value = HeldImages(listOf(IMAGE), 0, StoredRead.Done)
    handle.edit("Review it")
    rig.pass()
    val next = Host(a)
    rig.pictures.duringUpload = {
      rig.sessions.getValue(a).value = next
      rig.facts { it.copy(live = false) }
    }
    handle.start()
    rig.pass()
    assertEquals(LaunchPhase.Failed(LaunchFailure.Changed, null), handle.model.value.phase)
    assertTrue(rig.ports.getValue(a).launches().isEmpty())
    assertTrue(next.launches().isEmpty())
    rig.pictures.duringUpload = {}
    val options = decodeOptions("""{"effort":"low"}""")
    rig.facts { it.copy(live = true, defaults = it.defaults.copy(options = options)) }
    rig.pass()
    assertEquals(options, handle.model.value.model?.options)
    handle.start()
    rig.pass()
    assertEquals(options?.encodeOptions(), next.launches().single().modelSelection.options)
  }

  @Test
  fun driftDuringUploadRequiresReviewAndAnArchivedDestinationCannotBeRetried() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell)
    val handle = rig.launcher.open()
    rig.pictures.tray.value = HeldImages(listOf(IMAGE), 0, StoredRead.Done)
    handle.edit("Review it")
    rig.pass()
    val next = decodeOptions("""{"reasoningEffort":"high"}""")
    rig.pictures.duringUpload = { rig.facts { it.copy(defaults = it.defaults.copy(options = next)) } }
    handle.start()
    rig.pass()
    assertEquals(LaunchPhase.Failed(LaunchFailure.Changed, null), handle.model.value.phase)
    assertFalse(handle.model.value.locked)
    val port = rig.ports.getValue(a)
    assertTrue(port.launches().isEmpty())
    assertEquals(next, handle.model.value.model?.options)
    port.launched = { throw ReplyTimeout("orchestration.launchThread") }
    handle.start()
    rig.pass()
    assertTrue(handle.model.value.locked)
    val archived = repoShell.projects[repo.value]!!.copy(archivedAt = Timestamp(20))
    rig.shells!!.value = ShellView(2, repoShell.copy(projects = repoShell.projects.put(repo.value, archived)), ViewSource.Live, Freshness.Current)
    rig.pass()
    assertTrue(StartBlocker.NoProject in handle.model.value.blockers)
    assertFalse(rig.launcher.startAgain(handle.draft))
    handle.start()
    rig.pass()
    assertEquals(1, port.launches().size)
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
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = repoShell)
    val port = rig.ports.getValue(a)
    val answer = port.launched
    port.launched = { throw ReplyTimeout("orchestration.launchThread") }
    val handle = rig.launcher.open()
    handle.edit("Ship it once")
    rig.pass()
    handle.start()
    rig.pass()
    assertEquals(LaunchPhase.Failed(LaunchFailure.Unconfirmed, null), handle.model.value.phase)
    rig.sessions.getValue(a).value = null
    rig.link(a, LinkStatus.Connecting)
    rig.confirmProject(port)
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

  private fun row(id: String, sent: String? = null, runtime: String? = null, text: String = "Words") =
    StoredLaunchDraft(id, a.value, "p1", false, null, null, runtime, null, null, null, text, "t-1", "c-1", "m-1", sent, needsHost = false, tried = false, thrown = false, touchedAtMs = 1)

  @Test
  fun aStoredLaunchWithDamagedImagesOrAnotherDraftsIdsOpensAsUnreadableAndIsNeverSent() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    rig.ports.getValue(a).launched = { throw ReplyTimeout("orchestration.launchThread") }
    val lost = rig.launcher.open()
    lost.edit("Precious words")
    lost.start()
    rig.pass()
    val good = rig.disk.drafts.getValue(lost.draft)
    val sent = WireJson.parseToJsonElement(good.sent!!).jsonObject
    val first = sent.getValue("initialMessage").jsonObject
    val damaged =
      mapOf(
        "images that are no list" to JsonObject(sent + ("initialMessage" to JsonObject(first + ("attachments" to JsonObject(emptyMap()))))),
        "another command" to JsonObject(sent + ("commandId" to JsonPrimitive("other"))),
        "another thread" to JsonObject(sent + ("threadId" to JsonPrimitive("other"))),
      )
    for ((what, launch) in damaged) {
      val held = good.copy(sent = launch.toString())
      val again = Rig(this, mapOf(a to LinkStatus.Online), stored = listOf(held))
      again.pass(1_000)
      assertEquals(UnsentState.Unreadable("Precious words"), again.unsent.value.single().state, what)
      val handle = again.launcher.open(held.id)
      again.pass(1_000)
      assertEquals(LaunchPhase.Failed(LaunchFailure.DraftUnreadable, null) to "Precious words", handle.model.value.let { it.phase to it.text }, what)
      handle.start()
      again.launcher.startAgain(held.id)
      again.pass(1_000)
      assertEquals(emptyList(), again.ports.getValue(a).launches(), what)
      assertEquals(held, again.disk.drafts.getValue(held.id), what)
    }
  }

  @Test
  fun retryOnTheRowSendsTheTextTheDraftHasNowAndNeverAnOlderOne() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    val normal = rig.ports.getValue(a).launched
    rig.ports.getValue(a).launched = { refusal() }
    val handle = rig.launcher.open()
    handle.edit("Older text")
    handle.start()
    rig.pass()
    val drawn = handle.model.value
    handle.pickRuntime(RuntimeMode.ApprovalRequired)
    handle.start(drawn, "Newer text")
    rig.pass()
    assertEquals(LaunchPhase.Failed(LaunchFailure.Changed, null), handle.model.value.phase)
    handle.close()
    rig.pass()
    rig.ports.getValue(a).launched = normal
    rig.launcher.startAgain(handle.draft)
    rig.pass()
    assertEquals(listOf("Older text"), rig.ports.getValue(a).launches().map { it.initialMessage?.text })
    assertEquals("Newer text", rig.launcher.open(handle.draft).model.value.text)
  }

  @Test
  fun anUploadThisDeviceCannotRecordEndsInAFailureThatCanBeTriedAgain() = runTest {
    val rig = Rig(this, mapOf(b to LinkStatus.Online))
    rig.pictures.tray.value = HeldImages(listOf(IMAGE), 0)
    rig.pictures.fault = IOException("disk full")
    val handle = rig.launcher.open()
    handle.edit("Look at this")
    rig.pass()
    handle.start()
    rig.pass()
    assertEquals(LaunchPhase.Failed(LaunchFailure.ImagesNotUploaded, null), handle.model.value.phase)
    handle.close()
    rig.pass()
    rig.pictures.fault = null
    assertTrue(rig.launcher.startAgain(handle.draft))
    rig.pass()
    assertEquals(listOf("Look at this"), rig.ports.getValue(b).launches().map { it.initialMessage?.text })
  }

  @Test
  fun openingADraftAgainTakesItFromTheOtherScreenWhichCanNoLongerWriteOverIt() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    val first = rig.launcher.open()
    first.edit("About this:")
    val second = rig.launcher.open(first.draft)
    rig.pass()
    assertTrue(first.model.value.elsewhere)
    assertFalse(second.model.value.elsewhere)
    second.edit("About this: summarize it")
    first.edit("About this:")
    first.pickRuntime(RuntimeMode.FullAccess)
    first.leave()
    rig.pass(1_000)
    assertEquals("About this: summarize it", second.model.value.text)
    assertEquals(emptyList(), rig.unsent.value, "it is still open in the second")
    second.close()
    rig.pass(1_000)
    assertEquals("About this: summarize it", rig.disk.drafts.values.single().text)
  }

  @Test
  fun aShareJoinsNoDraftThatIsOpenInAnotherWindow() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    val open = rig.launcher.open()
    open.edit("About this:")
    val shared = rig.launcher.share("share-1", "https://example.com", emptyList(), into = null)
    rig.pass()
    assertEquals("share-1", shared.draft)
    assertEquals("About this:" to "", open.model.value.let { it.text to it.arrived })
  }

  @Test
  fun anAccessThisBuildDoesNotKnowBlocksStartInsteadOfBecomingTheDefault() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online), stored = listOf(row("d1", runtime = "Supervised")), shell = repoShell)
    val handle = rig.launcher.open("d1")
    handle.pickProject(ProjectPick.Existing(repo))
    rig.pass()
    assertTrue(StartBlocker.RuntimeUnsupported in handle.model.value.blockers)
    handle.start()
    rig.pass()
    assertEquals(emptyList(), rig.ports.getValue(a).launches())
  }

  @Test
  fun forgettingTheComputerKeepsTheAccessThatWasPicked() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online, b to LinkStatus.Online))
    val handle = rig.launcher.open()
    handle.pickHost(a)
    handle.edit("Careful")
    handle.pickRuntime(RuntimeMode.ApprovalRequired)
    rig.pass()
    rig.hosts.value = rig.hosts.value.filter { it.id != a }
    rig.launcher.hostGone(a, rig.launcher.leaving(a))
    handle.pickHost(b)
    rig.pass()
    assertEquals(RuntimeMode.ApprovalRequired, handle.model.value.runtime)
  }

  @Test
  fun projectsWithOneNameAreToldApartWhereTheyArePickedAndOnTheList() = runTest {
    val twin = ProjectId("p-twin")
    val site = ProjectId("p-site")
    val shell =
      repoAt("/work/client/app").let { it.copy(projects = it.projects.put(twin.value, Project(twin, "App", "/home/me/app", null, Timestamp(2), Timestamp(2))).put(site.value, Project(site, "Site", "/work/site", null, Timestamp(3), Timestamp(3)))) }
    val rig = Rig(this, mapOf(a to LinkStatus.Online), shell = shell)
    val handle = rig.launcher.open()
    rig.pass()
    assertEquals(mapOf(repo to "client/app", twin to "me/app", site to null), handle.model.value.projects.mapNotNull { each -> (each.pick as? ProjectPick.Existing)?.let { it.id to each.folder } }.toMap())
    handle.pickProject(ProjectPick.Existing(twin))
    handle.edit("Which one")
    handle.close()
    rig.pass()
    assertEquals("App" to "me/app", rig.unsent.value.single().let { it.project to it.folder })
  }

  @Test
  fun aWaitingDraftThisDeviceCouldNotStoreSaysSoOnTheList() = runTest {
    val rig = Rig(this, mapOf(a to LinkStatus.Online))
    rig.disk.failing = true
    rig.launcher.share("share-1", "Shared", emptyList(), null)
    rig.pass()
    assertTrue(rig.unsent.value.single().unsaved)
    rig.disk.failing = false
    assertTrue(rig.launcher.share("share-1", "Shared", emptyList(), null).saved)
    rig.pass()
    assertEquals("Shared" to false, rig.unsent.value.single().let { it.line to it.unsaved })
  }
}

/** A `vcs.listRefs` answer with each branch and what it is: `current`, `default`, `remote`. */
private fun branchList(vararg branches: Pair<String, String>): String =
  branches.joinToString(",", """{"isRepo":true,"hasPrimaryRemote":true,"refs":[""", "]}") { (name, traits) ->
    """{"name":"$name","current":${"current" in traits},"isDefault":${"default" in traits},"isRemote":${"remote" in traits}}"""
  }

private fun noRepository(): String = """{"isRepo":false,"hasPrimaryRemote":false,"refs":[]}"""

private fun branchQuery(payload: String): BranchQuery =
  WireJson.parseToJsonElement(payload).jsonObject.let { BranchQuery(it.string("cwd")!!, it.string("query"), it.long("limit")) }

private fun summary(id: ThreadId, project: ProjectId, instance: String, model: String, updated: Timestamp, archived: Timestamp, runtime: RuntimeMode = RuntimeMode.FullAccess) =
  ThreadSummary(
    id = id,
    projectId = project,
    title = "Thread ${id.value}",
    providerInstanceId = instance,
    model = model,
    runtimeMode = runtime,
    interactionMode = InteractionMode.Default,
    branch = null,
    worktreePath = null,
    lineage = Lineage(null, id, LineageKind.Listed),
    latestRunId = null,
    activeRunId = null,
    status = RunStatus.Idle,
    blockedOnThreadWait = false,
    latestRunRequestedAt = Timestamp.None,
    latestRunStartedAt = Timestamp.None,
    latestRunCompletedAt = Timestamp.None,
    latestRunCompletedAtKnown = true,
    latestRunQuiet = false,
    activityRunStartedAt = Timestamp.None,
    activityLive = null,
    lastError = null,
    lastErrorClass = null,
    pendingRequest = null,
    pendingGuestMessageCount = 0,
    preview = null,
    latestUserMessageAt = Timestamp.None,
    backgroundTasks = emptyList(),
    backgroundTaskNeedsUser = false,
    itemCount = 0,
    createdAt = updated,
    updatedAt = updated,
    archivedAt = archived,
    settledAt = Timestamp.None,
    settledOverride = null,
    unsettledAt = Timestamp.None,
    snoozedUntil = Timestamp.None,
    pinnedAt = Timestamp.None,
    pinOrderKey = null,
    activeOrderKey = null,
    group = null,
    lastVisitedAt = Timestamp.None,
    deletedAt = Timestamp.None,
  )
