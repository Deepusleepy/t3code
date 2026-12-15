package dev.deepu.fast.core.reduce

import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.assertSameThread
import dev.deepu.fast.core.testing.decodePage
import dev.deepu.fast.core.testing.decodeSnapshot
import dev.deepu.fast.core.testing.decodeThread
import dev.deepu.fast.core.testing.reduced
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Each trace fixture ends in the snapshot the reference client's own reducer produced for the same
 * script, so a snapshot plus its events must equal that later snapshot.
 */
class ThreadTraceTest {
  @Test fun everyEventAndItemTypeThenAStreamedReply() = replay("lifecycle")

  @Test fun boundedWindowWithLiveUpdates() = replay("window-live")

  @Test fun boundedWindowThenAnOlderPage() = replay("window")

  private fun replay(name: String) {
    val trace = Golden.json("trace/$name")
    var state: ThreadState = decodeSnapshot(trace.getValue("snapshot").toString())
    var staleFills = 0
    for (step in trace.getValue("steps") as JsonArray) {
      val history = (step as JsonObject)["history"]?.jsonObject
      if (history == null) {
        state = state.reduced(decodeThread(step.getValue("value").toString()))
        continue
      }
      val cursor = history.getValue("cursor").jsonPrimitive.content
      when (val merged = ThreadReducer.mergeHistory(state, decodePage(history.getValue("page").toString()), cursor)) {
        is ThreadReduction.Applied -> state = merged.state
        is ThreadReduction.Rejected -> {
          assertEquals(Rejection.StaleFill(cursor), merged.reason)
          staleFills += 1
        }
        ThreadReduction.Unchanged -> Unit
      }
    }
    assertSameThread(decodeSnapshot(trace.getValue("expected").toString()), state, name)
    if (name == "window") assertEquals(1, staleFills)
    assertTrue(state.cursor.isKnown)
    assertIs<ThreadReduction.Applied>(ThreadReducer.reduce(null, decodeThread(trace.getValue("expected").toString()), T1))
  }
}
