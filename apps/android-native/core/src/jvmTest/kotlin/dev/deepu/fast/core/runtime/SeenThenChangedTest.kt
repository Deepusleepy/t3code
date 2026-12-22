package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ActionFailure
import dev.deepu.fast.core.actions.ActionPhase
import dev.deepu.fast.core.actions.Stake
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.fakehost.CommandLedger
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.present.RowStatus
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadListSection
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** An action counts for the thread as the user saw it, however long it takes to reach the host. */
class SeenThenChangedTest {
  private class Case(val name: String, val before: CoreRig.(String) -> Unit = {}, val then: CoreRig.(String) -> Unit)

  private val news =
    listOf(
      Case("a new message") { world.elsewhere(it, "message.dispatch", "messageId" to "from-desktop", "text" to "One more thing") },
      Case("a new run") { world.work(it) },
      Case("a run that finished meanwhile") {
        world.work(it)
        world.complete(it)
      },
      Case("a failure") {
        world.work(it)
        world.fail(it)
      },
      Case("an approval") { world.ask(it, listOf("request-1" to "Run it?")) },
      Case("a question") { world.askQuestions(it, listOf("request-1" to "Which")) },
      Case("a task that needs someone") { world.background(it, "command", needsUser = true) },
      Case("a guest's message") { world.shareWithGuest(it, messages = 1) },
      Case("another message of a guest", before = { world.shareWithGuest(it, messages = 1) }) { world.shareWithGuest(it, messages = 2) },
      Case("a question from inside", before = { world.nest(ref(5).threadId.value, it) }) { world.ask(ref(5).threadId.value, listOf("request-1" to "Run it?")) },
    )

  private val whileAtWork = listOf(Case("the end of its run", { world.work(it) }) { world.complete(it) }, Case("the failure of its run", { world.work(it) }) { world.fail(it) }, Case("an approval in its run", { world.work(it) }) { world.ask(it, listOf("request-1" to "Run it?")) })

  private suspend fun TestScope.paired(): CoreRig {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    return rig
  }

  private fun CoreRig.row(ref: ThreadRef): ThreadListRow? = core.threads.value.rows.firstOrNull { it.ref == ref }

  private fun CoreRig.section(ref: ThreadRef): ThreadListSection? = row(ref)?.section

  private fun CoreRig.sent(): List<String?> = world.ledger.committed.values.map { it.string("type") }.filter { it != "thread.visit" }

  private fun CoreRig.sentIds(type: String): List<String?> = host.requestsFor(CommandLedger.DISPATCH).filter { it.payload.string("type") == type }.map { it.payload.string("commandId") }

  private fun CoreRig.offline() {
    host.refuseUpgrades = 503
    host.killAll()
    pass()
  }

  private fun CoreRig.online() {
    host.refuseUpgrades = null
    core.network(NetworkEvent.Available)
    pass(60_000)
  }

  private fun CoreRig.tomorrow() = ThreadCommand.Snooze(wallAheadMs + 24L * 3_600_000)

  private fun CoreRig.phases() = core.actions.value.actions.map { it.phase }

  private fun CoreRig.cases(): List<Pair<Case, ThreadCommand>> =
    news.flatMap { case -> listOf(ThreadCommand.Settle, tomorrow(), ThreadCommand.Archive).filterNot { it is ThreadCommand.Snooze && case.name == "another message of a guest" }.map { case to it } } + whileAtWork.map { it to tomorrow() }

  private val movedOn = ActionPhase.Failed(ActionFailure.MovedOn, null)

  @Test
  fun nothingGoesAwayForWhatTheUserHadNotSeenAtTheTouch() = runTest {
    val commands = paired().cases()
    for ((case, command) in commands) {
      val rig = paired()
      val ref = rig.ref(1)
      case.before(rig, ref.threadId.value)
      rig.pass()
      val choices = assertNotNull(rig.core.choices(ref))
      case.then(rig, ref.threadId.value)
      rig.pass()
      val shown = rig.row(ref)
      rig.core.perform(ref, command, choices)
      rig.settle()
      assertEquals(listOf(movedOn), rig.phases(), "$command after ${case.name}")
      assertEquals(shown, rig.row(ref), "$command after ${case.name}")
      rig.pass()
      assertEquals(emptyList(), rig.sent().filter { it != "message.dispatch" }, "$command after ${case.name}")
      rig.kill()
    }
  }

  @Test
  fun whatWaitedForTheHostIsDroppedForTheSameReasonsAlsoAfterARestart() = runTest {
    val commands = paired().cases()
    for (restarts in listOf(false, true)) {
      for ((case, command) in commands) {
        val rig = paired()
        val ref = rig.ref(1)
        case.before(rig, ref.threadId.value)
        rig.pass()
        rig.offline()
        rig.core.perform(ref, command)
        rig.pass(3_000)
        assertEquals(listOf<ActionPhase>(ActionPhase.Waiting), rig.phases(), "$command before ${case.name}")
        if (restarts) rig.kill()
        case.then(rig, ref.threadId.value)
        if (restarts) rig.start()
        rig.online()
        val told = "$command before ${case.name}, restarted: $restarts"
        assertEquals(listOf(movedOn), rig.phases(), told)
        assertTrue(rig.section(ref).let { it == ThreadListSection.Active || it == ThreadListSection.Working }, "$told, ${rig.section(ref)}")
        assertEquals(emptyList(), rig.sent(), told)
        rig.kill()
      }
    }
  }

  @Test
  fun whatChangesNothingForTheUserHoldsNothingBack() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    rig.world.ask(rig.ref(2).threadId.value, listOf("request-1" to "Run it?"))
    rig.pass()
    val choices = assertNotNull(rig.core.choices(ref))
    rig.world.elsewhere(ref.threadId.value, "thread.metadata.update", "title" to "Named on the desktop")
    rig.world.compact(ref.threadId.value)
    rig.pass()
    rig.core.perform(ref, ThreadCommand.Settle, choices)
    rig.pass()
    assertEquals(listOf("thread.settle"), rig.sent())
    assertEquals(ThreadListSection.Settled, rig.section(ref))
  }

  @Test
  fun aThreadTheHostTidiedInARunOfItsOwnCanBeSettled() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    rig.world.compact(ref.threadId.value)
    rig.pass()
    rig.core.perform(ref, ThreadCommand.Settle)
    rig.pass()
    assertEquals(emptyList(), rig.phases())
    assertEquals(ThreadListSection.Settled, rig.section(ref))
    assertEquals(listOf("thread.settle"), rig.sent())
  }

  @Test
  fun aDevServerDoesNotKeepAThreadFromBeingSettledButASubagentDoes() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    rig.world.background(ref.threadId.value, "subagent")
    rig.pass()
    assertEquals(ActionFailure.Working, rig.core.choices(ref)?.leadBlock)
    rig.world.background(ref.threadId.value, "command")
    rig.pass()
    val choices = assertNotNull(rig.core.choices(ref))
    assertEquals(null to setOf(Stake.Work), choices.leadBlock to choices.leadStakes)
    rig.core.perform(ref, ThreadCommand.Settle, choices)
    rig.pass()
    assertEquals(ThreadListSection.Settled, rig.section(ref))
    assertEquals(listOf("thread.settle"), rig.sent())
  }

  @Test
  fun whatWaitsForTheUserIsNotPutOutOfSightOrSaysSo() = runTest {
    val rig = paired()
    val id = rig.ref(1).threadId.value
    fun says() = rig.core.choices(rig.ref(1))!!.let { listOf(it.leadBlock, it.leadStakes, it.snoozeBlock, it.snoozeHides) }
    assertEquals(listOf(null, emptySet<Stake>(), null, false), says())
    rig.world.shareWithGuest(id, messages = 1)
    rig.pass()
    assertEquals(listOf(null, setOf(Stake.GuestMessage), ActionFailure.GuestWaits, false), says())
    rig.world.shareWithGuest(id, messages = 0)
    rig.world.nest(rig.ref(5).threadId.value, id)
    rig.world.ask(rig.ref(5).threadId.value, listOf("request-1" to "Run it?"))
    rig.pass()
    assertEquals(listOf(null, setOf(Stake.ChildQuestion), ActionFailure.AsksYou, false), says())
    rig.world.resolve(rig.ref(5).threadId.value, "request-1")
    rig.world.askQuestions(id, listOf("request-2" to "Which"))
    rig.pass()
    assertEquals(listOf(ActionFailure.AsksYou, emptySet<Stake>(), null, true), says())
    rig.world.resolve(id, "request-2")
    rig.world.complete(id)
    rig.world.background(id, "command", needsUser = true)
    rig.pass()
    assertEquals(listOf(ActionFailure.AsksYou, setOf(Stake.Work)), says().take(2))
  }

  @Test
  fun whatTheHostHadAlreadyIsNotMineToUndo() = runTest {
    for (undoes in listOf(false, true)) {
      val rig = paired()
      val ref = rig.ref(1)
      rig.host.faults.delay(3_000) { it.text.contains("thread.updated") || it.text.contains("thread.removed") }
      if (undoes) rig.host.faults.delay(500) { it.tag == "Exit" }
      rig.world.elsewhere(ref.threadId.value, "thread.archive")
      val id = assertNotNull(rig.core.perform(ref, ThreadCommand.Archive))
      rig.pass(100)
      if (undoes) rig.core.undo(id)
      rig.pass(10_000)
      assertNull(rig.core.actions.value.done, "undone: $undoes")
      assertEquals(emptyList(), rig.phases(), "undone: $undoes")
      assertNull(rig.row(ref), "undone: $undoes")
      assertEquals(emptyList(), rig.sent(), "undone: $undoes")
      rig.kill()
    }
  }

  @Test
  fun aThreadSettledElsewhereWhileThePhoneWasOfflineLeavesNoUndo() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    rig.offline()
    rig.core.perform(ref, ThreadCommand.Settle)
    rig.pass(3_000)
    rig.world.elsewhere(ref.threadId.value, "thread.settle")
    rig.online()
    assertEquals(ThreadListSection.Settled, rig.section(ref))
    assertEquals(emptyList(), rig.phases())
    assertNull(rig.core.actions.value.done)
    assertEquals(emptyList(), rig.sent())
  }

  @Test
  fun aLateUndoLosesToTheSameChangeMadeAgainElsewhere() = runTest {
    val wake = 1_765_780_000_000L + 43L * 24 * 3_600_000
    val until = "2026-01-27T06:26:40.000Z"
    val again =
      listOf<Triple<ThreadCommand, String, List<Pair<String, String?>>>>(
        Triple(ThreadCommand.Settle, "thread.unsettle", listOf("type" to "thread.settle")),
        Triple(ThreadCommand.Snooze(wake), "thread.unsnooze", listOf("type" to "thread.snooze", "snoozedUntil" to until)),
        Triple(ThreadCommand.Pin, "thread.unpin", listOf("type" to "thread.pin", "orderKey" to "n")),
        Triple(ThreadCommand.Archive, "thread.unarchive", listOf("type" to "thread.archive")),
      )
    assertEquals(wake, java.time.Instant.parse(until).toEpochMilli())
    for ((command, back, redo) in again) {
      val rig = paired()
      val ref = rig.ref(1)
      val id = assertNotNull(rig.core.perform(ref, command))
      rig.pass(1_000)
      assertEquals(1, rig.sent().size, "$command")
      rig.world.elsewhere(ref.threadId.value, back)
      rig.world.elsewhere(ref.threadId.value, redo.first().second!!, *redo.drop(1).toTypedArray())
      rig.pass(1_000)
      val shown = rig.row(ref)
      rig.core.undo(id)
      rig.pass(5_000)
      assertEquals(listOf(movedOn), rig.phases(), "$command")
      assertEquals(shown, rig.row(ref), "$command")
      assertEquals(1, rig.sent().size, "$command")
      rig.kill()
    }
  }

  @Test
  fun nothingLeavesBeforeThisPhoneHasWrittenItDown() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    rig.disk.holding = true
    rig.core.perform(ref, ThreadCommand.Settle)
    rig.settle()
    assertEquals(ThreadListSection.Settled, rig.section(ref), "the row does not wait for the disk")
    rig.pass(1_000)
    assertEquals(emptyList(), rig.sentIds("thread.settle"))
    rig.disk.release()
    rig.pass(1_000)
    assertEquals(listOf("thread.settle"), rig.sent())
  }

  @Test
  fun anActionThePhoneCannotWriteDownSaysSoAndRetrySendsIt() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    rig.driver.failEvery = { sql -> IOException("disk full").takeIf { sql.startsWith("INSERT") && "kept_actions" in sql } }
    val id = assertNotNull(rig.core.perform(ref, ThreadCommand.Settle))
    rig.pass(1_000)
    assertEquals(listOf<ActionPhase>(ActionPhase.Failed(ActionFailure.NotSaved, null)), rig.phases())
    assertEquals(ThreadListSection.Active to emptyList<String?>(), rig.section(ref) to rig.sent())
    assertNull(rig.core.actions.value.done)
    rig.driver.failEvery = null
    rig.core.retryAction(id)
    rig.pass(1_000)
    assertEquals(ThreadListSection.Settled to listOf<String?>("thread.settle"), rig.section(ref) to rig.sent())
    assertEquals(emptyList(), rig.phases())
  }

  @Test
  fun anUndoThePhoneCannotWriteDownSaysSoAndRetryKeepsItUndone() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    rig.offline()
    val id = assertNotNull(rig.core.perform(ref, ThreadCommand.Settle))
    rig.pass(3_000)
    rig.driver.failEvery = { sql -> IOException("disk full").takeIf { sql.startsWith("DELETE") && "kept_actions" in sql } }
    rig.core.undo(id)
    rig.pass(1_000)
    val failed = rig.core.actions.value.actions.single { !it.isUnderWay }
    assertEquals(ThreadCommand.Undo(ThreadCommand.Settle) to ActionPhase.Failed(ActionFailure.NotSaved, null), failed.command to failed.phase)
    assertEquals(ThreadListSection.Settled, rig.section(ref), "it still goes, so the list still shows it")
    rig.driver.failEvery = null
    rig.core.retryAction(failed.id)
    rig.pass(1_000)
    assertEquals(ThreadListSection.Active, rig.section(ref))
    assertEquals(emptyList(), rig.phases())
    rig.restart()
    assertEquals(ThreadListSection.Active, rig.section(ref))
    rig.online()
    assertEquals(emptyList(), rig.sent())
  }

  @Test
  fun retryOfAnUnansweredUndoOfAnArchiveSendsTheSameCommandAgain() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val archive = assertNotNull(rig.core.perform(ref, ThreadCommand.Archive))
    rig.pass(1_000)
    var silent = true
    rig.host.faults.delay(400_000) { it.text.contains("thread.updated") }
    rig.host.faults.drop { silent && it.tag == "Exit" && it.text.contains("\"sequence\"") }
    val undo = assertNotNull(rig.core.undo(archive))
    rig.pass(300_000)
    assertEquals(ActionPhase.Failed(ActionFailure.Unconfirmed, null), rig.core.actions.value.of(undo)?.phase)
    silent = false
    rig.core.retryAction(undo)
    rig.pass(500_000)
    assertEquals(emptyList(), rig.phases())
    assertNotNull(rig.row(ref))
    assertEquals(1, rig.sentIds("thread.unarchive").toSet().size)
    assertEquals(listOf("thread.archive", "thread.unarchive"), rig.sent())
  }

  @Test
  fun retryOfARefusedUndoOfAnArchiveBringsTheThreadBack() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val archive = assertNotNull(rig.core.perform(ref, ThreadCommand.Archive))
    rig.pass(1_000)
    var refuses = true
    val ledger = CommandLedger(rig.host) { if (refuses) CommandLedger.refusal(it) else null }
    val undo = assertNotNull(rig.core.undo(archive))
    rig.pass(1_000)
    assertEquals(ActionFailure.Refused, (rig.core.actions.value.of(undo)?.phase as? ActionPhase.Failed)?.reason)
    refuses = false
    rig.core.retryAction(undo)
    rig.pass(1_000)
    assertEquals(listOf<String?>("thread.unarchive"), ledger.committed.values.map { it.string("type") })
    assertEquals(2, rig.sentIds("thread.unarchive").toSet().size)
  }

  @Test
  fun archiveNamesOnlyWhatItEnds() = runTest {
    val happenings =
      listOf<Pair<Set<Stake>, CoreRig.(String) -> Unit>>(
        emptySet<Stake>() to {},
        setOf(Stake.Work) to { world.background(it, "command") },
        setOf(Stake.Question) to { world.askQuestions(it, listOf("request-1" to "Which")) },
        setOf(Stake.QueuedMessage) to { world.queue(it, listOf("Later"), paused = true) },
        setOf(Stake.GuestLink) to {
          world.shareWithGuest(it)
          screen(ref(1))
        },
      )
    for ((stakes, happens) in happenings) {
      val rig = paired()
      happens(rig, rig.ref(1).threadId.value)
      rig.pass(1_000)
      val choices = assertNotNull(rig.core.choices(rig.ref(1)))
      assertEquals(stakes to null, choices.archiveStakes to choices.archiveBlock)
      rig.kill()
    }
  }

  @Test
  fun aThreadWithSubagentsAtWorkIsNotArchived() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    rig.world.nest(rig.ref(5).threadId.value, ref.threadId.value)
    rig.world.work(rig.ref(5).threadId.value)
    rig.pass()
    assertEquals(ActionFailure.SubagentsWorking, rig.core.choices(ref)?.archiveBlock)
    rig.world.complete(rig.ref(5).threadId.value)
    rig.pass()
    assertNull(rig.core.choices(ref)?.archiveBlock)
  }

  @Test
  fun deleteIsDroppedWhenWorkStartedInsideMeanwhile() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val (chat, agent, nested) = listOf(2, 4, 5).map { rig.ref(it).threadId.value }
    rig.world.nest(chat, ref.threadId.value, sideChat = true)
    rig.world.nest(agent, ref.threadId.value, byProvider = true)
    rig.world.nest(nested, agent, byProvider = true)
    rig.pass()
    val choices = assertNotNull(rig.core.choices(ref))
    assertEquals(emptySet(), choices.deleteStakes)
    rig.world.work(nested)
    rig.pass()
    assertEquals(setOf(Stake.Work), rig.core.choices(ref)?.deleteStakes)
    rig.core.perform(ref, ThreadCommand.Delete, choices)
    rig.pass()
    assertEquals(listOf(movedOn), rig.phases())
    assertEquals(emptyList(), rig.sent())
    rig.core.perform(ref, ThreadCommand.Delete, rig.core.choices(ref))
    rig.pass()
    assertEquals(listOf("thread.delete"), rig.sent())
    assertEquals(listOf("thread-1", "thread-4"), rig.world.threadIds)
  }

  @Test
  fun aQuestionTheAgentWentOnWithoutDoesNotKeepAThreadFromBeingSettled() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    rig.world.askQuestions(ref.threadId.value, listOf("request-1" to "Which"), blocks = false)
    rig.pass()
    assertEquals(RowStatus.Input, rig.row(ref)?.status)
    val choices = assertNotNull(rig.core.choices(ref))
    assertEquals(null to setOf(Stake.Question), choices.leadBlock to choices.leadStakes)
    val id = assertNotNull(rig.core.perform(ref, ThreadCommand.Settle, choices))
    rig.settle()
    assertEquals(ThreadListSection.Settled to false, rig.row(ref)?.let { it.section to (it.status == RowStatus.Input) })
    rig.pass(1_000)
    assertEquals(emptyList(), rig.phases())
    assertEquals(ThreadListSection.Settled to false, rig.row(ref)?.let { it.section to (it.status == RowStatus.Input) })
    rig.core.undo(id)
    rig.pass(1_000)
    assertEquals(ThreadListSection.Active to false, rig.row(ref)?.let { it.section to (it.status == RowStatus.Input) })
    assertEquals(listOf("thread.settle", "thread.unsettle"), rig.sent())
  }

  @Test
  fun aSnoozeWhoseAnswerWasLostStillCountsWhateverCameAfterIt() = runTest {
    for (undoes in listOf(false, true)) {
      for (restarts in listOf(false, true)) {
        val told = "undone: $undoes, restarted: $restarts"
        val rig = paired()
        val ref = rig.ref(1)
        rig.world.work(ref.threadId.value)
        rig.pass()
        var silent = true
        rig.host.faults.drop { silent && it.tag == "Exit" && it.text.contains("\"sequence\"") }
        val id = assertNotNull(rig.core.perform(ref, rig.tomorrow()))
        rig.pass(500)
        assertEquals(listOf("thread.snooze"), rig.sent(), told)
        rig.offline()
        if (undoes) rig.core.undo(id)
        rig.pass(1_000)
        if (restarts) rig.kill()
        rig.world.complete(ref.threadId.value)
        silent = false
        if (restarts) rig.start()
        rig.online()
        assertEquals(emptyList(), rig.phases(), told)
        assertEquals(if (undoes) ThreadListSection.Active else ThreadListSection.Snoozed, rig.section(ref), told)
        assertEquals(if (undoes) listOf("thread.snooze", "thread.unsnooze") else listOf("thread.snooze"), rig.sent(), told)
        if (!undoes && !restarts) {
          assertNotNull(rig.core.undo(id), told)
          rig.pass(1_000)
          assertEquals(ThreadListSection.Active, rig.section(ref), told)
        }
        rig.kill()
      }
    }
  }

  @Test
  fun anActionAndItsUndoAreForgottenTogether() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    rig.host.faults.delay(3_000) { it.text.contains("thread.updated") || it.text.contains("thread.removed") }
    rig.host.faults.delay(500) { it.tag == "Exit" }
    rig.world.elsewhere(ref.threadId.value, "thread.archive")
    val id = assertNotNull(rig.core.perform(ref, ThreadCommand.Archive))
    rig.pass(100)
    rig.core.undo(id)
    rig.settle()
    var forgotten = 0
    rig.driver.failEvery = { sql -> IOException("killed").takeIf { sql.startsWith("DELETE") && "kept_actions" in sql && ++forgotten > 1 } }
    rig.pass(1_000)
    assertTrue(forgotten > 0)
    rig.driver.failEvery = null
    rig.restart()
    rig.pass(60_000)
    assertEquals(emptyList(), rig.sent())
    assertNull(rig.row(ref))
  }
}
