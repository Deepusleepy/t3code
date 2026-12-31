package dev.deepu.fast.core.prompt

import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.Run
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.wire.WireFault
import kotlin.test.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class PromptSuggestionTest {
  private val codec = PromptSuggestionCodec
  private val first = Run(RunId("first"), 1, RunStatus.Completed, MessageId("m"), "provider", Timestamp(1), Timestamp(2), Timestamp(3))
  private val second = first.copy(id = RunId("second"), ordinal = 2, completedAt = Timestamp(5))
  private val offer = PromptSuggestion(first.id, "Check the tests")
  private fun Run.shell() = PromptRun(id, status, startedAt)
  private fun runs(vararg runs: Run) = runs.fold(RecordMap.empty<Run>()) { map, run -> map.put(run.id.value, run) }

  @Test
  fun requestUsesTheLiveSubscriptionAndEscapesThreadIds() {
    val thread = ThreadId("a\"b")
    assertEquals("orchestration.subscribePromptSuggestion", codec.method)
    assertEquals("""{"threadId":"a\"b"}""", codec.request(thread))
    assertEquals(thread, codec.decodeRequest(codec.request(thread)))
    assertFailsWith<WireFault> { codec.decodeRequest("{}") }
  }

  @Test
  fun nullableLiveReplyAndOptionalGenerationTimeRoundTrip() {
    assertNull(codec.decodeReply(codec.reply(null)))
    assertEquals("""{"runId":"first","text":"Check the tests"}""", codec.reply(offer))
    assertEquals(offer, codec.decodeReply("""{"other":[],"text":"Check the tests","runId":"first"}"""))
    val stamped = offer.copy(text = "Use \"x\"\nthen run", generatedAt = "2026-09-08T12:00:00Z")
    assertEquals(stamped, codec.decodeReply(codec.reply(stamped)))
  }

  @Test
  fun malformedRepliesCannotBecomeOffers() {
    for (json in listOf("""{"runId":"r"}""", """{"runId":"","text":"x"}""", """{"text":"x"}""", "null true")) {
      assertFailsWith<WireFault> { codec.decodeReply(json) }
    }
  }

  @Test
  fun onlyExplicitBooleansEstablishHostSupport() {
    for (json in listOf("{}", """{"promptSuggestionsEnabled":null}""", """{"promptSuggestionsEnabled":"true"}""")) {
      assertFalse(codec.settings(json).enabled)
      assertFalse(codec.settings(json).supported)
    }
    assertEquals(PromptSuggestionsSetting.Off, codec.settings("""{"promptSuggestionsEnabled":false}"""))
    assertTrue(codec.settings("""{"promptSuggestionsEnabled":true}""").enabled)
    assertEquals("""{"patch":{"promptSuggestionsEnabled":false}}""", codec.settingsPatch(false))
  }

  @Test
  fun onlyTheLatestCompletedShellRunQualifies() {
    assertEquals(offer, offeredPromptSuggestion(offer, first.shell(), runs()))
    assertNull(offeredPromptSuggestion(null, first.shell(), runs(first)))
    assertNull(offeredPromptSuggestion(offer, null, runs(first)))
    assertNull(offeredPromptSuggestion(offer, second.shell(), runs(first)))
    for (status in RunStatus.entries.filter { it != RunStatus.Completed }) {
      assertNull(offeredPromptSuggestion(offer, first.shell().copy(status = status), runs(first)), status.name)
    }
  }

  @Test
  fun activeOrPendingWorkSuppressesEvenAMatchingCompletedRun() {
    assertNull(offeredPromptSuggestion(offer, first.shell().copy(active = true), runs(first)))
    assertNull(offeredPromptSuggestion(offer, first.shell().copy(pendingRequest = true), runs(first)))
    assertNull(offeredPromptSuggestion(offer, first.shell(), runs(first, second.copy(status = RunStatus.Waiting))))
  }

  @Test
  fun rollbackAndNeverStartedCancellationWaitForMatchingDetail() {
    val rollback = second.copy(status = RunStatus.RolledBack)
    val removed = second.copy(status = RunStatus.Cancelled, startedAt = Timestamp.None)
    for (skipped in listOf(rollback, removed)) {
      assertNull(offeredPromptSuggestion(offer, skipped.shell(), runs(first)))
      assertNull(offeredPromptSuggestion(offer, skipped.shell(), runs(first, second)))
      assertEquals(offer, offeredPromptSuggestion(offer, skipped.shell(), runs(first, skipped)))
    }
    val third = removed.copy(id = RunId("third"), ordinal = 3)
    assertEquals(offer, offeredPromptSuggestion(offer, third.shell(), runs(first, rollback, third)))
    assertNull(offeredPromptSuggestion(offer, third.shell(), runs(first.copy(status = RunStatus.RolledBack), rollback, third)))
  }

  @Test
  fun executionTimeWinsOverQueueOrderAndUnfinishedWorkWinsOverBoth() {
    val rolled = second.copy(id = RunId("third"), ordinal = 3, status = RunStatus.RolledBack)
    fun select(other: Run) = offeredPromptSuggestion(offer, rolled.shell(), runs(first, other, rolled))
    assertEquals(offer, select(second.copy(completedAt = Timestamp(2))))
    assertEquals(offer, select(second.copy(status = RunStatus.Queued)))
    assertNull(select(second.copy(completedAt = first.completedAt)))
    assertNull(select(second.copy(status = RunStatus.Cancelled)))
    assertNull(select(second.copy(status = RunStatus.Running, completedAt = Timestamp.None)))
  }

  @Test
  fun dismissAndSendSurviveReplaysAndRollbackOnlyInTheirThread() = runTest {
    val offers = MutableStateFlow<PromptSuggestion?>(offer)
    val exclusions = PromptSuggestionExclusions()
    fun composer(thread: String) = PromptSuggestionStore(
      backgroundScope, offers.map { value -> value?.let { PromptOffer(it) { true } } }, ThreadId(thread), exclusions,
    )
    val store = composer("one")
    val other = composer("two")
    val observer = store.suggestion.launchIn(backgroundScope)
    other.suggestion.launchIn(backgroundScope)
    runCurrent()
    store.dismiss(first.id)
    runCurrent()
    assertNull(store.suggestion.value)
    assertEquals(offer, other.suggestion.value)
    offers.value = offer.copy(runId = second.id)
    runCurrent()
    assertEquals(second.id, store.suggestion.value?.runId)
    store.sentOverSuggestion(second.id)
    runCurrent()
    assertNull(store.suggestion.value)
    observer.cancel()
    runCurrent()
    offers.value = offer.copy(text = "Revised")
    store.suggestion.launchIn(backgroundScope)
    runCurrent()
    assertNull(store.suggestion.value)
  }

  @Test
  fun failedSubmissionCanRetryButStaleOrDoubleTapsCannotSend() = runTest {
    val store = PromptSuggestionStore(
      backgroundScope, MutableStateFlow(PromptOffer(offer) { true }), ThreadId("t"), PromptSuggestionExclusions(),
    )
    store.suggestion.launchIn(backgroundScope)
    runCurrent()
    assertFalse(store.send(offer.copy(text = "stale")) { fail() })
    assertFalse(store.send(offer) {
      assertFalse(store.send(offer) { fail("sent twice") })
      false
    })
    runCurrent()
    assertEquals(offer, store.suggestion.value)
    assertTrue(store.send(offer) { it == offer.text })
    assertFalse(store.send(offer) { fail() })
    runCurrent()
    assertNull(store.suggestion.value)
  }
}
