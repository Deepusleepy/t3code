package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.facts.ModelFavorite
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.string
import kotlin.test.*
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class HostToolsTest {
  private fun <T> ToolResult<T>.value() = assertIs<ToolResult.Ok<T>>(this).value

  @Test
  fun configIsSharedOnlyInFlightAndSettingsAreVerified() = runTest {
    val rig = paired()
    val env = rig.ref(1).environmentId
    val first = rig.core.tools(env)
    val second = rig.core.tools(env)
    val tag = "server.getConfig"
    assertTrue(rig.host.requestsFor(tag).isEmpty())
    val a = async { first.config() }
    val b = async { second.config() }
    assertEquals(a.await().value(), b.await().value())
    assertEquals(1, rig.host.requestsFor(tag).size)
    val favorite = ModelFavorite("codex", "gpt-5.4")
    assertEquals(listOf(favorite), second.setFavorite(favorite, true, emptyList()).value())
    assertEquals(listOf(favorite), first.config().value().facts.favorites)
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
    assertNull(tools.details(ref.threadId).value().context)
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
    assertEquals(0.375, tools.resources().value().cpuUtilization)
    rig.world.legacyTools = true
    assertTrue(tools.resources().value().disks.isEmpty())
    assertNull(tools.searchThreads("composer").value().matches.first().messageId)
    rig.host.unsupported = setOf("server.getHostResources")
    assertEquals(ToolResult.Unsupported, tools.resources())
    rig.host.denied = setOf("orchestration.getThreadProjection")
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
}
