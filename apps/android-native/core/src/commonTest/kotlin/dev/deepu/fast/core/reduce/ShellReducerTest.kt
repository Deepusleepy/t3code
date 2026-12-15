package dev.deepu.fast.core.reduce

import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ShellStreamValue
import dev.deepu.fast.core.testing.shellValues
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShellReducerTest {
  private fun applied(state: ShellState?, name: String): ShellState {
    var next = state
    for (value in shellValues(name)) {
      when (val result = ShellReducer.reduce(next, value)) {
        is ShellReduction.Applied -> next = result.state
        ShellReduction.Unchanged -> Unit
        ShellReduction.SnapshotRequired -> error("$name asked for a snapshot")
      }
    }
    return next!!
  }

  private val listed = applied(null, "shell/snapshot")

  @Test
  fun deltasMoveTheListAndItsSequence() {
    assertEquals(Seq(40), listed.cursor)
    val updated = applied(applied(listed, "shell/project-updated"), "shell/thread-updated")
    assertEquals(Seq(42), updated.cursor)
    val patched = applied(updated, "shell/thread-patched")
    assertEquals("Updated", patched.threads["t1"]!!.title)
    assertNull(patched.threads["t1"]!!.pendingRequest)
    assertEquals(Seq(44), applied(patched, "shell/cursor").cursor)
    val removed = applied(applied(patched, "shell/thread-removed"), "shell/project-removed")
    assertNull(removed.threads["t1"])
    assertNull(removed.projects["p1"])
    assertEquals(Seq(46), removed.cursor)
  }

  @Test
  fun archiveMoveDropsTheRowFromTheActiveList() {
    assertNotNull(listed.threads["t1"])
    val moved = applied(listed, "shell/thread-archived-move")
    assertNull(moved.threads["t1"])
    assertEquals(Seq(51), moved.cursor)
  }

  @Test
  fun deltaAtOrBelowTheSequenceChangesNothing() {
    val ahead = applied(listed, "shell/thread-archived-move")
    for (name in listOf("shell/thread-updated", "shell/thread-patched", "shell/cursor", "shell/thread-removed", "shell/project-removed")) {
      assertEquals(ShellReduction.Unchanged, ShellReducer.reduce(ahead, shellValues(name).single()), name)
    }
  }

  @Test
  fun deltaTheListCannotAbsorbAsksForASnapshot() {
    assertEquals(ShellReduction.SnapshotRequired, ShellReducer.reduce(null, shellValues("shell/thread-updated").single()))
    assertEquals(ShellReduction.SnapshotRequired, ShellReducer.reduce(applied(null, "shell/empty-baseline"), shellValues("shell/thread-patched").single()))
    assertEquals(ShellReduction.SnapshotRequired, ShellReducer.reduce(listed, ShellStreamValue.SnapshotRequired))
  }

  @Test
  fun identityRefreshEnrichesHeldProjectsAndReplacesNothing() {
    val refresh = assertIs<ShellStreamValue.IdentityRefresh>(shellValues("shell/refresh-only").single())
    assertEquals(ShellReduction.Unchanged, ShellReducer.reduce(null, refresh))
    val identified = refresh.copy(projects = refresh.projects.map { it.copy(repositoryIdentity = RawJson("{\"name\":\"app\"}"), identityKnown = true) })
    val enriched = assertIs<ShellReduction.Applied>(ShellReducer.reduce(listed, identified)).state
    assertEquals(listed.threads, enriched.threads)
    assertEquals(listed.cursor, enriched.cursor)
    assertEquals(RawJson("{\"name\":\"app\"}"), enriched.projects["p1"]!!.repositoryIdentity)
    val later = applied(enriched, "shell/project-updated")
    assertTrue(later.projects["p1"]!!.identityKnown)
    assertEquals(RawJson("{\"name\":\"app\"}"), later.projects["p1"]!!.repositoryIdentity)
  }

  @Test
  fun synchronizedMarkerChangesNothing() {
    assertEquals(ShellReduction.Unchanged, ShellReducer.reduce(listed, shellValues("shell/synchronized-through").single()))
  }
}
