package dev.deepu.fast.core.picker

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.PreparedImage
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.facts.*
import dev.deepu.fast.core.fakehost.CommandLedger
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.FileBlobs
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.outbox.DispatchGate
import dev.deepu.fast.core.outbox.GateAnswer
import dev.deepu.fast.core.outbox.MessageCommand
import dev.deepu.fast.core.outbox.Outbox
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.TempStorage
import dev.deepu.fast.core.persist.pair
import dev.deepu.fast.core.runtime.CoreRig
import dev.deepu.fast.core.runtime.NetworkEvent
import dev.deepu.fast.core.runtime.ThreadHandle
import dev.deepu.fast.core.runtime.paired
import java.io.File
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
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
  fun piThinkingSurvivesClosingThePickerWithNoInventedLevels() = runTest {
    val rig = paired()
    val provider = rig.core.facts.value.getValue(rig.ref(1).environmentId).providers.first()
    val thinking = OptionDescriptor("thinking", "Thinking", OptionType.Select, null, null, listOf(OptionChoice("high", "High", false)))
    val row = provider.models.first().copy(descriptors = listOf(thinking))
    val selected = ModelPick("pi", row.slug).withEffort(row, "high")
    val restored = selected.copy(options = decodeOptions(selected.options?.encodeOptions()))
    assertEquals("high", restored.effortLabel(null))
    assertEquals("High", restored.effortLabel(row))
    assertEquals(restored, restored.withEffort(row, "low"))
  }

  @Test
  fun theReceiptIsVisibleAtTheInstantTheDraftReleasesItsReservation() = runTest {
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    val grant = storage.hold(storage.pair("host").owner)
    val outbox = Outbox.open(grant, storage.user, backgroundScope, { 0L }, { throw it }, DispatchGate { _, _ -> GateAnswer.Go })
    try {
      val operation = OperationId(outbox.freshId())
      val command = MessageCommand(ThreadId("thread"), "message", emptyList(), SendMode.Auto)
      val visible = CompletableDeferred<Boolean>()
      val submission = outbox.send(operation, outbox.freshId(), command, 1)
      submission.invokeOnCompletion { visible.complete(operation in outbox.receipts.value) }
      submission.await()
      assertTrue(visible.await())
    } finally {
      outbox.close()
      storage.close()
    }
  }

  @Test
  fun anImageReservationAndItsUploadAndReceiptExcludeASwitchInBothDirections() = runTest {
    val rig = CoreRig(this)
    val own = File(rig.temp.dir, "images").apply { mkdirs() }
    rig.blobs = FileBlobs({ rig.world.attachments.transport }, own, File(rig.temp.dir, "cache"), io = StandardTestDispatcher(testScheduler))
    rig.start()
    rig.pair()
    rig.pass()
    val ref = rig.ref(1)
    val handle = rig.core.thread(ref)
    rig.pass()
    val tools = rig.core.tools(ref.environmentId)
    val root = assertNotNull(tools.workspace(ref.threadId)).root
    val before = handle.model.value.settings()
    val target = RunSettings(ModelPick("codex", "gpt-5.3"), RuntimeMode.ApprovalRequired)
    suspend fun apply() = rig.core.switchModel(tools, handle, root, before, target)
    val file = File(own, "photo.png").apply { writeBytes(ByteArray(128)) }
    val thumb = File(own, "thumb").apply { writeBytes(ByteArray(16)) }
    handle.attach(listOf(ImageSource { PreparedImage(file.path, thumb.path, file.name, "image/png", 128, 4, 4) }))
    rig.pass()
    val images = handle.images.value.images
    assertEquals(1, images.size)
    rig.host.faults.delay(750) { it.tag == "Exit" && "attachmentId" in it.text }
    rig.host.faults.delay(1_000) { it.tag == "Exit" && "\"sequence\"" in it.text }
    rig.host.faults.delay(1_000) { it.tag == "Chunk" && "\"kind\":\"event\"" in it.text }
    val output = rig.host.sent.size
    assertNotNull(handle.send("photo", handle.model.value.composer, images))
    assertEquals(SwitchIssue.Outgoing, apply().issue)
    rig.pass()
    assertTrue(rig.world.attachments.posts.isEmpty())
    assertEquals(SwitchIssue.Outgoing, apply().issue)
    rig.pass(800)
    assertEquals(1, rig.world.attachments.posts.size)
    assertEquals(SwitchIssue.Outgoing, apply().issue)
    val frames = rig.host.sent.drop(output).map { it.text }
    assertTrue(frames.any { "run.created" in it && "\"model\":\"gpt-5.4\"" in it })
    assertTrue(frames.any { "thread.updated" in it && "\"runtimeMode\":\"full-access\"" in it })
    assertTrue(rig.sent().none { it?.endsWith(".set") == true })
    rig.pass(2_500)
    val change = async { apply() }
    rig.pass()
    assertTrue(switchingNow(ref))
    assertNull(handle.send("conflict", handle.model.value.composer))
    rig.pass(3_000)
    assertNull(change.await().issue)
    assertEquals(listOf("photo"), rig.world.ledger.texts())
    tools.close()
    handle.close()
    rig.assertQuiet()
  }

  @Test
  fun aDesktopWinnerKeepsSendsBlockedUntilDetailCatchesUpEvenAfterTimeout() = runTest {
    for (late in listOf(false, true)) {
      val rig = paired()
      val ref = rig.ref(1)
      val handle = rig.core.thread(ref)
      rig.pass()
      val tools = rig.core.tools(ref.environmentId)
      val root = assertNotNull(tools.workspace(ref.threadId)).root
      val before = handle.model.value.settings()
      val target = RunSettings(ModelPick("codex", "gpt-5.3"), RuntimeMode.ApprovalRequired)
      val winner = ModelPick("codex", "gpt-5.4", decodeOptions("""{"effort":"low"}"""))
      rig.host.faults.delay(400) { it.tag == "Exit" && "\"sequence\"" in it.text }
      val detail = MutableStateFlow(handle.model.value)
      val delayed = object : ThreadHandle by handle {
        override val model = detail
      }
      val watch = backgroundScope.launch { rig.core.watchSwitch(ref, detail) }
      val change = async { rig.core.switchModel(tools, delayed, root, before, target) }
      rig.pass()
      tools.setModel(ref.threadId, winner.selection())
      rig.pass()
      assertEquals(before, detail.value.settings())
      assertEquals(winner.options, rig.core.shell(ref.environmentId)!!.value.state!!.threads[ref.threadId.value]!!.options)
      assertTrue(switchingNow(ref))
      assertNull(handle.send("stale", handle.model.value.composer))
      if (late) {
        assertEquals(SwitchIssue.Unconfirmed, change.await().issue)
        assertTrue(switchingNow(ref))
      }
      detail.value = handle.model.value
      rig.pass()
      if (!late) assertEquals(SwitchIssue.Changed, change.await().issue)
      assertFalse(switchingNow(ref))
      assertEquals(before.copy(model = winner), handle.model.value.settings())
      assertEquals(listOf("thread.model-selection.set", "thread.model-selection.set"), rig.sent())
      watch.cancel()
      tools.close()
      handle.close()
      rig.assertQuiet()
    }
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
    val first = async { rig.core.switchModel(tools, handle, root, before, after) }
    val second = async { rig.core.switchModel(tools, handle, root, before, after) }
    assertEquals(SwitchIssue.Busy, second.await().issue)
    assertNull(first.await().issue)
    assertFalse(switchingNow(ref))
    assertEquals(after, handle.model.value.settings())
    assertEquals(SwitchIssue.Changed, rig.core.switchModel(tools, handle, root, before, after).issue)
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
    assertEquals(SwitchIssue.Busy, rig.core.switchModel(tools, handle, root, before, target).issue)
    assertEquals(run, handle.model.value.stop?.run)
    assertEquals(before, handle.model.value.settings())
    assertTrue(rig.sent().isEmpty())
    tools.close()
    handle.close()
    rig.assertQuiet()
  }

  @Test
  fun forgettingAHostClearsAnUnconfirmedSwitchEvenWhenTheComposerReopensLater() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val handle = rig.core.thread(ref)
    rig.pass()
    val tools = rig.core.tools(ref.environmentId)
    val root = assertNotNull(tools.workspace(ref.threadId)).root
    val before = handle.model.value.settings()
    rig.host.onCall(CommandLedger.DISPATCH) { Reply.Silent }
    val change = async { rig.core.switchModel(tools, handle, root, before, before.copy(runtime = RuntimeMode.ApprovalRequired)) }
    rig.pass()
    rig.offline()
    assertNotNull(change.await().issue)
    assertTrue(switchingNow(ref))
    rig.core.forget(ref.environmentId)
    val watch = backgroundScope.launch { rig.core.watchSwitch(ref, handle.model) }
    rig.pass()
    assertFalse(switchingNow(ref))
    watch.cancel()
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
    val change = async { rig.core.switchModel(tools, handle, root, before, target) }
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
  fun aDesktopEditAfterPreflightCannotInheritFullAccessAtDispatch() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val handle = rig.core.thread(ref)
    rig.pass()
    val tools = rig.core.tools(ref.environmentId)
    val root = assertNotNull(tools.workspace(ref.threadId)).root
    tools.setRuntime(ref.threadId, RuntimeMode.ApprovalRequired)
    rig.pass()
    val before = handle.model.value.settings()
    assertEquals(RuntimeMode.ApprovalRequired, before.runtime)
    val target = RunSettings(ModelPick("codex", "gpt-5.3"), RuntimeMode.FullAccess)
    val winner = ModelPick("codex", "gpt-5.4", decodeOptions("""{"effort":"low"}"""))
    val detail = MutableStateFlow(handle.model.value)
    val delayed = object : ThreadHandle by handle {
      override val model = detail
    }
    val writes = mutableListOf<String>()
    rig.host.onClientWrite = { writes += it }
    val watch = backgroundScope.launch { rig.core.watchSwitch(ref, detail) }
    val change = async { rig.core.switchModel(tools, delayed, root, before, target) }
    rig.pass()
    assertEquals(before.copy(model = target.model), handle.model.value.settings())

    rig.decode.holding = true
    detail.value = handle.model.value
    rig.settle()
    rig.decode.holding = false
    assertFalse(change.isCompleted)
    tools.setModel(ref.threadId, winner.selection())
    rig.pass()
    val row = rig.core.shell(ref.environmentId)!!.value.state!!.threads[ref.threadId.value]!!
    assertEquals(winner.options, row.options)
    assertEquals(RuntimeMode.ApprovalRequired, row.runtimeMode)
    assertEquals(before.copy(model = target.model), detail.value.settings())

    rig.decode.runNext()
    rig.pass()
    assertTrue(writes.none { "thread.runtime-mode.set" in it })
    assertEquals(SwitchIssue.Changed, change.await().issue)
    assertTrue(switchingNow(ref))
    assertNull(handle.send("stale", handle.model.value.composer))
    detail.value = handle.model.value
    rig.pass()
    assertEquals(before.copy(model = winner), detail.value.settings())
    assertFalse(switchingNow(ref))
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
    val change = async { rig.core.switchModel(tools, handle, root, before, target) }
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
    val result = rig.core.switchModel(tools, handle, root, before, target)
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
