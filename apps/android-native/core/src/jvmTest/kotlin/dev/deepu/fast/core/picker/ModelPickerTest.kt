package dev.deepu.fast.core.picker

import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.facts.*
import dev.deepu.fast.core.fakehost.CommandLedger
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.runtime.NetworkEvent
import dev.deepu.fast.core.runtime.paired
import kotlin.test.*
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

class ModelPickerTest {
  @Test
  fun onlyTheSelectedInstancesChoicesSurviveAnEffortChange() = runTest {
    val rig = paired()
    val facts = rig.core.facts.value.getValue(rig.ref(1).environmentId)
    val provider = facts.providers.first()
    val effort = OptionDescriptor("custom", "Thinking", OptionType.Select, "reasoning", OptionValue.Text("low"),
      listOf(OptionChoice("low", "Quick", true), OptionChoice("high", "Deep", false)))
    val flag = OptionDescriptor("fast", "Speed", OptionType.Boolean, null, null, emptyList())
    val model = provider.models.first().copy(aliases = listOf("saved"), descriptors = listOf(flag, effort))
    val other = provider.copy(instanceId = "second", models = listOf(model))
    val pick = ModelPick(other.instanceId, "saved", decodeOptions("""{"fast":false,"obsolete":"old"}"""))
    assertEquals("Quick", pick.effortLabel(model))
    assertEquals(pick, pick.withEffort(model, "max"))
    val updated = pick.withEffort(model, "high")
    assertEquals("Deep", updated.effortLabel(model))
    assertEquals(decodeOptions("""{"fast":false,"custom":"high"}"""), updated.options)
    assertNull(provider.pick(model, updated).options)
    val catalog = facts.copy(providers = listOf(provider, other), favorites = listOf(ModelFavorite("second", "saved")))
    assertEquals(setOf(ModelFavorite("second", model.slug)), catalog.favoriteRows())
    assertEquals(listOf(RuntimeMode.ApprovalRequired), runtimeChoices(other.copy(runtimeModes = RuntimeMode.entries), RuntimeMode.Auto,
      listOf(RuntimeLimit(RuntimeMode.AutoAcceptEdits, "blocked"), RuntimeLimit(RuntimeMode.Auto, "blocked"))))
    rig.assertQuiet()
  }

  @Test
  fun twoReceiptsSetTheNextTurnAndAStaleDesktopSelectionCannotOverwriteIt() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val handle = rig.core.thread(ref)
    rig.pass()
    val tools = rig.core.tools(ref.environmentId)
    val root = assertNotNull(tools.workspace(ref.threadId)).root
    val before = handle.model.value.settings()
    val after = RunSettings(ModelPick("codex", "gpt-5.3", decodeOptions("""{"effort":"high"}""")), RuntimeMode.ApprovalRequired)
    val first = async { rig.core.switchModel(tools, ref, handle.model, root, before, after) }
    val second = async { rig.core.switchModel(tools, ref, handle.model, root, before, after) }
    assertEquals(SwitchIssue.Busy, second.await().issue)
    assertNull(first.await().issue)
    assertFalse(switchingNow(ref))
    assertEquals(after, handle.model.value.settings())
    assertEquals(SwitchIssue.Changed, rig.core.switchModel(tools, ref, handle.model, root, before, after).issue)
    assertEquals(listOf("thread.model-selection.set", "thread.runtime-mode.set"), rig.sent())
    assertEquals(2, rig.world.ledger.committed.values.map { it.string("commandId") }.distinct().size)
    assertNotNull(handle.send("Next turn", handle.model.value.composer))
    rig.pass()
    assertEquals(after, handle.model.value.settings())
    assertEquals(listOf("Next turn"), rig.world.ledger.texts())
    tools.close()
    handle.close()
    rig.assertQuiet()
  }

  @Test
  fun aRunningProviderIsNotStoppedOrReplaced() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    rig.world.work(ref.threadId.value)
    val handle = rig.core.thread(ref)
    rig.pass()
    val tools = rig.core.tools(ref.environmentId)
    val root = assertNotNull(tools.workspace(ref.threadId)).root
    val before = handle.model.value.settings()
    val run = assertNotNull(handle.model.value.stop).run
    val target = before.copy(model = ModelPick("second", "gpt-5.4"))
    assertEquals(SwitchIssue.Busy, rig.core.switchModel(tools, ref, handle.model, root, before, target).issue)
    assertEquals(run, handle.model.value.stop?.run)
    assertEquals(before, handle.model.value.settings())
    assertTrue(rig.sent().isEmpty())
    tools.close()
    handle.close()
    rig.assertQuiet()
  }

  @Test
  fun aLostSecondCommandHoldsSendsUntilTheNewSessionConfirmsTheThread() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val handle = rig.core.thread(ref)
    rig.pass()
    val tools = rig.core.tools(ref.environmentId)
    val root = assertNotNull(tools.workspace(ref.threadId)).root
    val before = handle.model.value.settings()
    val target = RunSettings(ModelPick("codex", "gpt-5.3"), RuntimeMode.ApprovalRequired)
    rig.host.onClientWrite = { frame ->
      if ("thread.runtime-mode.set" in frame) rig.host.onCall(CommandLedger.DISPATCH) { Reply.Silent }
    }
    val watch = backgroundScope.launch { rig.core.watchSwitch(ref, handle.model) }
    val change = async { rig.core.switchModel(tools, ref, handle.model, root, before, target) }
    rig.pass()
    assertTrue(switchingNow(ref))
    assertEquals(before.copy(model = target.model), handle.model.value.settings())
    rig.offline()
    assertTrue(change.await().modelApplied)
    assertTrue(switchingNow(ref))
    rig.host.refuseUpgrades = null
    rig.core.network(NetworkEvent.Available)
    rig.pass(30_000)
    assertFalse(switchingNow(ref))
    assertEquals(before.copy(model = target.model), handle.model.value.settings())
    assertEquals(listOf("thread.model-selection.set"), rig.sent())
    watch.cancel()
    tools.close()
    handle.close()
    rig.assertQuiet()
  }

  @Test
  fun aCompetingDesktopEditBetweenReceiptsStopsTheSecondCommand() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val handle = rig.core.thread(ref)
    rig.pass()
    val tools = rig.core.tools(ref.environmentId)
    val root = assertNotNull(tools.workspace(ref.threadId)).root
    val before = handle.model.value.settings()
    val target = RunSettings(ModelPick("codex", "gpt-5.3"), RuntimeMode.ApprovalRequired)
    rig.host.faults.delay(500) { it.tag == "Exit" && it.text.contains("\"sequence\"") }
    val change = async { rig.core.switchModel(tools, ref, handle.model, root, before, target) }
    rig.pass()
    assertTrue(switchingNow(ref))
    val desktop = ModelPick("codex", "gpt-5.4", decodeOptions("""{"effort":"low"}"""))
    tools.setModel(ref.threadId, desktop.selection())
    assertEquals(SwitchIssue.Changed, change.await().issue)
    assertEquals(before.copy(model = desktop), handle.model.value.settings())
    assertFalse(switchingNow(ref))
    assertEquals(listOf("thread.model-selection.set", "thread.model-selection.set"), rig.sent())
    tools.close()
    handle.close()
    rig.assertQuiet()
  }

  @Test
  fun aRefusedSecondCommandLeavesTheModelConfirmedAndDoesNotRollbackOrStop() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val handle = rig.core.thread(ref)
    rig.pass()
    val tools = rig.core.tools(ref.environmentId)
    val root = assertNotNull(tools.workspace(ref.threadId)).root
    val before = handle.model.value.settings()
    val target = RunSettings(ModelPick("codex", "gpt-5.3"), RuntimeMode.ApprovalRequired)
    rig.host.onClientWrite = { frame ->
      if ("thread.runtime-mode.set" in frame) rig.host.onCall(CommandLedger.DISPATCH) { CommandLedger.refusal(it) }
    }
    val result = rig.core.switchModel(tools, ref, handle.model, root, before, target)
    assertTrue(result.modelApplied)
    assertEquals(SwitchIssue.Refused, result.issue)
    assertEquals(before.copy(model = target.model), handle.model.value.settings())
    assertFalse(switchingNow(ref))
    assertEquals(listOf("thread.model-selection.set"), rig.sent())
    tools.close()
    handle.close()
    rig.assertQuiet()
  }
}
