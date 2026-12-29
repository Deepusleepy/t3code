package dev.deepu.fast.core.inbox

import dev.deepu.fast.core.*
import dev.deepu.fast.core.actions.SeenBatch
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.present.*
import dev.deepu.fast.core.reduce.ShellReducer
import dev.deepu.fast.core.reduce.ShellReduction
import dev.deepu.fast.core.testing.shellValues
import kotlin.test.*
import kotlinx.coroutines.test.runTest

class AttentionTest {
  private val seed = shellValues("shell/two-projects-same-titles").fold(null as ShellState?) { state, value ->
    (ShellReducer.reduce(state, value) as? ShellReduction.Applied)?.state ?: state
  }!!
  private val parent = seed.threads["t3"]!!.copy(
    settledOverride = null, settledAt = Timestamp.None, pendingRequest = null, status = RunStatus.Completed,
    latestRunId = RunId("r"), latestRunCompletedAt = Timestamp(20), latestRunCompletedAtKnown = true, lastVisitedAt = Timestamp(20),
  )
  private val ask = PendingRequest(RuntimeRequestId("same"), RequestKind.Command, Timestamp(10))
  private val child = parent.copy(
    id = ThreadId("hidden"), lineage = Lineage(parent.id, parent.id, LineageKind.Subagent),
    status = RunStatus.Waiting, activityLive = true, pendingRequest = ask,
  )
  private val follows = AskFollower()

  private fun host(vararg rows: ThreadSummary, name: String = "a", unsent: Boolean = false, live: Boolean = true): HostThreads {
    val state = seed.copy(threads = RecordMap.owning(rows.associateBy { it.id.value }))
    return HostThreads(ThreadListPresenter(EnvironmentId(name), name), state, if (unsent) setOf(parent.id.value) else emptySet(), emptyList(), live)
  }

  @Test
  fun collidingRequestsCountParentsBeforePlacementAndDoNotCountAsyncQuestions() {
    val pinned = parent.copy(pinnedAt = Timestamp(2), pendingRequest = ask.copy(createdAt = Timestamp(30)))
    val async = parent.copy(id = ThreadId("async"), pendingRequest = ask.copy(kind = RequestKind.UserInput, blocking = false))
    val quiet = parent.copy(id = ThreadId("internal"), pendingRequest = ask.copy(kind = RequestKind.AuthRefresh))
    val offline = host(pinned, name = "other", live = false)
    val inbox = Inbox.empty().next(listOf(host(pinned, child, async, quiet, unsent = true), offline), 100)
    assertEquals(2, inbox.model.badge)
    assertEquals(listOf("a", "other", "a"), inbox.model.waiting.map { it.ref.environmentId.value })
    val first = inbox.model.waiting.first()
    assertTrue(first.pinned)
    assertEquals(ThreadListSection.Unsent, first.section)
    assertEquals(listOf(child.id, parent.id), (first.attention as Attention.Waiting).signals.map { it.owner.threadId })
    assertEquals(10L, first.statusSinceEpochMs)
    val answered = inbox.next(listOf(host(parent, async), offline), 101)
    assertEquals(1, answered.model.badge)
    assertSame(inbox.model.waiting[1], answered.model.waiting.first())
    assertEquals(0, answered.next(listOf(host(parent, async)), 102).model.badge)
  }

  @Test
  fun aUserOnlyInputBelongsToItsChildAndInternalRefreshDoesNotBlockMarkAll() {
    val link = ask.copy(kind = RequestKind.UserInput, userOnly = true)
    val signal = Inbox.empty().next(listOf(host(parent, child.copy(pendingRequest = link))), 100)
      .model.waiting.single().attention as Attention.Waiting
    val owner = signal.signals.single()
    assertEquals(child.id, owner.owner.threadId)
    assertNull(owner.cardId)
    assertEquals(link.id, owner.copy(request = link.copy(userOnly = false)).cardId)
    val auth = parent.copy(pendingRequest = ask.copy(kind = RequestKind.AuthRefresh), lastVisitedAt = Timestamp(1), lastVisitedAtKnown = true)
    assertNull(auth.effectiveRequest)
    assertIs<Attention.Result>(Inbox.empty().next(listOf(host(auth)), 100).model.attention.single().attention)
  }

  @Test
  fun replacingAHiddenRequestOfTheSameKindInvalidatesOnlyItsAncestors() {
    var state = seed.copy(threads = RecordMap.owning(mapOf("t3" to parent, "t1" to seed.threads["t1"]!!)))
    val presenter = ThreadListPresenter(EnvironmentId("a"), "Home")
    fun look() = HostThreads(presenter, state, emptySet(), emptyList(), true, asks = follows)
    var inbox = Inbox.empty().next(listOf(look()), 100)
    val unrelated = inbox.model.rows.single { it.ref.threadId.value == "t1" }
    for (id in listOf("first", "second")) {
      state = state.copy(threads = state.threads.put("hidden", child.copy(pendingRequest = ask.copy(id = RuntimeRequestId(id)))))
      inbox = inbox.next(listOf(look()), 100)
      val wanted = inbox.model.waiting.single().attention as Attention.Waiting
      assertEquals(id, wanted.signals.single().request?.id?.value)
      assertSame(unrelated, inbox.model.rows.single { it.ref.threadId.value == "t1" })
    }
    state = state.copy(threads = state.threads.put("hidden", child.copy(pendingRequest = null)))
    assertTrue(inbox.next(listOf(look()), 100).model.waiting.isEmpty())
  }

  @Test
  fun actualResultsUseWatermarksAndNeverTimerOrPlacementTimes() {
    val done = parent.copy(lastVisitedAt = Timestamp.None, lastVisitedAtKnown = true)
    val failed = done.copy(id = ThreadId("denied"), latestRunPermissionDenied = true)
    val newest = done.copy(id = ThreadId("new"), latestRunCompletedAt = Timestamp(30))
    val old = done.copy(id = ThreadId("old"), latestRunQuiet = true, lastResultAt = Timestamp(12))
    val looked = Inbox.empty().next(listOf(host(done, newest, failed, old)), 100).model
    assertEquals(listOf("denied", "new", "t3", "old"), looked.attention.map { it.ref.threadId.value })
    assertEquals(0, looked.badge)
    val omitted = listOf(
      done.copy(lastVisitedAtKnown = false), done.copy(lastVisitedAt = Timestamp(20)), done.copy(latestRunQuiet = true),
      done.copy(status = RunStatus.Cancelled), done.copy(status = RunStatus.Interrupted), done.copy(status = RunStatus.RolledBack),
      done.copy(status = RunStatus.Running), done.copy(archivedAt = Timestamp(40)), done.copy(deletedAt = Timestamp(40)),
      done.copy(snoozedUntil = Timestamp(200)), parent.copy(snoozedUntil = Timestamp(99), updatedAt = Timestamp(100)),
    )
    for (row in omitted) assertTrue(Inbox.empty().next(listOf(host(row)), 100).model.attention.isEmpty(), row.toString())
  }

  @Test
  fun olderQuestionsSleepButChildAndGuestSignalsWakeWithoutParentEditTimes() {
    val asleep = parent.copy(snoozedAt = Timestamp(10), snoozedUntil = Timestamp(100), updatedAt = Timestamp(88))
    val question = asleep.copy(pendingRequest = ask.copy(kind = RequestKind.UserInput))
    val source = host(question)
    val waiting = Inbox.empty().next(listOf(source), 99)
    assertEquals(0, waiting.model.badge)
    assertEquals(100L, waiting.nextWakeAtMs)
    assertEquals(1, waiting.next(listOf(source), 100).model.badge)
    assertEquals(1, Inbox.empty().next(listOf(host(question.copy(pendingRequest = question.pendingRequest!!.copy(createdAt = Timestamp(11))))), 99).model.badge)
    for (count in listOf(1, 2)) {
      val row = Inbox.empty().next(listOf(host(asleep.copy(pendingGuestMessageCount = count))), 99).model.waiting.single()
      assertEquals(count, (row.attention as Attention.Waiting).signals.single().guestCount)
      assertNull(row.statusSinceEpochMs)
    }
    val early = host(asleep, child)
    val before = Inbox.empty().next(listOf(early), 99)
    assertEquals(10L, before.model.waiting.single().statusSinceEpochMs)
    assertNull(before.nextWakeAtMs)
    assertSame(before, before.next(listOf(early), 150))
    val failure = asleep.copy(status = RunStatus.Failed, latestRunCompletedAt = Timestamp(11), lastVisitedAt = Timestamp(15))
    assertFalse(Inbox.empty().next(listOf(host(failure)), 150).model.rows.single().unread)
  }

  @Test
  fun batchKeepsTheTappedWatermarksAndReportsPartialHosts() = runTest {
    val done = parent.copy(lastVisitedAt = Timestamp(2))
    val failed = done.copy(status = RunStatus.Failed, id = ThreadId("failed"))
    val waiting = done.copy(pendingRequest = ask, id = ThreadId("waiting"))
    val shown = Inbox.empty().next(listOf(host(done, failed, waiting), host(done, failed, name = "away")), 100)
    val batch = SeenBatch(shown.model)
    val next = done.copy(latestRunId = RunId("new"), latestRunCompletedAt = Timestamp(120))
    val latest = shown.next(listOf(host(next, failed, done.copy(id = ThreadId("arrival")))), 121)
    val sent = mutableListOf<ThreadId>()
    val missed = batch.deliver { ref, result ->
      when {
        ref.environmentId.value == "away" -> SeenBatch.Delivery.Unavailable
        latest.model.rowOf(ref)?.attention != result -> SeenBatch.Delivery.Skipped
        else -> {
          sent += ref.threadId
          SeenBatch.Delivery.Accepted
        }
      }
    }
    assertEquals(2, missed)
    assertEquals(listOf(failed.id), sent)
  }
}
