package dev.deepu.fast.core.engine

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.OptInStream
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.persist.Blob
import dev.deepu.fast.core.persist.BlobFormatException
import dev.deepu.fast.core.reduce.ShellReducer
import dev.deepu.fast.core.reduce.ShellReduction
import dev.deepu.fast.core.reduce.ThreadReducer
import dev.deepu.fast.core.reduce.ThreadReduction
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.HeavyThread
import dev.deepu.fast.core.testing.assertSameThread
import dev.deepu.fast.core.testing.decodePage
import dev.deepu.fast.core.testing.decodeSnapshot
import dev.deepu.fast.core.testing.decodeThread
import dev.deepu.fast.core.testing.reduced
import dev.deepu.fast.core.testing.shellValues
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** What goes to the cache must come back as the same state, at every point a write can happen. */
class ModelBlobsTest {
  private fun assertRoundTrips(state: ThreadState, context: String) {
    val blob = ModelBlobs.thread.encode(state)
    val back =
      try {
        ModelBlobs.thread.decode(blob)
      } catch (unreadable: BlobFormatException) {
        throw AssertionError("$context: ${unreadable.message}", unreadable)
      }
    assertSameThread(state, back, context)
    assertEquals(state.cursor, back.cursor, context)
    assertEquals(state.watermark, back.watermark, context)
    assertEquals(state.timeline, back.timeline, context)
    assertEquals(state.activityAt, back.activityAt, context)
    val paint = Residency.paintTail(state)
    assertSameThread(paint, ModelBlobs.thread.decode(ModelBlobs.thread.encode(paint)), "$context paint")
  }

  private fun everyStep(name: String) {
    val trace = Golden.json("trace/$name")
    var state = decodeSnapshot(trace.getValue("snapshot").toString())
    assertRoundTrips(state, "$name snapshot")
    for ((index, step) in (trace.getValue("steps") as JsonArray).withIndex()) {
      val history = (step as JsonObject)["history"]?.jsonObject
      if (history == null) {
        state = state.reduced(decodeThread(step.getValue("value").toString()))
      } else {
        val cursor = history.getValue("cursor").jsonPrimitive.content
        val merged = ThreadReducer.mergeHistory(state, decodePage(history.getValue("page").toString()), cursor)
        if (merged is ThreadReduction.Applied) state = merged.state
      }
      assertRoundTrips(state, "$name step $index")
    }
  }

  @Test fun everyStepOfTheLifecycleTraceComesBackTheSame() = everyStep("lifecycle")

  @Test fun everyStepOfTheWindowTraceComesBackTheSame() = everyStep("window")

  @Test fun everyStepOfTheLiveWindowTraceComesBackTheSame() = everyStep("window-live")

  @Test
  fun aHeavyThreadComesBackTheSame() {
    val plain = HeavyThread.plain()
    assertRoundTrips(decodeSnapshot(plain.toString()), "heavy plain")
    assertRoundTrips(decodeSnapshot(HeavyThread.compact(plain).toString()), "heavy compact")
  }

  @Test
  fun theShellComesBackTheSame() {
    var state = (ShellReducer.reduce(null, shellValues("shell/snapshot").first()) as ShellReduction.Applied).state
    for (name in listOf("shell/thread-updated", "shell/thread-patched", "shell/cursor", "shell/thread-archived-move", "shell/project-updated")) {
      for (value in shellValues(name)) (ShellReducer.reduce(state, value) as? ShellReduction.Applied)?.let { state = it.state }
      assertEquals(state, ModelBlobs.shell.decode(ModelBlobs.shell.encode(state)), name)
    }
  }

  @Test
  fun theBasisComesBackTheSameAndNamesEveryFormItWasAskedIn() {
    for (stream in OptInStream.entries) {
      val all = OptInSet.shipped(stream)
      val basis = CacheBasis(Owner(EnvironmentId("e1"), 3), "0.9.0", 31, all, 4, 1_234_567)
      assertEquals(basis, ModelBlobs.basis.decode(ModelBlobs.basis.encode(basis)))
      val without = basis.copy(migration = null, representation = OptIn.entries.filter { it.stream == stream }.fold(all) { set, flag -> set - flag })
      assertEquals(without, ModelBlobs.basis.decode(ModelBlobs.basis.encode(without)))
    }
  }

  @Test
  fun aBlobCutShortOrOfAnotherFormatIsUnreadableNotWrong() {
    val state = decodeSnapshot(Golden.json("trace/window").getValue("snapshot").toString())
    val blob = ModelBlobs.thread.encode(state)
    for (length in listOf(0, 1, 3, blob.size / 2, blob.size - 1)) {
      assertFailsWith<BlobFormatException>("cut at $length") { ModelBlobs.thread.decode(Blob.adopt(blob.toByteArray().copyOf(length))) }
    }
    assertFailsWith<BlobFormatException> { ModelBlobs.thread.decode(ModelBlobs.shell.encode((ShellReducer.reduce(null, shellValues("shell/snapshot").first()) as ShellReduction.Applied).state)) }
  }
}
