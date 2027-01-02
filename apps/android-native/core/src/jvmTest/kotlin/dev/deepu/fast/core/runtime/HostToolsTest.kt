package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.engine.Freshness
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.facts.ModelFavorite
import dev.deepu.fast.core.fakehost.CommandLedger
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.sidechat.StopTarget
import dev.deepu.fast.core.usage.UsageRange
import dev.deepu.fast.core.usage.usageMonitor
import dev.deepu.fast.core.pulls.listJson
import dev.deepu.fast.core.sidechat.conversation
import kotlin.test.*
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class HostToolsTest {
  private fun <T> ToolResult<T>.value() = assertIs<ToolResult.Ok<T>>(this).value

  @Test
  fun rejectedAgentStopStillStopsItsOwnedChild() = runTest {
    val rig = paired()
    val parent = rig.ref(1)
    val child = rig.ref(2).threadId
    val handle = rig.core.thread(parent)
    rig.pass()
    val live = rig.core.conversation(parent, assertNotNull(handle.model.value.confirmedSession))
    val ledger = CommandLedger(rig.host) { if (it.payload.string("type") == "subagent.stop") CommandLedger.refusal(it) else null }
    assertFalse(live.stop(StopTarget.Agent(parent.threadId, "agent", RunId("run"), child), "stop"))
    val stopped = assertNotNull(ledger.committed["stop"])
    assertEquals("thread.stop", stopped.string("type"))
    assertEquals(child.value, stopped.string("threadId"))
    assertNull(stopped["runId"])
    handle.close()
    rig.assertQuiet()
  }

  @Test
  fun aConfirmedSessionWarmsResourcesAndOpenPullsBeforeTheFirstVisit() = runTest {
    val rig = paired()
    val env = rig.ref(1).environmentId
    rig.host.onCall("pullRequests.list") { Reply.Success(Json.parseToJsonElement(listJson)) }
    rig.core.warmHostSnapshots()
    rig.core.warmHostSnapshots()
    rig.pass(500)
    val tools = rig.core.tools(env)
    assertEquals(0.375, assertNotNull(tools.cachedResources()).cpuUtilization)
    assertEquals(1, rig.host.requestsFor("server.getHostResources").size)
    val store = rig.core.pullRequests(backgroundScope)
    assertEquals(7, store.state.value.rows().single().entry.ref.key.number)
    assertEquals(1, rig.host.requestsFor("pullRequests.list").size)
    assertTrue(rig.host.requestsFor("server.getUsageSummary").isEmpty())
    store.close()
    tools.close()
    rig.assertQuiet()
  }

  @Test
  fun limitsArriveBeforeFailedHistoryAndSnapshotsReopenOffline() = runTest {
    val rig = paired()
    val env = rig.ref(1).environmentId
    val range = UsageRange("2026-10-03", "2026-12-31", "UTC")
    val probe = "server.refreshProviders"
    rig.host.onCall(probe) { Reply.Success(Json.parseToJsonElement("""{"providers":[]}""")) }
    val monitor = rig.core.usageMonitor(range)
    assertSame(monitor, rig.core.usageMonitor(range))
    val history = "server.getUsageSummary"
    rig.host.onCall(history) { Reply.Success(JsonObject(emptyMap())) }
    rig.host.faults.delay(500) { frame -> rig.host.requestsFor(history).any { it.id == frame.requestId } }
    val session = assertNotNull(rig.core.shell(env)?.value?.confirmedSession)
    monitor.setHosts(mapOf(env to session))
    monitor.setVisible(true)
    rig.pass()
    val loading = monitor.hosts.value.single()
    assertFalse(loading.refreshing)
    assertEquals(Json.parseToJsonElement("""{"limitsOnly":true,"fresh":false}"""), rig.host.requestsFor(probe).single().payload)
    monitor.refresh()
    rig.pass()
    assertEquals(Json.parseToJsonElement("""{"limitsOnly":true,"fresh":true}"""), rig.host.requestsFor(probe).last().payload)
    assertTrue(loading.snapshot!!.accounts.isNotEmpty())
    assertTrue(rig.host.requestsFor(history).isEmpty())
    monitor.setHistoryVisible(true)
    rig.pass(600)
    val limits = assertNotNull(monitor.hosts.value.single().snapshot)
    assertTrue(limits.historyFailed)
    assertEquals(dev.deepu.fast.core.usage.UsageStatus.Online, monitor.hosts.value.single().status)
    assertEquals(loading.snapshot.accounts, limits.accounts)
    rig.host.onCall("pullRequests.list") { Reply.Success(Json.parseToJsonElement(listJson)) }
    val pulls = rig.core.pullRequests(backgroundScope)
    pulls.open()
    rig.pass()
    assertEquals(7, pulls.state.value.rows().single().entry.ref.key.number)
    pulls.close()
    rig.host.refuseUpgrades = 503
    val reopened = rig.restart()
    rig.pass()
    val saved = reopened.usageMonitor(range)
    saved.setHosts(mapOf(env to null))
    saved.setVisible(true)
    val offline = reopened.pullRequests(backgroundScope)
    rig.pass()
    assertEquals(limits.copy(historyFailed = false), saved.hosts.value.single().snapshot)
    assertTrue(offline.state.value.rows().single().stale)
    assertEquals(1, rig.host.requestsFor("pullRequests.list").size)
    offline.close()
    rig.assertQuiet()
  }

  @Test
  fun configIsSharedUntilSettingsChange() = runTest {
    val rig = paired()
    val env = rig.ref(1).environmentId
    val first = rig.core.tools(env)
    val second = rig.core.tools(env)
    val tag = "server.getConfig"
    assertTrue(rig.host.requestsFor(tag).isEmpty())
    val a = async { first.config() }
    val b = async { second.config() }
    assertEquals(a.await().value(), b.await().value())
    assertEquals(a.await().value(), rig.core.tools(env).config().value())
    assertEquals(1, rig.host.requestsFor(tag).size)
    val favorite = ModelFavorite("codex", "gpt-5.4")
    assertEquals(listOf(favorite), second.setFavorite(favorite, true, emptyList()).value())
    assertEquals(listOf(favorite), first.config().value().facts.favorites)
    assertEquals(2, rig.host.requestsFor(tag).size)
    val patch = rig.host.requestsFor("server.updateSettings").single().payload["patch"] as JsonObject
    assertEquals("""{"favorites":[]}""", patch["migrateModelPreferences"].toString())
    assertNull(patch["favorites"])
    rig.world.ignoreFavorites = true
    assertEquals(ToolResult.Unsupported, first.setFavorite(favorite, false))
    assertEquals(2, rig.host.requestsFor("server.updateSettings").size)
    assertEquals(1, rig.host.requestsFor("subscribeServerConfig").size)
    rig.assertQuiet()
  }

  @Test
  fun dispatchChecksTheGrantAndHandleAfterBuildingThePatch() = runTest {
    val rig = paired()
    val env = rig.ref(1).environmentId
    val permissions = (rig.core as Registry).engines.single().permissions
    val writes = mutableListOf<String>()
    rig.host.onClientWrite = { writes += it }
    val model = ModelFavorite("codex", "gpt-5.4")
    for (close in listOf(true, false)) {
      val tools = rig.core.tools(env)
      val initial = object : AbstractList<ModelFavorite>() {
        override val size = 1
        override fun get(index: Int): ModelFavorite {
          if (close) tools.close() else permissions.learn(listOf("orchestration:read"))
          return model
        }
      }
      assertEquals(if (close) ToolResult.Stale else ToolResult.Denied, tools.setFavorite(model, true, initial))
      assertTrue(writes.none { "server.updateSettings" in it })
    }
    rig.assertQuiet()
  }

  @Test
  fun onlyRemainingReadersAuthorizeCoalescedDispatch() = runTest {
    val rig = paired()
    val env = rig.ref(1).environmentId
    for (closeBoth in listOf(true, false)) {
      val first = rig.core.tools(env)
      val second = rig.core.tools(env)
      rig.decode.holding = true
      val a = async { first.config() }
      val b = async { second.config() }
      rig.settle()
      rig.decode.runNext()
      rig.decode.runNext()
      first.close()
      if (closeBoth) second.close()
      rig.decode.release()
      assertEquals(ToolResult.Stale, a.await())
      if (closeBoth) assertEquals(ToolResult.Stale, b.await()) else b.await().value()
      assertEquals(if (closeBoth) 0 else 1, rig.host.requestsFor("server.getConfig").size)
    }
    rig.assertQuiet()
  }

  @Test
  fun unstarringRemovesOnlySavedAliasesOfTheSameModel() = runTest {
    val rig = paired()
    val tools = rig.core.tools(rig.ref(1).environmentId)
    val current = tools.config().value().facts
    val provider = current.providers.first()
    val main = provider.models.first().copy(aliases = listOf("old", "gpt-5.3", "unused"))
    val catalog = current.copy(providers = listOf(provider.copy(models = listOf(main, provider.models.last()))))
    val saved = listOf(ModelFavorite("codex", "old"), ModelFavorite("codex", "gpt-5.3"), ModelFavorite("other", "old"))
    val model = ModelFavorite("codex", main.slug)
    assertEquals(saved.drop(1), tools.setFavorite(model, false, saved, catalog).value())
    val patch = rig.host.requestsFor("server.updateSettings").single().payload["patch"] as JsonObject
    val changes = patch["setModelFavorites"] as JsonArray
    assertEquals(listOf(main.slug, "old"), changes.map { (it as JsonObject).string("model") })
    rig.world.favorites = Json.parseToJsonElement("""[{"provider":"codex","model":"old"}]""") as JsonArray
    rig.world.ignoreFavorites = true
    assertEquals(ToolResult.Unsupported, tools.setFavorite(model, false, catalog = catalog.copy(favorites = saved)))
    rig.assertQuiet()
  }

  @Test
  fun aProjectUpdateAndLateConfigCannotUndoAConfirmedFavorite() = runTest {
    val rig = paired()
    val env = rig.ref(1).environmentId
    val tools = rig.core.tools(env)
    val model = ModelFavorite("codex", "gpt-5.4")
    rig.host.faults.delay(500) { frame -> rig.host.requestsFor("server.getConfig").any { it.id == frame.requestId } }
    val before = async { tools.config() }
    rig.pass()
    assertEquals(1, rig.host.requestsFor("server.getConfig").size)
    assertFalse(before.isCompleted)
    assertEquals(listOf(model), tools.setFavorite(model, true).value())
    rig.world.renameProject("project-app", "Renamed")
    rig.pass(600)
    assertEquals(ToolResult.Stale, before.await())
    val changed = assertNotNull(rig.core.facts.value[env])
    assertTrue(changed.projects.any { it.title == "Renamed" })
    assertEquals(listOf(model), changed.favorites)
    rig.world.favorites = JsonArray(emptyList())
    assertEquals(emptyList(), tools.config().value().facts.favorites)
    assertEquals(emptyList(), rig.core.facts.value[env]?.favorites)
    rig.assertQuiet()
  }

  @Test
  fun anOlderHitUsesConfirmedDetailAndLosesAccessOnRemoval() = runTest {
    val rig = CoreRig(this)
    val ref = rig.ref(1)
    rig.world.elsewhere(ref.threadId.value, "thread.settle")
    rig.world.olderBefore = "2026-12-15T00:00:00.000Z"
    rig.start()
    rig.pair()
    rig.pass()
    val tools = rig.core.tools(ref.environmentId)
    val shell = assertNotNull(rig.core.shell(ref.environmentId))
    val before = shell.value
    assertNull(before.state?.threads?.get(ref.threadId.value))
    assertEquals(ref.threadId, tools.searchThreads("Fix scroll").value().threads.single().id)
    assertSame(before, shell.value)
    assertNull(tools.workspace(ref.threadId))
    val handle = rig.core.thread(ref)
    rig.pass()
    val workspace = assertNotNull(tools.workspace(ref.threadId))
    tools.checkpoints(workspace).value()
    tools.preview(workspace, DiffKind.WorkingTree).value()
    assertNull(shell.value.state?.threads?.get(ref.threadId.value))
    rig.world.removeFromShell(ref.threadId.value)
    rig.pass()
    assertNull(tools.workspace(ref.threadId))
    assertEquals(ToolResult.Stale, tools.checkpoints(workspace))
    handle.close()
    rig.assertQuiet()
  }

  @Test
  fun eitherArchiveStreamInvalidatesTheWorkspaceImmediately() = runTest {
    val rig = paired()
    for (index in 1..2) {
      val ref = rig.ref(index)
      val handle = rig.core.thread(ref)
      rig.pass()
      val tools = rig.core.tools(ref.environmentId)
      val workspace = assertNotNull(tools.workspace(ref.threadId))
      if (index == 1) rig.world.archiveDetail(ref.threadId.value) else rig.world.elsewhere(ref.threadId.value, "thread.archive")
      rig.pass()
      assertNull(tools.workspace(ref.threadId))
      assertEquals(ToolResult.Stale, tools.preview(workspace, DiffKind.WorkingTree))
      handle.close()
    }
    assertTrue(rig.host.requestsFor("review.getDiffPreview").isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun threadDeletionRevokesTheWorkspaceBeforeTheShellRemovesItsRow() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val handle = rig.core.thread(ref)
    rig.pass()
    val tools = rig.core.tools(ref.environmentId)
    val workspace = assertNotNull(tools.workspace(ref.threadId))
    val detail = assertNotNull((rig.core as Registry).engines.single().threadView(ref.threadId))
    rig.world.deleteThread(ref.threadId.value)
    rig.pass()
    assertEquals(Freshness.Deleted, detail.value.freshness)
    assertNull(detail.value.confirmedSession)
    assertNotNull(rig.core.shell(ref.environmentId)?.value?.state?.threads?.get(ref.threadId.value))
    assertNull(tools.workspace(ref.threadId))
    val writes = mutableListOf<String>()
    rig.host.onClientWrite = { writes += it }
    assertEquals(ToolResult.Stale, tools.preview(workspace, DiffKind.WorkingTree))
    assertEquals(ToolResult.Stale, tools.checkpoints(workspace))
    assertEquals(ToolResult.Stale, tools.turnDiff(workspace, 1))
    assertEquals(ToolResult.Stale, tools.turnDiff(workspace, 2))
    assertTrue(writes.isEmpty())
    handle.close()
    rig.assertQuiet()
  }

  @Test
  fun modelChangesReachBothStreamsAndCacheWithoutSendingMessages() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val handle = rig.core.thread(ref)
    rig.pass()
    val tools = rig.core.tools(ref.environmentId)
    val shell = assertNotNull(rig.core.shell(ref.environmentId))
    assertNotNull(tools.identity)
    assertSame(tools.identity, shell.value.confirmedSession)
    assertSame(tools.identity, handle.model.value.confirmedSession)
    assertSame(tools.identity, rig.core.facts.value[ref.environmentId]?.confirmedSession)
    val pick = ModelSelection("codex", "gpt-5.3", decodeOptions("""{"fast":false,"reasoningEffort":"high"}"""))
    tools.setModel(ref.threadId, pick).value()
    tools.setRuntime(ref.threadId, RuntimeMode.ApprovalRequired).value()
    rig.pass()
    assertEquals(pick, handle.model.value.header.selection)
    assertEquals(RuntimeMode.ApprovalRequired, handle.model.value.header.runtime)
    val list = ModelBlobs.shell.decode(ModelBlobs.shell.encode(assertNotNull(shell.value.state)))
    assertEquals(pick.options, list.threads[ref.threadId.value]?.options)
    assertEquals(listOf("thread.model-selection.set", "thread.runtime-mode.set"), rig.sent())
    val engine = (rig.core as Registry).engines.single()
    val state = assertNotNull(engine.threadView(ref.threadId)?.value?.state)
    assertEquals(pick.options, ModelBlobs.thread.decode(ModelBlobs.thread.encode(state)).meta.options)
    engine.permissions.learn(listOf("orchestration:read"))
    assertEquals(ToolResult.Denied, tools.setModel(ref.threadId, pick))
    assertEquals(ToolResult.Denied, tools.setFavorite(ModelFavorite("codex", "gpt-5.4"), true))
    assertEquals(ToolResult.Denied, tools.preview(assertNotNull(tools.workspace(ref.threadId)), DiffKind.WorkingTree))
    assertEquals(2, rig.sent().size)
    assertTrue(rig.host.requestsFor("review.getDiffPreview").isEmpty())
    handle.close()
    rig.assertQuiet()
  }

  @Test
  fun optionalCallsAreBoundedToTheConfirmedWorkspaceAndDoNotMoveTheShell() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val handle = rig.core.thread(ref)
    rig.pass()
    val tools = rig.core.tools(ref.environmentId)
    val workspace = assertNotNull(tools.workspace(ref.threadId))
    val shell = assertNotNull(rig.core.shell(ref.environmentId))
    val before = shell.value
    val details = tools.details(ref.threadId).value()
    assertNull(details.context)
    assertSame(details, tools.details(ref.threadId).value())
    assertTrue(tools.checkpoints(workspace).value().checkpoints.isEmpty())
    assertEquals(0, tools.turnDiff(workspace, 1).value().fromTurnCount)
    assertEquals(2, tools.turnDiff(workspace, 3).value().fromTurnCount)
    assertEquals(ToolResult.Stale, tools.preview(workspace.copy(root = "/another"), DiffKind.WorkingTree))
    val source = tools.preview(workspace, DiffKind.BranchRange).value().sources.single()
    assertTrue(source.patchesDeferred)
    assertTrue(tools.preview(workspace, source.kind, source.files.single(), source.baseRef).value().sources.single().diff.isNotEmpty())
    val file = rig.host.requestsFor("review.getDiffPreview").last().payload
    assertNull(file["metadataOnly"])
    assertEquals(workspace.root, file.string("cwd"))
    val matches = tools.searchThreads("  composer  ", environmentLabel = "Home").value()
    assertTrue(matches.threads.isNotEmpty())
    assertNotNull(matches.matches.first().messageId)
    assertSame(before, shell.value)
    val resources = tools.resources().value()
    assertEquals(0.375, resources.cpuUtilization)
    assertSame(resources, tools.resources().value())
    assertEquals(1, rig.host.requestsFor("server.getHostResources").size)
    rig.world.legacyTools = true
    assertTrue(tools.resources(refresh = true).value().disks.isEmpty())
    assertNull(tools.searchThreads("composer").value().matches.first().messageId)
    rig.host.onCall("review.getDiffPreview") {
      Reply.Success(Json.parseToJsonElement("""{"cwd":"${workspace.root}","generatedAt":"2026-12-15T08:00:00.000Z","sources":[{"id":"w","kind":"working-tree","title":"Changes","baseRef":null,"headRef":null,"diff":"","diffHash":"hash","truncated":false}]}"""))
    }
    assertTrue(tools.preview(workspace, DiffKind.BranchRange).value().sources.isEmpty())
    rig.host.unsupported = setOf("server.getHostResources")
    assertEquals(ToolResult.Unsupported, tools.resources(refresh = true))
    assertNull(tools.cachedResources())
    rig.host.denied = setOf("orchestration.getThreadProjection")
    assertEquals(ToolResult.Denied, tools.details(ref.threadId, refresh = true))
    assertEquals(ToolResult.Denied, tools.details(ref.threadId))
    rig.host.onCall("orchestration.getTurnDiff") { Reply.Success(JsonObject(it.payload + mapOf("threadId" to JsonPrimitive("foreign"), "diff" to JsonPrimitive("")))) }
    assertEquals(ToolResult.Malformed, tools.turnDiff(workspace, 2))
    handle.close()
    rig.assertQuiet()
  }

  @Test
  fun aNewFolderOrSearchSupersedesOnlyItsOwnRead() = runTest {
    val rig = paired()
    val tools = rig.core.tools(rig.ref(1).environmentId)
    val tag = "server.getProviderRuntimeModeLimits"
    rig.host.onCall(tag) {
      if (it.payload.string("cwd") == "/first") Reply.Silent
      else Reply.Success(kotlinx.serialization.json.Json.parseToJsonElement("""{"limits":[{"mode":"full-access","reason":"managed-settings"}]}"""))
    }
    rig.host.onCall("orchestration.searchThreads") { Reply.Silent }
    val first = async { tools.runtimeLimits("codex", "/first") }
    val search = async { tools.searchThreads("first") }
    rig.settle()
    assertEquals("managed-settings", tools.runtimeLimits("codex", "/second").value().single().reason)
    assertEquals(ToolResult.Stale, first.await())
    assertEquals("managed-settings", tools.runtimeLimits("codex", "/second").value().single().reason)
    assertEquals(2, rig.host.requestsFor(tag).size)
    assertFalse(search.isCompleted)
    rig.host.unsupported = setOf("orchestration.searchThreads")
    assertEquals(ToolResult.Unsupported, tools.searchThreads("second"))
    assertEquals(ToolResult.Stale, search.await())
    rig.assertQuiet()
  }

  @Test
  fun dismissalBackgroundReconnectAndForgetEndOutstandingReads() = runTest {
    val rig = paired()
    val env = rig.ref(1).environmentId
    rig.host.onCall("server.getHostResources") { Reply.Silent }
    suspend fun verify(end: suspend (HostTools) -> Unit) {
      val tools = rig.core.tools(env)
      val pending = async { tools.resources() }
      rig.settle()
      assertFalse(pending.isCompleted)
      end(tools)
      assertEquals(ToolResult.Stale, pending.await())
      assertEquals(ToolResult.Stale, tools.resources())
    }
    verify { it.close() }
    verify { rig.core.lifecycle(AppLifecycle.Background) }
    rig.core.lifecycle(AppLifecycle.Foreground)
    rig.pass()
    verify { rig.host.killAll() }
    rig.settle()
    assertFalse(assertNotNull(rig.core.facts.value[env]).live)
    rig.pass(30_000)
    verify { rig.core.forget(env) }
    assertEquals(ToolResult.Disconnected, rig.core.tools(env).resources())
    rig.assertQuiet()
  }

  @Test
  fun meteredLinkSuppressesBackgroundWarmupAndCheckpointsOmitFiles() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    rig.host.onCall("pullRequests.list") { Reply.Success(Json.parseToJsonElement(listJson)) }
    rig.core.metered(true)
    assertTrue(rig.core.conserveData.value)
    rig.core.warmHostSnapshots()
    rig.pass(500)
    assertTrue(rig.host.requestsFor("server.getHostResources").isEmpty())
    assertTrue(rig.host.requestsFor("pullRequests.list").isEmpty())
    assertTrue(rig.host.requestsFor("issues.list").isEmpty())
    assertTrue(rig.host.requestsFor("scheduledTasks.list").isEmpty())
    val tools = rig.core.tools(ref.environmentId)
    val workspace = assertNotNull(tools.workspace(ref.threadId))
    assertTrue(tools.checkpoints(workspace).value().checkpoints.isEmpty())
    val projectionAsk = rig.host.requestsFor("orchestration.getThreadProjection").single()
    assertEquals(JsonPrimitive(true), projectionAsk.payload["omitCheckpointFiles"])
    tools.close()
    rig.assertQuiet()
  }
}
