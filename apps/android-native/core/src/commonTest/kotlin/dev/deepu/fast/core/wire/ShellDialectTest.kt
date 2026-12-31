package dev.deepu.fast.core.wire

import dev.deepu.fast.core.domain.InteractionMode
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ShellLocation
import dev.deepu.fast.core.domain.ShellStreamValue
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.decodeOptions
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.replacing
import dev.deepu.fast.core.testing.shellValues
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray

class ShellDialectTest {
  private fun decode(name: String): ShellStreamValue = ShellStreamCodec().decode(Golden.wire(name))

  @Test
  fun everyLosslessFormDecodesToTheSameList() {
    val plain = assertIs<ShellStreamValue.Snapshot>(decode("dialect/shell-plain"))
    for (form in listOf("compact", "ids", "all")) assertEquals(plain, decode("dialect/shell-$form"), form)
    assertEquals(Seq(50), plain.sequence)
    assertEquals(listOf("t1", "t2", "t3"), plain.threads.toMap().keys.toList())
    assertEquals(listOf("p1", "p2"), plain.projects.toMap().keys.toList())
    assertEquals(mapOf("p1" to 3, "p2" to 1), plain.olderSettled!!.countsByProject)
  }

  @Test
  fun theArchivedListReadsEveryFormTheHostSends() {
    val plain = ShellStreamCodec().decodeArchived(Golden.wire("dialect/archived-plain"))
    for (form in listOf("compact", "ids", "all")) assertEquals(plain, ShellStreamCodec().decodeArchived(Golden.wire("dialect/archived-$form")), form)
    assertEquals(listOf("Archived", "Archived later"), plain.threads.toMap().values.map { it.title })
    assertTrue(plain.threads.toMap().values.all { it.archivedAt.isPresent })
    assertEquals(listOf("p1"), plain.projects.toMap().keys.toList())
  }

  @Test
  fun compactRowsGetTheirDefaultsAndDerivedFieldsBack() {
    val compact = assertIs<ShellStreamValue.Snapshot>(decode("dialect/shell-all"))
    val settled = compact.threads["t3"]!!
    assertEquals(RuntimeMode.FullAccess, settled.runtimeMode)
    assertEquals(InteractionMode.Default, settled.interactionMode)
    assertEquals(RunStatus.Idle, settled.status)
    assertEquals("codex", settled.providerInstanceId)
    assertEquals(settled.settledAt, settled.updatedAt)
    assertEquals("t3", settled.lineage.root.value)
    assertNull(settled.group)
    val waiting = compact.threads["t2"]!!
    assertEquals("t1", waiting.lineage.parent!!.value)
    assertEquals(waiting.createdAt, waiting.updatedAt)
    assertEquals("feature/scroll", waiting.branch)
    assertEquals(compact.projects["p1"]!!.createdAt, compact.projects["p1"]!!.updatedAt)
  }

  @Test
  fun shellRowPermissionModeIsTheCompactDefaultOrUnknownButNeverAGuess() {
    val compact = Golden.json("dialect/shell-thread-updated-compact")
    assertEquals(RuntimeMode.FullAccess, assertIs<ShellStreamValue.ThreadUpdated>(ShellStreamCodec().decode(compact.toString())).thread.runtimeMode)
    val future = compact.replacing("thread", "runtimeMode", value = "future-mode")
    assertEquals(RuntimeMode.Unknown, assertIs<ShellStreamValue.ThreadUpdated>(ShellStreamCodec().decode(future.toString())).thread.runtimeMode)
    val plain = Golden.json("dialect/shell-thread-updated-plain")
    assertFailsWith<WireFault> { ShellStreamCodec().decode(plain.replacing("thread", "runtimeMode", value = null).toString()) }
  }

  @Test
  fun compactRowUpdatesEqualTheirPlainForm() {
    assertEquals(decode("dialect/shell-thread-updated-plain"), decode("dialect/shell-thread-updated-compact"))
    assertEquals(decode("dialect/shell-project-updated-plain"), decode("dialect/shell-project-updated-compact"))
  }

  @Test
  fun everyShellFixtureDecodesToItsKind() {
    assertIs<ShellStreamValue.Snapshot>(shellValues("shell/snapshot").single())
    assertEquals(listOf("/work/app"), assertIs<ShellStreamValue.IdentityRefresh>(shellValues("shell/refresh-only").single()).roots)
    assertIs<ShellStreamValue.ProjectUpdated>(shellValues("shell/project-updated").single())
    assertEquals(ShellLocation.Active, assertIs<ShellStreamValue.ThreadUpdated>(shellValues("shell/thread-updated").single()).location)
    assertEquals(ShellLocation.Archive, assertIs<ShellStreamValue.ThreadUpdated>(shellValues("shell/thread-archived-move").single()).location)
    assertEquals(Seq(44), assertIs<ShellStreamValue.Cursor>(shellValues("shell/cursor").single()).sequence)
    assertEquals("t1", assertIs<ShellStreamValue.ThreadRemoved>(shellValues("shell/thread-removed").single()).threadId.value)
    assertEquals("p1", assertIs<ShellStreamValue.ProjectRemoved>(shellValues("shell/project-removed").single()).projectId.value)
    assertEquals(Seq(47), assertIs<ShellStreamValue.Synchronized>(shellValues("shell/synchronized-through").single()).through)
    assertFalse(assertIs<ShellStreamValue.Synchronized>(shellValues("shell/synchronized").single()).through.isKnown)
    assertEquals(ShellStreamValue.SnapshotRequired, shellValues("shell/snapshot-required").single())
    assertEquals(2, shellValues("shell/empty-baseline").size)
    assertEquals(3, assertIs<ShellStreamValue.Snapshot>(shellValues("shell/two-projects-same-titles").first()).threads.size)
  }

  @Test
  fun humanSendIsIndependentOfUserRoleAndPreservesMissingAndExplicitNull() {
    val base = assertIs<ShellStreamValue.Snapshot>(decode("dialect/shell-all")).threads["t3"]!!
    fun patch(fields: String) = assertIs<ShellStreamValue.ThreadPatched>(
      ShellStreamCodec().decode("""{"kind":"thread.patched","location":"active","threadId":"t3","sequence":51,"patch":{$fields}}""")
    ).patch
    val row = base.copy(latestUserAuthoredMessageAt = null)
    assertNull(patch(""""latestUserMessageAt":null""").applyTo(row).latestUserAuthoredMessageAt)
    val sent = patch(""""latestUserAuthoredMessageAt":"2026-12-15T00:00:00.000Z","pullRequests":[{"number":1}]""").applyTo(row)
    assertTrue(sent.latestUserAuthoredMessageAt!!.isPresent)
    assertEquals("""[{"number":1}]""", sent.pullRequests)
    assertEquals(sent.latestUserAuthoredMessageAt, patch(""""title":"Another title"""").applyTo(sent).latestUserAuthoredMessageAt)
    assertEquals(Timestamp.None, patch(""""latestUserAuthoredMessageAt":null""").applyTo(sent).latestUserAuthoredMessageAt)
    assertEquals(Timestamp.MALFORMED, patch(""""latestUserAuthoredMessageAt":"bad"""").applyTo(sent).latestUserAuthoredMessageAt?.epochMs)
  }

  @Test
  fun modelPatchRetainsOmittedSelectionAndClearsExplicitNull() {
    val base = assertIs<ShellStreamValue.Snapshot>(decode("dialect/shell-all")).threads["t3"]!!
    assertEquals(decodeOptions("""{"reasoningEffort":"high"}"""), base.options)
    fun patch(fields: String) = assertIs<ShellStreamValue.ThreadPatched>(
      ShellStreamCodec().decode("""{"kind":"thread.patched","location":"active","threadId":"t3","sequence":51,"patch":{$fields}}""")
    ).patch
    val pick = patch(""""modelSelection":{"provider":"older","model":"next","options":{" fast ":false,"mode":" high ","unknown":42}}""").applyTo(base)
    assertEquals("older", pick.selectionInstanceId)
    assertEquals(decodeOptions("""[{"id":"fast","value":false},{"id":"mode","value":"high"}]"""), pick.options)
    assertEquals(pick.options, patch(""""title":"Changed"""").applyTo(pick).options)
    val cleared = patch(""""modelSelection":null""").applyTo(pick)
    assertNull(cleared.options)
    assertNull(cleared.selectionInstanceId)
    assertNull(cleared.model)
    val result = patch(""""lastResultAt":"2026-12-15T00:00:00.000Z","latestRunPermissionDenied":true""").applyTo(base)
    assertTrue(result.lastResultAt.isPresent)
    assertEquals(true, result.latestRunPermissionDenied)
    val reset = patch(""""lastResultAt":null,"latestRunPermissionDenied":null""").applyTo(result)
    assertFalse(reset.lastResultAt.isPresent)
    assertNull(reset.latestRunPermissionDenied)
  }

  @Test
  fun patchCarriesOnlyTheFieldsItNamed() {
    val patched = assertIs<ShellStreamValue.ThreadPatched>(shellValues("shell/thread-patched").single())
    val base = assertIs<ShellStreamValue.Snapshot>(shellValues("shell/snapshot").single()).threads["t1"]!!
    val next = patched.patch.applyTo(base)
    assertEquals("Updated", next.title)
    assertEquals(base.copy(title = "Updated", pendingRequest = null), next)
  }

  @Test
  fun rowSaysWhetherTheHostSentARunCompletionTimeAtAll() {
    val current = assertIs<ShellStreamValue.Snapshot>(decode("dialect/shell-plain")).threads["t1"]!!
    assertTrue(current.latestRunCompletedAtKnown)
    assertEquals(Timestamp.None, current.latestRunCompletedAt)
    assertTrue(current.latestRunStartedAt.isPresent)
    val olderHost = assertIs<ShellStreamValue.Snapshot>(shellValues("shell/snapshot").single()).threads["t1"]!!
    assertFalse(olderHost.latestRunCompletedAtKnown)
  }

  @Test
  fun unknownKindAndBrokenIdsFault() {
    assertFailsWith<WireFault> { ShellStreamCodec().decode("{\"kind\":\"future-kind\"}") }
    val broken = Golden.json("dialect/shell-ids").replacing("ids", value = JsonArray(emptyList()))
    assertEquals(OptIn.ShellCompactIds, assertFailsWith<WireFault> { ShellStreamCodec().decode(broken.toString()) }.form)
  }
}
