package dev.deepu.fast.core.reduce

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.assertSameThread
import dev.deepu.fast.core.testing.decodeSnapshot
import dev.deepu.fast.core.testing.decodeThread
import dev.deepu.fast.core.testing.reduced
import dev.deepu.fast.core.testing.replacing
import dev.deepu.fast.core.wire.WireFault
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A record another thread owns, delivered under this thread's event, only moves the cursor. Links to
 * other threads (children, targets, senders, sources) are not ownership and apply as usual.
 */
class ForeignOwnershipTest {
  private val window: ThreadState = decodeSnapshot(Golden.wire("dialect/thread-plain"))

  private fun event(name: String, sequence: Long = 91): JsonObject = Golden.values(name).single().replacing("sequence", value = sequence)

  private fun ownerFirst(payload: JsonObject, key: String): JsonObject = JsonObject(mapOf(key to payload.getValue(key)) + (payload - key))

  private fun ownerLast(payload: JsonObject, key: String): JsonObject = JsonObject((payload - key) + (key to payload.getValue(key)))

  private fun payloadOf(value: JsonObject): JsonObject = (value.getValue("event") as JsonObject).getValue("payload") as JsonObject

  private fun assertOnlyTheCursorMoves(wire: JsonObject, context: String) {
    val next = window.reduced(decodeThread(wire.toString()))
    assertEquals(Seq(91), next.cursor, context)
    assertSameThread(window.copy(cursor = Seq(91)), next, context)
    assertSame(window.items, next.items, context)
    assertSame(window.runs, next.runs, context)
    assertSame(window.messages, next.messages, context)
    assertSame(window.deps, next.deps, context)
    assertSame(window.timeline, next.timeline, context)
  }

  @Test
  fun aRecordOfAnotherThreadUnderThisThreadsEventOnlyMovesTheCursor() {
    val owned =
      listOf(
        event("events/A-run.created").replacing("event", "payload", "id", value = "r1"),
        event("events/A-message.updated").replacing("event", "payload", "id", value = "m1"),
        event("events/B-notification").replacing("event", "payload", "id", value = "i-notification").replacing("event", "payload", "ordinal", value = 40L),
        event("events/A-plan.updated").replacing("event", "payload", "id", value = "plan1"),
        event("events/A-checkpoint.captured").replacing("event", "payload", "id", value = "cp1"),
        event("events/A-subagent.updated").replacing("event", "payload", "id", value = "sa1"),
        event("events/A-node.updated"),
        event("events/A-checkpoint-scope.created"),
        event("events/A-context-handoff.updated"),
      )
    for (value in owned) {
      val foreign = value.replacing("event", "payload", "threadId", value = "t2")
      for (payload in listOf(ownerFirst(payloadOf(foreign), "threadId"), ownerLast(payloadOf(foreign), "threadId"))) {
        assertOnlyTheCursorMoves(foreign.replacing("event", "payload", value = payload), "${(value.getValue("event") as JsonObject)["type"]} owned by t2")
      }
    }
  }

  @Test
  fun aProviderThreadBoundToAnotherAppThreadOnlyMovesTheCursor() {
    val foreign = event("events/A-provider-thread.updated").replacing("event", "payload", "appThreadId", value = "t2")
    for (payload in listOf(ownerFirst(payloadOf(foreign), "appThreadId"), ownerLast(payloadOf(foreign), "appThreadId"))) {
      assertOnlyTheCursorMoves(foreign.replacing("event", "payload", value = payload), "provider thread of t2")
    }
    val own = event("events/A-provider-thread.updated").replacing("event", "payload", "appThreadId", value = "t1")
    assertIs<ThreadStreamValue.Event>(decodeThread(own.toString()))
  }

  @Test
  fun linksToOtherThreadsAreNotOwnership() {
    val child = event("events/A-subagent.updated").replacing("event", "payload", "childThreadId", value = "t2")
    assertTrue(window.reduced(decodeThread(child.toString())).deps.subagents["id1"] != null)
    val transfer = event("events/A-context-transfer.created").replacing("event", "payload", "sourceThreadId", value = "t2").replacing("event", "payload", "targetThreadId", value = "t3")
    assertIs<ThreadStreamValue.Event>(decodeThread(transfer.toString()))
    val sent = event("events/B-user_message").replacing("event", "payload", "senderThreadId", value = "t2").replacing("event", "payload", "ordinal", value = 40L)
    assertTrue(window.reduced(decodeThread(sent.toString())).items["i1"] != null)
    val handoff = event("events/A-context-handoff.updated").replacing("event", "payload", "toProviderThreadId", value = "t2")
    assertNotEquals(window.activityAt, window.reduced(decodeThread(handoff.toString())).activityAt)
  }

  @Test
  fun anotherThreadsDeletionNeverDeletesThisOneAndLaterUpdatesStillApply() {
    val deletion = event("events/A-thread.deleted").replacing("event", "threadId", value = "t2").replacing("event", "payload", "id", value = "t2")
    val afterDeletion = window.reduced(decodeThread(deletion.toString()))
    assertFalse(afterDeletion.isDeleted)
    assertSameThread(window.copy(cursor = Seq(91)), afterDeletion)
    val update = event("events/A-run.created", sequence = 92).replacing("event", "payload", "id", value = "r92")
    assertTrue(afterDeletion.reduced(decodeThread(update.toString())).runs["r92"] != null)
  }

  @Test
  fun aWrongThreadSnapshotIsRejectedAndContradictoryThreadMetadataFaults() {
    assertEquals(Rejection.WrongThread(ThreadId("t2"), T1), assertIs<ThreadReduction.Rejected>(ThreadReducer.reduce(null, decodeThread(Golden.wire("dialect/thread-plain")), ThreadId("t2"))).reason)
    val contradictory = event("events/A-thread.metadata-updated").replacing("event", "payload", "id", value = "t2")
    assertFailsWith<WireFault> { decodeThread(contradictory.toString()) }
    val numericOwner = event("events/A-run.created").replacing("event", "payload", "threadId", value = JsonPrimitive(4))
    assertFailsWith<WireFault> { decodeThread(numericOwner.toString()) }
  }
}
